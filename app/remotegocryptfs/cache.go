package main

import (
	"crypto/sha1"
	"encoding/hex"
	"errors"
	"fmt"
	"io/fs"
	"log"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

// Ciphertext disk cache.
//
// Every access to the remote volume is a network round trip, so the decrypted
// content of a video or image is re-fetched from 189 as soon as a file handle is
// closed. This cache keeps the *ciphertext* blocks (plus small metadata files
// such as gocryptfs.diriv) on disk, which means the cache directory never
// contains plaintext or plaintext file names: reading it still requires the
// volume master key.
//
// The layout mirrors the ciphertext path, with every path component hashed:
//
//	<root>/chunks/<sha1(component)>/<sha1(component)>…/<size>-<mtime>-<chunk>
//	<root>/chunks/<sha1(component)>…/diriv
//	<root>/tmp/…            upload buffers and cache writes (same filesystem)
//
// Because the cache tree follows the remote tree, invalidating a directory also
// removes every cached block below it: a remote rename or delete of a directory
// cannot leave orphaned chunks behind.
//
// A chunk is keyed by its ciphertext path plus the file size and modification
// time, so a file changed by another client is a cache miss automatically and
// stale blocks are evicted by the size limit instead of being trusted.

const (
	// cacheChunkSize is the granularity of the block cache. 2 MiB is roughly
	// one second of a 1080p stream, which keeps the chunk count of a 20 GiB
	// cache below about ten thousand files while still allowing seeks.
	cacheChunkSize = 2 << 20
	// cacheCoalesceChunks bounds how many missing chunks are fetched with a
	// single ranged GET.
	cacheCoalesceChunks = 4
	// cacheEvictTargetPercent keeps eviction from running on every put.
	cacheEvictTargetPercent = 90
	cacheDataDirName        = "chunks"
	cacheTmpDirName         = "tmp"
	cacheDirIVFileName      = "diriv"
	cacheStatsLogInterval   = 5 * time.Minute
	cacheDirPermission      = 0o700
	cacheFilePermission     = 0o600
	bytesPerMiB             = 1 << 20
	// cacheLegacyLayoutVersion is the first on-disk layout, where every file
	// lived in a flat shard directory. It is discarded on start up because its
	// keys cannot be mapped onto the current per-component tree.
	cacheLegacyLayoutVersion = "data"
	cacheLegacyMetaDirName   = "meta"
)

// cacheIdentity identifies one immutable version of a remote ciphertext file.
// A zero value means "unknown", which disables caching for that read.
type cacheIdentity struct {
	size  int64
	mtime int64
}

func (id cacheIdentity) known() bool {
	return id.size > 0
}

// chunkLength returns the number of ciphertext bytes held by chunk of id.
func chunkLength(id cacheIdentity, chunk int64) int64 {
	start := chunk * cacheChunkSize
	if start >= id.size {
		return 0
	}
	remaining := id.size - start
	if remaining > cacheChunkSize {
		return cacheChunkSize
	}
	return remaining
}

func chunkCount(id cacheIdentity) int64 {
	if id.size <= 0 {
		return 0
	}
	return (id.size + cacheChunkSize - 1) / cacheChunkSize
}

type cacheEntry struct {
	size     int64
	lastUsed int64
}

type diskCache struct {
	root    string
	dataDir string
	tmpDir  string
	limit   int64

	disabled bool

	mu      sync.Mutex
	entries map[string]*cacheEntry
	total   int64

	fillMu sync.Mutex
	fills  map[string]*sync.Mutex

	failMu   sync.Mutex
	excluded map[string]bool

	statsMu     sync.Mutex
	hits        int64
	misses      int64
	bytesStored int64
	bytesServed int64
	lastStats   time.Time
}

// newDiskCache prepares the cache below root. root == "" or a non-positive limit
// disables caching; every failure degrades to a cache-less session instead of
// failing the volume.
func newDiskCache(root string, limit int64) *diskCache {
	cache := &diskCache{
		entries:  make(map[string]*cacheEntry),
		fills:    make(map[string]*sync.Mutex),
		excluded: make(map[string]bool),
		limit:    limit,
	}
	if root == "" {
		log.Printf("cache: disabled, no cache directory configured")
		cache.disabled = true
		return cache
	}
	if limit <= 0 {
		log.Printf("cache: disabled, invalid limit %d", limit)
		cache.disabled = true
		return cache
	}
	cache.root = root
	cache.dataDir = filepath.Join(root, cacheDataDirName)
	cache.tmpDir = filepath.Join(root, cacheTmpDirName)
	for _, dir := range []string{cache.dataDir, cache.tmpDir} {
		if err := os.MkdirAll(dir, cacheDirPermission); err != nil {
			log.Printf("cache: cannot create %s, caching disabled: %v", dir, err)
			cache.disabled = true
			return cache
		}
	}
	cache.dropLegacyLayout()
	cache.clearTemp()
	cache.load()
	cache.lastStats = time.Now()
	log.Printf("cache: ready root=%s entries=%d bytes=%d limit=%d", root, len(cache.entries), cache.total, limit)
	return cache
}

// dropLegacyLayout removes the flat cache of the first release; its keys cannot
// be translated into the per-component tree, so the data is simply discarded.
func (c *diskCache) dropLegacyLayout() {
	for _, name := range []string{cacheLegacyLayoutVersion, cacheLegacyMetaDirName} {
		path := filepath.Join(c.root, name)
		if _, err := os.Stat(path); err != nil {
			continue
		}
		if err := os.RemoveAll(path); err != nil {
			log.Printf("cache: cannot remove the legacy %s directory: %v", path, err)
			continue
		}
		log.Printf("cache: removed the legacy %s directory", path)
	}
}

// clearTemp drops temporary files left behind by a previous process.
func (c *diskCache) clearTemp() {
	entries, err := os.ReadDir(c.tmpDir)
	if err != nil {
		log.Printf("cache: cannot list %s: %v", c.tmpDir, err)
		return
	}
	for _, entry := range entries {
		if err := os.RemoveAll(filepath.Join(c.tmpDir, entry.Name())); err != nil {
			log.Printf("cache: cannot remove stale temporary %s: %v", entry.Name(), err)
		}
	}
}

// load rebuilds the size index from disk so the LRU budget survives restarts.
func (c *diskCache) load() {
	entries := make(map[string]*cacheEntry)
	var total int64
	err := filepath.WalkDir(c.root, func(path string, entry fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			log.Printf("cache: cannot scan %s: %v", path, walkErr)
			return nil
		}
		if entry.IsDir() {
			if path == c.tmpDir {
				return fs.SkipDir
			}
			return nil
		}
		info, err := entry.Info()
		if err != nil {
			log.Printf("cache: cannot stat %s: %v", path, err)
			return nil
		}
		rel, err := filepath.Rel(c.root, path)
		if err != nil {
			log.Printf("cache: cannot relativize %s: %v", path, err)
			return nil
		}
		entries[rel] = &cacheEntry{size: info.Size(), lastUsed: info.ModTime().UnixNano()}
		total += info.Size()
		return nil
	})
	if err != nil {
		log.Printf("cache: scan of %s stopped: %v", c.root, err)
	}
	c.entries = entries
	c.total = total
}

func (c *diskCache) pathOf(key string) string {
	return filepath.Join(c.root, key)
}

// chainDir maps a ciphertext path to its cache directory: every component is
// replaced by its sha1, so the directory tree mirrors the remote one without
// storing any file name.
func (c *diskCache) chainDir(cipherRel string) string {
	parts := []string{cacheDataDirName}
	clean := strings.Trim(cipherRel, "/")
	if clean != "" {
		for _, component := range strings.Split(clean, "/") {
			sum := sha1.Sum([]byte(component))
			parts = append(parts, hex.EncodeToString(sum[:]))
		}
	}
	return filepath.Join(parts...)
}

// chunkKey returns the cache key of one chunk of one version of a file.
func (c *diskCache) chunkKey(cipherRel string, id cacheIdentity, chunk int64) string {
	name := fmt.Sprintf("%d-%d-%d", id.size, id.mtime, chunk)
	return filepath.Join(c.chainDir(cipherRel), name)
}

// dirIVKey returns the cache key of the directory IV of cipherDir.
func (c *diskCache) dirIVKey(cipherDir string) string {
	return filepath.Join(c.chainDir(cipherDir), cacheDirIVFileName)
}

// fillLock serializes the cache fills of one file so that two readers of the
// same video cannot download the same chunk twice.
func (c *diskCache) fillLock(cipherRel string) *sync.Mutex {
	key := c.chainDir(cipherRel)
	c.fillMu.Lock()
	defer c.fillMu.Unlock()
	lock, ok := c.fills[key]
	if !ok {
		lock = &sync.Mutex{}
		c.fills[key] = lock
	}
	return lock
}

// get returns one cached chunk. The cached length is validated so that a
// truncated or partially written file is treated as a miss.
func (c *diskCache) get(cipherRel string, id cacheIdentity, chunk int64) ([]byte, bool) {
	if c.disabled || !id.known() {
		return nil, false
	}
	expected := chunkLength(id, chunk)
	if expected <= 0 {
		return nil, false
	}
	data, ok := c.read(c.chunkKey(cipherRel, id, chunk), expected)
	if ok {
		c.recordHit(int64(len(data)))
	} else {
		c.recordMiss()
	}
	return data, ok
}

func (c *diskCache) read(key string, expected int64) ([]byte, bool) {
	c.mu.Lock()
	entry, ok := c.entries[key]
	if ok {
		entry.lastUsed = time.Now().UnixNano()
	}
	c.mu.Unlock()
	if !ok {
		return nil, false
	}
	data, err := os.ReadFile(c.pathOf(key))
	if err != nil {
		c.drop(key)
		log.Printf("cache: cannot read %s: %v", key, err)
		return nil, false
	}
	if int64(len(data)) != expected {
		c.drop(key)
		log.Printf("cache: dropped %s, %d bytes cached but %d expected", key, len(data), expected)
		return nil, false
	}
	return data, true
}

func (c *diskCache) drop(key string) {
	c.mu.Lock()
	if entry, ok := c.entries[key]; ok {
		delete(c.entries, key)
		c.total -= entry.size
	}
	c.mu.Unlock()
	if err := os.Remove(c.pathOf(key)); err != nil && !errors.Is(err, os.ErrNotExist) {
		log.Printf("cache: cannot remove %s: %v", key, err)
	}
}

// put stores one chunk, evicting older entries when the budget is exceeded.
func (c *diskCache) put(cipherRel string, id cacheIdentity, chunk int64, data []byte) {
	c.putFile(c.chunkKey(cipherRel, id, chunk), data, cipherRel)
}

// dirIVGet reads the cached directory IV of cipherDir, honouring ttl (0 means
// no expiry).
func (c *diskCache) dirIVGet(cipherDir string, ttl time.Duration) ([]byte, bool) {
	if c.disabled {
		return nil, false
	}
	key := c.dirIVKey(cipherDir)
	full := c.pathOf(key)
	info, err := os.Stat(full)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			log.Printf("cache: cannot stat %s: %v", key, err)
		}
		c.forget(key)
		return nil, false
	}
	if ttl > 0 && time.Since(info.ModTime()) > ttl {
		c.drop(key)
		return nil, false
	}
	data, err := os.ReadFile(full)
	if err != nil {
		c.drop(key)
		log.Printf("cache: cannot read %s: %v", key, err)
		return nil, false
	}
	c.recordHit(int64(len(data)))
	return data, true
}

// dirIVPut stores the directory IV of cipherDir; its modification time is the
// timestamp used by dirIVGet's ttl check.
func (c *diskCache) dirIVPut(cipherDir string, data []byte) {
	c.putFile(c.dirIVKey(cipherDir), data, "diriv:"+cipherDir)
}

// invalidateDirIV drops only the cached directory IV of cipherDir; the blocks
// of its children are left untouched.
func (c *diskCache) invalidateDirIV(cipherDir string) {
	if c.disabled {
		return
	}
	c.drop(c.dirIVKey(cipherDir))
}

func (c *diskCache) putFile(key string, data []byte, owner string) {
	if c.disabled {
		return
	}
	if c.isExcluded(owner) {
		return
	}
	full := c.pathOf(key)
	if err := os.MkdirAll(filepath.Dir(full), cacheDirPermission); err != nil {
		c.fail(owner, fmt.Errorf("create %s: %w", filepath.Dir(full), err))
		return
	}
	temp, err := os.CreateTemp(c.tmpDir, tempFilePattern)
	if err != nil {
		c.fail(owner, fmt.Errorf("create temporary in %s: %w", c.tmpDir, err))
		return
	}
	tempPath := temp.Name()
	if _, err := temp.Write(data); err != nil {
		temp.Close()
		os.Remove(tempPath)
		c.fail(owner, fmt.Errorf("write %s: %w", tempPath, err))
		return
	}
	if err := temp.Close(); err != nil {
		os.Remove(tempPath)
		c.fail(owner, fmt.Errorf("close %s: %w", tempPath, err))
		return
	}
	if err := os.Chmod(tempPath, cacheFilePermission); err != nil {
		log.Printf("cache: cannot chmod %s: %v", tempPath, err)
	}
	if err := os.Rename(tempPath, full); err != nil {
		os.Remove(tempPath)
		c.fail(owner, fmt.Errorf("rename into %s: %w", full, err))
		return
	}
	c.mu.Lock()
	if previous, ok := c.entries[key]; ok {
		c.total -= previous.size
	}
	c.entries[key] = &cacheEntry{size: int64(len(data)), lastUsed: time.Now().UnixNano()}
	c.total += int64(len(data))
	evicted := 0
	if c.total > c.limit {
		evicted = c.evictLocked()
	}
	total := c.total
	c.mu.Unlock()
	if evicted > 0 {
		log.Printf("cache: evicted %d entries, %d MiB cached of %d MiB limit", evicted, total/bytesPerMiB, c.limit/bytesPerMiB)
	}
	c.recordStored(int64(len(data)))
}

func (c *diskCache) isExcluded(owner string) bool {
	c.failMu.Lock()
	defer c.failMu.Unlock()
	return c.excluded[owner]
}

// fail marks owner as uncacheable so a full disk does not cost one failed write
// per chunk for the rest of the session.
func (c *diskCache) fail(owner string, err error) {
	log.Printf("cache: cannot store %s, caching it is disabled for this session: %v", owner, err)
	c.failMu.Lock()
	c.excluded[owner] = true
	c.failMu.Unlock()
}

func (c *diskCache) forget(key string) {
	c.mu.Lock()
	delete(c.entries, key)
	c.mu.Unlock()
}

// evictLocked removes least recently used entries until the usage drops below
// the target percentage. The caller must hold c.mu.
func (c *diskCache) evictLocked() int {
	target := c.limit * cacheEvictTargetPercent / 100
	type item struct {
		key   string
		entry *cacheEntry
	}
	items := make([]item, 0, len(c.entries))
	for key, entry := range c.entries {
		items = append(items, item{key: key, entry: entry})
	}
	sort.Slice(items, func(i, j int) bool {
		return items[i].entry.lastUsed < items[j].entry.lastUsed
	})
	removed := 0
	for _, it := range items {
		if c.total <= target {
			break
		}
		full := c.pathOf(it.key)
		if err := os.Remove(full); err != nil && !errors.Is(err, os.ErrNotExist) {
			log.Printf("cache: cannot evict %s: %v", full, err)
		}
		// Empty chunk directories are removed best effort; a failure only means
		// an unused directory stays behind. The root data directory itself is
		// never pruned.
		parent := filepath.Dir(full)
		if parent != c.dataDir {
			if err := os.Remove(parent); err != nil && !errors.Is(err, os.ErrNotExist) {
				log.Printf("cache: cannot prune %s: %v", parent, err)
			}
		}
		delete(c.entries, it.key)
		c.total -= it.entry.size
		removed++
	}
	return removed
}

// invalidate drops every cached block of cipherRel. Because the cache tree
// follows the ciphertext tree, invalidating a directory also drops the blocks of
// everything below it, so renames and deletes leave no orphaned chunks.
func (c *diskCache) invalidate(cipherRel string) {
	if c.disabled || cipherRel == "" {
		return
	}
	dirRel := c.chainDir(cipherRel)
	prefix := dirRel + string(filepath.Separator)
	c.mu.Lock()
	for key, entry := range c.entries {
		if strings.HasPrefix(key, prefix) {
			delete(c.entries, key)
			c.total -= entry.size
		}
	}
	c.mu.Unlock()
	if err := os.RemoveAll(c.pathOf(dirRel)); err != nil && !errors.Is(err, os.ErrNotExist) {
		log.Printf("cache: cannot invalidate %s: %v", cipherRel, err)
	}
}

func (c *diskCache) recordHit(bytes int64) {
	c.statsMu.Lock()
	c.hits++
	c.bytesServed += bytes
	c.statsMu.Unlock()
	c.logStats(false)
}

func (c *diskCache) recordMiss() {
	c.statsMu.Lock()
	c.misses++
	c.statsMu.Unlock()
}

func (c *diskCache) recordStored(bytes int64) {
	c.statsMu.Lock()
	c.bytesStored += bytes
	c.statsMu.Unlock()
}

func (c *diskCache) logStats(force bool) {
	c.statsMu.Lock()
	if !force && time.Since(c.lastStats) < cacheStatsLogInterval {
		c.statsMu.Unlock()
		return
	}
	hits, misses := c.hits, c.misses
	stored, served := c.bytesStored, c.bytesServed
	c.lastStats = time.Now()
	c.statsMu.Unlock()

	c.mu.Lock()
	total, files := c.total, len(c.entries)
	c.mu.Unlock()

	log.Printf("cache: hit=%d miss=%d downloaded=%dMiB served=%dMiB cached=%dMiB/%dMiB files=%d",
		hits, misses, stored/bytesPerMiB, served/bytesPerMiB, total/bytesPerMiB, c.limit/bytesPerMiB, files)
}
