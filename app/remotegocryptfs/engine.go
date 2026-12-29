package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"path"
	"strings"
	"sync"
	"time"

	"libgocryptfs/v2/internal/configfile"
	"libgocryptfs/v2/internal/contentenc"
	"libgocryptfs/v2/internal/cryptocore"
	"libgocryptfs/v2/internal/nametransform"
)

// Remote gocryptfs engine.
//
// It implements the same on-disk format as libgocryptfs, but every ciphertext
// access goes through a WebDAV server instead of a local directory: directory
// listings come from PROPFIND, file content from ranged GET, and writes are
// uploaded with PUT. Decryption/encryption reuses libgocryptfs' internal
// packages so the format handling stays byte-compatible with upstream.

const (
	// Values expected by DroidFS' Stat class.
	statModeDir = 0x4000 // S_IFDIR
	statModeReg = 0x8000 // S_IFREG

	// Directory listings are cached briefly: DroidFS stats an entry and then
	// opens it right away, which would otherwise double every round trip.
	dirListingTTL = 15 * time.Second
	// Directory IVs only change when a directory is recreated by another
	// client, so they can be cached on disk much longer than a listing.
	dirIVCacheTTL = 10 * time.Minute
	// Upper bound for the directory IV cache (one entry per visited directory).
	dirIVCacheLimit = 4096
	// Read window used when a whole file has to be pulled (write handles).
	bulkReadWindow = 4 << 20
	// Streaming handles coalesce small reader requests into readahead windows
	// aligned to the disk cache chunks so MP4 extractor reads/skips hit the
	// cache instead of paying one WebDAV round trip per plaintext block.
	readAheadMinWindow = cacheChunkSize
	readAheadMaxWindow = 4 * cacheChunkSize
	// Temporary files holding pending writes live in the app cache directory.
	tempFilePattern = "gcfr-*.tmp"
)

type dirEntry struct {
	name       string
	isDir      bool
	size       int64
	mtime      int64
	cipher     string // ciphertext path relative to the WebDAV base
	cipherSize int64  // ciphertext size, used as the cache identity
}

type listing struct {
	entries map[string]dirEntry
	fetched time.Time
}

type fileHandle struct {
	plainPath string
	cipher    string
	size      int64
	identity  cacheIdentity
	fileID    []byte // nil for empty files and for handles buffered locally
	local     *os.File
	localPath string
	dirty     bool
	existed   bool
	closed    bool

	// Plaintext readahead window for read-only streaming handles.
	raMu     sync.Mutex
	raBuf    []byte
	raOffset uint64 // plaintext offset of raBuf[0]
}

type session struct {
	fs       *webFS
	root     string
	cache    *diskCache
	tempDir  string

	ce                 *contentenc.ContentEnc
	nt                 *nametransform.NameTransform
	plaintextNames     bool
	deterministicNames bool

	cacheMu  sync.Mutex
	dirIVs   map[string][]byte
	listings map[string]*listing

	handlesMu  sync.Mutex
	handles    map[int]*fileHandle
	nextHandle int
}

const (
	// statusDir and statusFile map to the mode constants above.
	statusDir  = statModeDir
	statusFile = statModeReg
)

var (
	sessionsMu  sync.Mutex
	sessions    = make(map[int]*session)
	nextSession int
)

func registerSession(newSession *session) int {
	sessionsMu.Lock()
	defer sessionsMu.Unlock()
	for {
		if _, exists := sessions[nextSession]; !exists {
			break
		}
		nextSession++
	}
	id := nextSession
	nextSession++
	sessions[id] = newSession
	return id
}

func getSession(id int) (*session, error) {
	sessionsMu.Lock()
	defer sessionsMu.Unlock()
	existing, ok := sessions[id]
	if !ok {
		return nil, fmt.Errorf("unknown session %d", id)
	}
	return existing, nil
}

func dropSession(id int) {
	sessionsMu.Lock()
	existing := sessions[id]
	delete(sessions, id)
	sessionsMu.Unlock()
	if existing != nil {
		existing.closeAllHandles()
		existing.ce.Wipe()
		if existing.cache != nil {
			existing.cache.logStats(true)
		}
	}
}

// joinRel joins slash separated path fragments, ignoring empty ones.
func joinRel(parts ...string) string {
	kept := make([]string, 0, len(parts))
	for _, part := range parts {
		trimmed := strings.Trim(part, "/")
		if trimmed != "" {
			kept = append(kept, trimmed)
		}
	}
	if len(kept) == 0 {
		return ""
	}
	return strings.Join(kept, "/")
}

func cleanPlainPath(plainPath string) string {
	return path.Clean("/" + strings.Trim(plainPath, "/"))
}

// openSession reads gocryptfs.conf from the remote directory, unlocks the master
// key and registers a new session. cacheDir == "" disables the disk cache and
// tempDir receives the buffers of pending writes.
func openSession(baseURL, user, pass, cipherRoot string, password []byte,
	cacheDir, tempDir string, cacheLimit int64) (int, error) {
	cache := newDiskCache(cacheDir, cacheLimit)
	if tempDir == "" {
		tempDir = cacheDir
	}
	if tempDir != "" {
		if err := os.MkdirAll(tempDir, cacheDirPermission); err != nil {
			log.Printf("remote gocryptfs: cannot create temporary directory %s: %v", tempDir, err)
		}
	}
	web, err := newWebFS(baseURL, user, pass, cache)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return -1, err
	}
	root := strings.Trim(cipherRoot, "/")
	confPath := joinRel(root, configfile.ConfDefaultName)
	confData, err := web.readAll(confPath, maxConfigFileSize)
	if err != nil {
		log.Printf("remote gocryptfs: cannot read %s: %v", confPath, err)
		return -1, err
	}
	var conf configfile.ConfFile
	if err := json.Unmarshal(confData, &conf); err != nil {
		log.Printf("remote gocryptfs: invalid %s: %v", confPath, err)
		return -1, err
	}
	masterKey, err := conf.GetMasterkey(password, nil, nil)
	if err != nil {
		log.Printf("remote gocryptfs: wrong password for %s: %v", confPath, err)
		return -2, err
	}
	defer func() {
		for i := range masterKey {
			masterKey[i] = 0
		}
	}()
	backend, err := conf.ContentEncryption()
	if err != nil {
		log.Printf("remote gocryptfs: unsupported content encryption: %v", err)
		return -3, err
	}
	if backend == cryptocore.BackendOpenSSL {
		backend = cryptocore.BackendGoGCM
	} else if backend == cryptocore.BackendXChaCha20Poly1305OpenSSL {
		backend = cryptocore.BackendXChaCha20Poly1305
	}
	useHKDF := conf.IsFeatureFlagSet(configfile.FlagHKDF)
	cryptoCore := cryptocore.New(masterKey, backend, backend.NonceSize*8, useHKDF)
	contentEnc := contentenc.New(cryptoCore, contentenc.DefaultBS)

	plaintextNames := conf.IsFeatureFlagSet(configfile.FlagPlaintextNames)
	deterministicNames := !conf.IsFeatureFlagSet(configfile.FlagDirIV)
	var nameTransform *nametransform.NameTransform
	if !plaintextNames {
		nameTransform = nametransform.New(cryptoCore.EMECipher, true, conf.LongNameMax,
			conf.IsFeatureFlagSet(configfile.FlagRaw64), nil, deterministicNames)
	}

	newSession := &session{
		fs:                 web,
		root:               root,
		cache:              cache,
		tempDir:            tempDir,
		ce:                 contentEnc,
		nt:                 nameTransform,
		plaintextNames:     plaintextNames,
		deterministicNames: deterministicNames,
		dirIVs:             make(map[string][]byte),
		listings:           make(map[string]*listing),
		handles:            make(map[int]*fileHandle),
	}
	sessionID := registerSession(newSession)
	return sessionID, nil
}

func (s *session) readDirIV(cipherDir string) ([]byte, error) {
	if s.deterministicNames {
		return make([]byte, nametransform.DirIVLen), nil
	}
	s.cacheMu.Lock()
	cached, ok := s.dirIVs[cipherDir]
	s.cacheMu.Unlock()
	if ok {
		return cached, nil
	}
	if s.cache != nil {
		if stored, ok := s.cache.dirIVGet(cipherDir, dirIVCacheTTL); ok && len(stored) == nametransform.DirIVLen {
			s.storeDirIV(cipherDir, stored)
			return stored, nil
		}
	}
	ivPath := joinRel(cipherDir, nametransform.DirIVFilename)
	data, err := s.fs.readAll(ivPath, nametransform.DirIVLen+1)
	if err != nil {
		log.Printf("remote gocryptfs: cannot read %s: %v", ivPath, err)
		return nil, err
	}
	if len(data) != nametransform.DirIVLen {
		err = fmt.Errorf("%s has %d bytes, want %d", ivPath, len(data), nametransform.DirIVLen)
		log.Printf("remote gocryptfs: %v", err)
		return nil, err
	}
	s.storeDirIV(cipherDir, data)
	if s.cache != nil {
		s.cache.dirIVPut(cipherDir, data)
	}
	return data, nil
}

func (s *session) storeDirIV(cipherDir string, data []byte) {
	s.cacheMu.Lock()
	if len(s.dirIVs) > dirIVCacheLimit {
		s.dirIVs = make(map[string][]byte)
	}
	s.dirIVs[cipherDir] = data
	s.cacheMu.Unlock()
}

// invalidateDirIV drops the cached directory IV after the directory itself was
// created or removed. The blocks of its children are invalidated separately.
func (s *session) invalidateDirIV(cipherDir string) {
	s.cacheMu.Lock()
	delete(s.dirIVs, cipherDir)
	s.cacheMu.Unlock()
	if s.cache != nil {
		s.cache.invalidateDirIV(cipherDir)
	}
}

// cipherPath translates a plaintext path into the ciphertext path relative to
// the WebDAV base, encrypting every component with its parent directory IV.
func (s *session) cipherPath(plainPath string) (string, error) {
	clean := cleanPlainPath(plainPath)
	if clean == "/" {
		return s.root, nil
	}
	relative := strings.TrimPrefix(clean, "/")
	if s.plaintextNames {
		return joinRel(s.root, relative), nil
	}
	current := s.root
	for _, component := range strings.Split(relative, "/") {
		dirIV, err := s.readDirIV(current)
		if err != nil {
			return "", err
		}
		cipherName, err := s.nt.EncryptAndHashName(component, dirIV)
		if err != nil {
			return "", fmt.Errorf("encrypt %q: %w", component, err)
		}
		current = joinRel(current, cipherName)
	}
	return current, nil
}

func (s *session) parentPlainPath(plainPath string) string {
	clean := cleanPlainPath(plainPath)
	if clean == "/" {
		return "/"
	}
	return path.Dir(clean)
}

// loadListing lists a plaintext directory and decrypts its entry names.
func (s *session) loadListing(plainDir string) (*listing, error) {
	clean := cleanPlainPath(plainDir)
	s.cacheMu.Lock()
	if cached, ok := s.listings[clean]; ok && time.Since(cached.fetched) < dirListingTTL {
		s.cacheMu.Unlock()
		return cached, nil
	}
	s.cacheMu.Unlock()

	cipherDir, err := s.cipherPath(clean)
	if err != nil {
		return nil, err
	}
	rawEntries, err := s.fs.propfind(cipherDir, "1")
	if err != nil {
		log.Printf("remote gocryptfs: cannot list %s: %v", clean, err)
		return nil, err
	}
	dirIV, err := s.readDirIV(cipherDir)
	if err != nil {
		return nil, err
	}
	longNames := make(map[string]string)
	for _, entry := range rawEntries {
		if entry.IsDir || nametransform.NameType(entry.Name) != nametransform.LongNameFilename {
			continue
		}
		content, err := s.fs.readAllCached(joinRel(cipherDir, entry.Name),
			cacheIdentity{size: entry.Size, mtime: entry.ModTime.Unix()}, maxLongNameFileSize)
		if err != nil {
			log.Printf("remote gocryptfs: cannot read long name %s: %v", entry.Name, err)
			continue
		}
		plainName, err := s.nt.DecryptName(string(content), dirIV)
		if err != nil {
			log.Printf("remote gocryptfs: cannot decrypt long name %s: %v", entry.Name, err)
			continue
		}
		longNames[nametransform.RemoveLongNameSuffix(entry.Name)] = plainName
	}

	entries := make(map[string]dirEntry, len(rawEntries))
	for _, entry := range rawEntries {
		if entry.Name == nametransform.DirIVFilename || entry.Name == configfile.ConfDefaultName {
			continue
		}
		plainName := ""
		if s.plaintextNames {
			plainName = entry.Name
		} else if nametransform.NameType(entry.Name) == nametransform.LongNameFilename {
			continue
		} else if nametransform.NameType(entry.Name) == nametransform.LongNameContent {
			decoded, ok := longNames[entry.Name]
			if !ok {
				// Unreadable long name: hide it instead of showing the hash.
				continue
			}
			plainName = decoded
		} else {
			decoded, err := s.nt.DecryptName(entry.Name, dirIV)
			if err != nil {
				log.Printf("remote gocryptfs: cannot decrypt name %s: %v", entry.Name, err)
				continue
			}
			plainName = decoded
		}
		size := int64(0)
		if !entry.IsDir {
			size = int64(s.ce.CipherSizeToPlainSize(uint64(entry.Size)))
		}
		entries[plainName] = dirEntry{
			name:       plainName,
			isDir:      entry.IsDir,
			size:       size,
			mtime:      entry.ModTime.Unix(),
			cipher:     joinRel(cipherDir, entry.Name),
			cipherSize: entry.Size,
		}
	}
	result := &listing{entries: entries, fetched: time.Now()}
	s.cacheMu.Lock()
	s.listings[clean] = result
	s.cacheMu.Unlock()
	return result, nil
}

func (s *session) invalidate(plainDir string) {
	s.cacheMu.Lock()
	delete(s.listings, cleanPlainPath(plainDir))
	s.cacheMu.Unlock()
}

// stat returns the entry for plainPath, or nil when it does not exist. The
// volume root is reported as a directory.
func (s *session) stat(plainPath string) (*dirEntry, error) {
	clean := cleanPlainPath(plainPath)
	if clean == "/" {
		return &dirEntry{name: "/", isDir: true, cipher: s.root}, nil
	}
	parent := s.parentPlainPath(clean)
	list, err := s.loadListing(parent)
	if err != nil {
		return nil, err
	}
	entry, ok := list.entries[path.Base(clean)]
	if !ok {
		return nil, nil
	}
	return &entry, nil
}

func (s *session) readDir(plainDir string) ([]dirEntry, error) {
	list, err := s.loadListing(plainDir)
	if err != nil {
		return nil, err
	}
	result := make([]dirEntry, 0, len(list.entries))
	for _, entry := range list.entries {
		result = append(result, entry)
	}
	return result, nil
}

func (s *session) registerHandle(handle *fileHandle) int {
	s.handlesMu.Lock()
	defer s.handlesMu.Unlock()
	id := s.nextHandle
	s.nextHandle++
	s.handles[id] = handle
	return id
}

func (s *session) handle(id int) (*fileHandle, error) {
	s.handlesMu.Lock()
	defer s.handlesMu.Unlock()
	handle, ok := s.handles[id]
	if !ok || handle.closed {
		return nil, fmt.Errorf("unknown file handle %d", id)
	}
	return handle, nil
}

func (s *session) open(plainPath string, flags uint32) (int, error) {
	entry, err := s.stat(plainPath)
	if err != nil {
		return -1, err
	}
	if entry == nil {
		return -1, errNotFound
	}
	if entry.isDir {
		err := fmt.Errorf("%s is a directory", plainPath)
		log.Printf("remote gocryptfs: %v", err)
		return -1, err
	}
	handle := &fileHandle{
		plainPath: cleanPlainPath(plainPath),
		cipher:    entry.cipher,
		size:      entry.size,
		identity:  cacheIdentity{size: entry.cipherSize, mtime: entry.mtime},
		existed:   true,
	}
	if writesRequested(flags) {
		local, err := s.bufferLocally(handle)
		if err != nil {
			return -1, err
		}
		handle.local = local
	} else if entry.size > 0 {
		header, err := s.fs.readCachedRange(entry.cipher, handle.identity, 0, contentenc.HeaderLen)
		if err != nil {
			log.Printf("remote gocryptfs: cannot read header of %s: %v", plainPath, err)
			return -1, err
		}
		parsed, err := contentenc.ParseHeader(header)
		if err != nil {
			log.Printf("remote gocryptfs: invalid header of %s: %v", plainPath, err)
			return -1, err
		}
		handle.fileID = parsed.ID
	}
	return s.registerHandle(handle), nil
}

func writesRequested(flags uint32) bool {
	return flags&uint32(os.O_WRONLY) != 0 || flags&uint32(os.O_RDWR) != 0
}

// bufferLocally downloads a whole file into a temporary file so that random
// writes can be applied before the whole file is uploaded again on close.
func (s *session) bufferLocally(handle *fileHandle) (*os.File, error) {
	local, err := os.CreateTemp(s.tempDir, tempFilePattern)
	if err != nil {
		log.Printf("remote gocryptfs: cannot create temp file: %v", err)
		return nil, err
	}
	handle.localPath = local.Name()
	if handle.size > 0 {
		header, err := s.fs.readCachedRange(handle.cipher, handle.identity, 0, contentenc.HeaderLen)
		if err != nil {
			local.Close()
			os.Remove(handle.localPath)
			log.Printf("remote gocryptfs: cannot read header of %s: %v", handle.plainPath, err)
			return nil, err
		}
		parsed, err := contentenc.ParseHeader(header)
		if err != nil {
			local.Close()
			os.Remove(handle.localPath)
			log.Printf("remote gocryptfs: invalid header of %s: %v", handle.plainPath, err)
			return nil, err
		}
		handle.fileID = parsed.ID
	}
	plain, err := s.readRangeRemote(handle)
	if err != nil {
		local.Close()
		os.Remove(handle.localPath)
		return nil, err
	}
	if _, err := local.WriteAt(plain, 0); err != nil {
		local.Close()
		os.Remove(handle.localPath)
		log.Printf("remote gocryptfs: cannot buffer %s: %v", handle.plainPath, err)
		return nil, err
	}
	return local, nil
}

// readRangeRemote reads the whole plaintext of a file in bulkReadWindow chunks.
func (s *session) readRangeRemote(handle *fileHandle) ([]byte, error) {
	if handle.size == 0 {
		return []byte{}, nil
	}
	result := make([]byte, handle.size)
	var offset uint64
	for offset < uint64(handle.size) {
		window := uint64(bulkReadWindow)
		if remaining := uint64(handle.size) - offset; remaining < window {
			window = remaining
		}
		read, err := s.readRemote(handle, offset, result[offset:offset+window])
		if err != nil {
			return nil, err
		}
		if read == 0 {
			return nil, fmt.Errorf("read %s stopped at %d/%d", handle.plainPath, offset, handle.size)
		}
		offset += uint64(read)
	}
	return result, nil
}

// readRemote decrypts a plaintext range straight from the remote ciphertext.
func (s *session) readRemote(handle *fileHandle, offset uint64, dst []byte) (int, error) {
	if len(dst) == 0 || offset >= uint64(handle.size) {
		return 0, nil
	}
	want := uint64(len(dst))
	if remaining := uint64(handle.size) - offset; remaining < want {
		want = remaining
	}
	blocks := s.ce.ExplodePlainRange(offset, want)
	firstBlock := blocks[0].BlockNo
	lastBlock := blocks[len(blocks)-1].BlockNo
	cipherStart := s.ce.BlockNoToCipherOff(firstBlock)
	cipherEnd := s.ce.BlockNoToCipherOff(lastBlock) + s.ce.CipherBS()
	cipherText, err := s.fs.readCachedRange(handle.cipher, handle.identity,
		int64(cipherStart), int64(cipherEnd-cipherStart))
	if err != nil {
		log.Printf("remote gocryptfs: cannot read %s at %d: %v", handle.plainPath, cipherStart, err)
		return 0, err
	}
	plain, err := s.ce.DecryptBlocks(cipherText, firstBlock, handle.fileID)
	if err != nil {
		log.Printf("remote gocryptfs: cannot decrypt %s: %v", handle.plainPath, err)
		return 0, err
	}
	blockSize := int(s.ce.PlainBS())
	written := 0
	for index, block := range blocks {
		start := index * blockSize
		end := start + blockSize
		if end > len(plain) {
			end = len(plain)
		}
		if start >= end {
			break
		}
		copied := copy(dst[written:], block.CropBlock(plain[start:end]))
		written += copied
	}
	return written, nil
}

func (s *session) read(id int, offset uint64, dst []byte) (int, error) {
	handle, err := s.handle(id)
	if err != nil {
		return 0, err
	}
	if handle.local != nil {
		read, err := handle.local.ReadAt(dst, int64(offset))
		if err == io.EOF {
			return read, nil
		}
		return read, err
	}
	return s.readCached(id, handle, offset, dst)
}

// readCached serves streaming reads from a decrypted readahead window.
// Media extractors issue many tiny reads and forward skips; without coalescing
// each one triggers a separate ranged GET to the WebDAV server, whose round
// trip dominates throughput and stalls video playback.
func (s *session) readCached(id int, handle *fileHandle, offset uint64, dst []byte) (int, error) {
	if len(dst) == 0 || offset >= uint64(handle.size) {
		return 0, nil
	}
	handle.raMu.Lock()
	defer handle.raMu.Unlock()

	requestEnd := offset + uint64(len(dst))
	if size := uint64(handle.size); requestEnd > size {
		requestEnd = size
	}
	if handle.raBuf != nil && offset >= handle.raOffset &&
		requestEnd <= handle.raOffset+uint64(len(handle.raBuf)) {
		n := copy(dst, handle.raBuf[offset-handle.raOffset:])
		return n, nil
	}

	// Refill a window that starts at a cache chunk boundary so the fetched
	// bytes line up with the chunks stored on disk.
	windowStart := offset - offset%cacheChunkSize
	window := requestEnd - windowStart
	if window < uint64(readAheadMinWindow) {
		window = uint64(readAheadMinWindow)
	}
	if window > uint64(readAheadMaxWindow) {
		window = uint64(readAheadMaxWindow)
	}
	if remaining := uint64(handle.size) - windowStart; window > remaining {
		window = remaining
	}
	buffer := make([]byte, window)
	n, err := s.readRemote(handle, windowStart, buffer)
	if err != nil {
		return 0, err
	}
	if n == 0 {
		return 0, nil
	}
	handle.raOffset = windowStart
	handle.raBuf = buffer[:n]
	skip := offset - windowStart
	if skip >= uint64(n) {
		log.Printf("remote gocryptfs: readahead of %s stopped at %d, requested %d",
			handle.plainPath, windowStart+uint64(n), offset)
		return 0, nil
	}
	return copy(dst, handle.raBuf[skip:]), nil
}

func (s *session) write(id int, offset uint64, src []byte) (int, error) {
	handle, err := s.handle(id)
	if err != nil {
		return 0, err
	}
	if handle.local == nil {
		err = fmt.Errorf("%s is not open for writing", handle.plainPath)
		log.Printf("remote gocryptfs: %v", err)
		return 0, err
	}
	written, err := handle.local.WriteAt(src, int64(offset))
	if err != nil {
		log.Printf("remote gocryptfs: cannot write %s: %v", handle.plainPath, err)
		return 0, err
	}
	handle.dirty = true
	if size := int64(offset) + int64(written); size > handle.size {
		handle.size = size
	}
	return written, nil
}

func (s *session) truncate(id int, size uint64) error {
	handle, err := s.handle(id)
	if err != nil {
		return err
	}
	if handle.local == nil {
		err = fmt.Errorf("%s is not open for writing", handle.plainPath)
		log.Printf("remote gocryptfs: %v", err)
		return err
	}
	if err := handle.local.Truncate(int64(size)); err != nil {
		log.Printf("remote gocryptfs: cannot truncate %s: %v", handle.plainPath, err)
		return err
	}
	handle.size = int64(size)
	handle.dirty = true
	return nil
}

// create starts a new file. The ciphertext name (and the long name sidecar when
// needed) is resolved immediately; the content is uploaded on close.
func (s *session) create(plainPath string, flags uint32) (int, error) {
	cipherPath, err := s.cipherPathForNewEntry(plainPath)
	if err != nil {
		return -1, err
	}
	local, err := os.CreateTemp(s.tempDir, tempFilePattern)
	if err != nil {
		log.Printf("remote gocryptfs: cannot create temp file: %v", err)
		return -1, err
	}
	handle := &fileHandle{
		plainPath: cleanPlainPath(plainPath),
		cipher:    cipherPath,
		local:     local,
		localPath: local.Name(),
		dirty:     true,
	}
	s.invalidate(s.parentPlainPath(plainPath))
	return s.registerHandle(handle), nil
}

// cipherPathForNewEntry resolves the ciphertext path of a not yet existing
// entry, creating the gocryptfs.longname sidecar file when the name hashes.
func (s *session) cipherPathForNewEntry(plainPath string) (string, error) {
	clean := cleanPlainPath(plainPath)
	if clean == "/" {
		return "", errors.New("cannot create the volume root")
	}
	name := path.Base(clean)
	parent := s.parentPlainPath(clean)
	cipherDir, err := s.cipherPath(parent)
	if err != nil {
		return "", err
	}
	if s.plaintextNames {
		return joinRel(cipherDir, name), nil
	}
	dirIV, err := s.readDirIV(cipherDir)
	if err != nil {
		return "", err
	}
	fullName, err := s.nt.EncryptName(name, dirIV)
	if err != nil {
		return "", fmt.Errorf("encrypt %q: %w", name, err)
	}
	hashedName, err := s.nt.EncryptAndHashName(name, dirIV)
	if err != nil {
		return "", fmt.Errorf("hash %q: %w", name, err)
	}
	if hashedName != fullName {
		if err := s.fs.writeFile(joinRel(cipherDir, hashedName+nametransform.LongNameSuffix), []byte(fullName)); err != nil {
			log.Printf("remote gocryptfs: cannot write long name of %q: %v", name, err)
			return "", err
		}
	}
	return joinRel(cipherDir, hashedName), nil
}

// closeFile uploads pending changes and releases the handle.
func (s *session) closeFile(id int) error {
	s.handlesMu.Lock()
	handle, ok := s.handles[id]
	if ok {
		handle.closed = true
		delete(s.handles, id)
	}
	s.handlesMu.Unlock()
	if !ok {
		return fmt.Errorf("unknown file handle %d", id)
	}
	if handle.local == nil {
		return nil
	}
	defer func() {
		handle.local.Close()
		os.Remove(handle.localPath)
		handle.local = nil
	}()
	if !handle.dirty {
		return nil
	}
	if err := s.upload(handle); err != nil {
		return err
	}
	s.invalidate(s.parentPlainPath(handle.plainPath))
	return nil
}

// upload re-encrypts the buffered plaintext and stores it as a whole file.
func (s *session) upload(handle *fileHandle) error {
	plain := make([]byte, handle.size)
	if handle.size > 0 {
		if _, err := handle.local.ReadAt(plain, 0); err != nil && err != io.EOF {
			log.Printf("remote gocryptfs: cannot read back %s: %v", handle.plainPath, err)
			return err
		}
	}
	// gocryptfs files always start with a header, even when they hold no data.
	// Writing it for empty files matters for remote backends that reject a
	// zero length upload (the 189 driver answers 500 "actual =0 EOF").
	blockSize := int(s.ce.PlainBS())
	blocks := make([][]byte, 0, (len(plain)+blockSize-1)/blockSize)
	for offset := 0; offset < len(plain); offset += blockSize {
		end := offset + blockSize
		if end > len(plain) {
			end = len(plain)
		}
		blocks = append(blocks, plain[offset:end])
	}
	header := contentenc.RandomHeader()
	cipherText := append(header.Pack(), s.ce.EncryptBlocks(blocks, 0, header.ID)...)
	if err := s.fs.writeFile(handle.cipher, cipherText); err != nil {
		log.Printf("remote gocryptfs: cannot upload %s: %v", handle.plainPath, err)
		return err
	}
	return nil
}

func (s *session) unlink(plainPath string) error {
	entry, err := s.stat(plainPath)
	if err != nil {
		return err
	}
	if entry == nil {
		return errNotFound
	}
	if entry.isDir {
		return fmt.Errorf("%s is a directory", plainPath)
	}
	if err := s.fs.delete(entry.cipher); err != nil {
		log.Printf("remote gocryptfs: cannot delete %s: %v", plainPath, err)
		return err
	}
	if !s.plaintextNames && nametransform.NameType(path.Base(entry.cipher)) == nametransform.LongNameContent {
		sidecar := entry.cipher + nametransform.LongNameSuffix
		if err := s.fs.delete(sidecar); err != nil {
			log.Printf("remote gocryptfs: cannot delete %s: %v", sidecar, err)
		}
	}
	s.invalidate(s.parentPlainPath(plainPath))
	return nil
}

func (s *session) rename(oldPlainPath, newPlainPath string) error {
	entry, err := s.stat(oldPlainPath)
	if err != nil {
		return err
	}
	if entry == nil {
		return errNotFound
	}
	newCipher, err := s.cipherPathForNewEntry(newPlainPath)
	if err != nil {
		return err
	}
	if err := s.fs.move(entry.cipher, newCipher); err != nil {
		log.Printf("remote gocryptfs: cannot move %s: %v", oldPlainPath, err)
		return err
	}
	if !s.plaintextNames {
		oldWasLong := nametransform.NameType(path.Base(entry.cipher)) == nametransform.LongNameContent
		newIsLong := nametransform.NameType(path.Base(newCipher)) == nametransform.LongNameContent
		if oldWasLong && !newIsLong {
			if err := s.fs.delete(entry.cipher + nametransform.LongNameSuffix); err != nil {
				log.Printf("remote gocryptfs: cannot delete stale long name: %v", err)
			}
		}
	}
	s.invalidate(s.parentPlainPath(oldPlainPath))
	s.invalidate(s.parentPlainPath(newPlainPath))
	return nil
}

func (s *session) mkdir(plainPath string) error {
	cipherPath, err := s.cipherPathForNewEntry(plainPath)
	if err != nil {
		return err
	}
	if err := s.fs.mkcol(cipherPath); err != nil {
		log.Printf("remote gocryptfs: cannot create directory %s: %v", plainPath, err)
		return err
	}
	if !s.deterministicNames {
		dirIV := cryptocore.RandBytes(nametransform.DirIVLen)
		if err := s.fs.writeFile(joinRel(cipherPath, nametransform.DirIVFilename), dirIV); err != nil {
			log.Printf("remote gocryptfs: cannot write diriv in %s: %v", plainPath, err)
			return err
		}
	}
	// A recreated directory may reuse a ciphertext path whose IV was cached.
	s.invalidateDirIV(cipherPath)
	s.invalidate(s.parentPlainPath(plainPath))
	return nil
}

func (s *session) rmdir(plainPath string) error {
	entry, err := s.stat(plainPath)
	if err != nil {
		return err
	}
	if entry == nil {
		return errNotFound
	}
	if !entry.isDir {
		return fmt.Errorf("%s is not a directory", plainPath)
	}
	if err := s.fs.delete(entry.cipher); err != nil {
		log.Printf("remote gocryptfs: cannot remove directory %s: %v", plainPath, err)
		return err
	}
	if !s.plaintextNames && nametransform.NameType(path.Base(entry.cipher)) == nametransform.LongNameContent {
		if err := s.fs.delete(entry.cipher + nametransform.LongNameSuffix); err != nil {
			log.Printf("remote gocryptfs: cannot delete long name of %s: %v", plainPath, err)
		}
	}
	s.invalidateDirIV(entry.cipher)
	s.invalidate(s.parentPlainPath(plainPath))
	return nil
}

func (s *session) closeAllHandles() {
	s.handlesMu.Lock()
	handles := make([]*fileHandle, 0, len(s.handles))
	for id, handle := range s.handles {
		handle.closed = true
		handles = append(handles, handle)
		delete(s.handles, id)
	}
	s.handlesMu.Unlock()
	for _, handle := range handles {
		if handle.local != nil {
			handle.local.Close()
			os.Remove(handle.localPath)
		}
	}
}
