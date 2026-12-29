package main

import (
	"bytes"
	"context"
	"io/fs"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/net/webdav"

	"libgocryptfs/v2/internal/configfile"
	"libgocryptfs/v2/internal/contentenc"
	"libgocryptfs/v2/internal/cryptocore"
)

// These tests exercise the remote engine end to end: a real gocryptfs volume is
// created on disk (using libgocryptfs' own config/crypto packages), served over
// WebDAV, and then browsed/decrypted/written through the same code paths the app
// uses.

const (
	testPassword = "correct horse battery staple"
	// LogN is lowered to keep the test fast; the engine does not care.
	testLogN = 10
)

func createTestVolume(t *testing.T) string {
	t.Helper()
	volumeDir := t.TempDir()
	args := &configfile.CreateArgs{
		Filename:    filepath.Join(volumeDir, configfile.ConfDefaultName),
		Creator:     "DroidFS remote engine test",
		Password:    []byte(testPassword),
		LogN:        testLogN,
		LongNameMax: 255,
	}
	if err := configfile.Create(args, nil); err != nil {
		t.Fatalf("create volume: %v", err)
	}
	// The root directory IV is normally written by gocryptfs when the volume is
	// created.
	if err := os.WriteFile(filepath.Join(volumeDir, "gocryptfs.diriv"), cryptocore.RandBytes(16), 0o600); err != nil {
		t.Fatalf("write root diriv: %v", err)
	}
	return volumeDir
}

// requestCounter counts the requests the engine sends so the tests can assert
// that cached reads do not touch the network.
type requestCounter struct {
	mu        sync.Mutex
	gets      int
	propfinds int
}

func (c *requestCounter) wrap(next http.Handler) http.Handler {
	return http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		c.mu.Lock()
		switch request.Method {
		case http.MethodGet:
			c.gets++
		case "PROPFIND":
			c.propfinds++
		}
		c.mu.Unlock()
		next.ServeHTTP(writer, request)
	})
}

func (c *requestCounter) reset() {
	c.mu.Lock()
	c.gets, c.propfinds = 0, 0
	c.mu.Unlock()
}

func (c *requestCounter) counts() (int, int) {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.gets, c.propfinds
}

func startWebDAV(t *testing.T, dir string) (string, *requestCounter) {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	counter := &requestCounter{}
	handler := &webdav.Handler{
		FileSystem: webdav.Dir(dir),
		LockSystem: webdav.NewMemLS(),
		Prefix:     "/dav",
	}
	server := &http.Server{Handler: counter.wrap(handler)}
	go func() {
		if err := server.Serve(listener); err != nil && err != http.ErrServerClosed {
			t.Logf("webdav server stopped: %v", err)
		}
	}()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = server.Shutdown(ctx)
	})
	return "http://" + listener.Addr().String() + "/dav", counter
}

// openTestSession opens a session with caching disabled so the existing
// round-trip tests stay byte-for-byte network reads.
func openTestSession(t *testing.T, baseURL string) *session {
	t.Helper()
	sessionID, err := openSession(baseURL, "", "", "", []byte(testPassword), "", "", 0)
	if err != nil {
		t.Fatalf("openSession: %v", err)
	}
	if sessionID < 0 {
		t.Fatalf("openSession returned %d", sessionID)
	}
	t.Cleanup(func() { dropSession(sessionID) })
	current, err := getSession(sessionID)
	if err != nil {
		t.Fatalf("getSession: %v", err)
	}
	return current
}

// openTestSessionWithCache opens a session backed by a temporary cache
// directory with the given byte budget.
func openTestSessionWithCache(t *testing.T, baseURL, cacheDir string, limit int64) *session {
	t.Helper()
	sessionID, err := openSession(baseURL, "", "", "", []byte(testPassword), cacheDir, t.TempDir(), limit)
	if err != nil {
		t.Fatalf("openSession: %v", err)
	}
	if sessionID < 0 {
		t.Fatalf("openSession returned %d", sessionID)
	}
	t.Cleanup(func() { dropSession(sessionID) })
	current, err := getSession(sessionID)
	if err != nil {
		t.Fatalf("getSession: %v", err)
	}
	return current
}

func mustWriteFile(t *testing.T, current *session, plainPath string, content []byte) {
	t.Helper()
	handle, err := current.create(plainPath, uint32(os.O_WRONLY))
	if err != nil {
		t.Fatalf("create %s: %v", plainPath, err)
	}
	if len(content) > 0 {
		if _, err := current.write(handle, 0, content); err != nil {
			t.Fatalf("write %s: %v", plainPath, err)
		}
	}
	if err := current.closeFile(handle); err != nil {
		t.Fatalf("closeFile %s: %v", plainPath, err)
	}
}

func readWhole(t *testing.T, current *session, plainPath string) []byte {
	t.Helper()
	entry, err := current.stat(plainPath)
	if err != nil || entry == nil {
		t.Fatalf("stat %s: %v (entry %v)", plainPath, err, entry)
	}
	handle, err := current.open(plainPath, uint32(os.O_RDONLY))
	if err != nil {
		t.Fatalf("open %s: %v", plainPath, err)
	}
	defer current.closeFile(handle)
	result := make([]byte, entry.size)
	var offset uint64
	for offset < uint64(entry.size) {
		read, err := current.read(handle, offset, result[offset:])
		if err != nil {
			t.Fatalf("read %s at %d: %v", plainPath, offset, err)
		}
		if read == 0 {
			t.Fatalf("read %s stopped at %d/%d", plainPath, offset, entry.size)
		}
		offset += uint64(read)
	}
	return result
}

func TestRemoteVolumeRoundTrip(t *testing.T) {
	baseURL, _ := startWebDAV(t, createTestVolume(t))
	current := openTestSession(t, baseURL)

	small := []byte("hello remote gocryptfs\n")
	mustWriteFile(t, current, "/hello.txt", small)

	// A payload spanning several 4 KiB blocks checks the ranged read path.
	large := bytes.Repeat([]byte("0123456789abcdef"), 2048)
	mustWriteFile(t, current, "/large.bin", large)

	// A name whose ciphertext does not fit into a directory entry must go
	// through the gocryptfs.longname mechanism. Plaintext names stay below the
	// 255 byte limit gocryptfs enforces.
	longName := "/" + strings.Repeat("long-name-", 20) + ".bin"
	mustWriteFile(t, current, longName, []byte("long name payload"))

	entries, err := current.readDir("/")
	if err != nil {
		t.Fatalf("readDir: %v", err)
	}
	found := make(map[string]dirEntry, len(entries))
	for _, entry := range entries {
		found[entry.name] = entry
	}
	for _, name := range []string{"hello.txt", "large.bin", strings.TrimPrefix(longName, "/")} {
		if _, ok := found[name]; !ok {
			t.Fatalf("readDir is missing %q", name)
		}
	}

	if got := readWhole(t, current, "/hello.txt"); !bytes.Equal(got, small) {
		t.Fatalf("hello.txt content mismatch: %q", got)
	}
	if got := readWhole(t, current, "/large.bin"); !bytes.Equal(got, large) {
		t.Fatalf("large.bin content mismatch (%d bytes read)", len(got))
	}
	if got := readWhole(t, current, longName); string(got) != "long name payload" {
		t.Fatalf("long name content mismatch: %q", got)
	}

	// Empty files must round trip too.
	mustWriteFile(t, current, "/empty.txt", nil)
	if entry, err := current.stat("/empty.txt"); err != nil || entry == nil || entry.size != 0 {
		t.Fatalf("empty file stat: %v %v", entry, err)
	}

	// Partial reads (what the video player does when seeking) must hit the right
	// blocks.
	handle, err := current.open("/large.bin", uint32(os.O_RDONLY))
	if err != nil {
		t.Fatalf("open large.bin: %v", err)
	}
	defer current.closeFile(handle)
	for _, offset := range []uint64{1, 4095, 4096, 12345} {
		buff := make([]byte, 512)
		read, err := current.read(handle, offset, buff)
		if err != nil {
			t.Fatalf("read at %d: %v", offset, err)
		}
		if !bytes.Equal(buff[:read], large[offset:offset+uint64(read)]) {
			t.Fatalf("partial read at %d returned wrong bytes", offset)
		}
	}

	// Directory creation, rename and removal.
	if err := current.mkdir("/sub"); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	mustWriteFile(t, current, "/sub/child.txt", []byte("child"))
	if err := current.rename("/sub/child.txt", "/sub/renamed.txt"); err != nil {
		t.Fatalf("rename: %v", err)
	}
	if got := readWhole(t, current, "/sub/renamed.txt"); string(got) != "child" {
		t.Fatalf("renamed file content mismatch: %q", got)
	}
	if err := current.unlink("/sub/renamed.txt"); err != nil {
		t.Fatalf("unlink: %v", err)
	}
	if entry, err := current.stat("/sub/renamed.txt"); err != nil || entry != nil {
		t.Fatalf("deleted file still visible: %v %v", entry, err)
	}
	if err := current.rmdir("/sub"); err != nil {
		t.Fatalf("rmdir: %v", err)
	}

	// Overwriting an existing file must replace its content completely.
	mustWriteFile(t, current, "/hello.txt", []byte("replaced"))
	if got := readWhole(t, current, "/hello.txt"); string(got) != "replaced" {
		t.Fatalf("overwrite failed: %q", got)
	}
}

func TestRemoteVolumeWrongPassword(t *testing.T) {
	baseURL, _ := startWebDAV(t, createTestVolume(t))
	sessionID, err := openSession(baseURL, "", "", "", []byte("not the password"), "", "", 0)
	if err == nil {
		t.Fatalf("expected an error for a wrong password")
	}
	if sessionID != -2 {
		t.Fatalf("expected error code -2, got %d", sessionID)
	}
}

// cachedBytes sums the files stored below the cache directory.
func cachedBytes(t *testing.T, root string) int64 {
	t.Helper()
	var total int64
	err := filepath.WalkDir(root, func(_ string, entry fs.DirEntry, walkErr error) error {
		if walkErr != nil || entry.IsDir() {
			return nil
		}
		info, err := entry.Info()
		if err != nil {
			return nil
		}
		total += info.Size()
		return nil
	})
	if err != nil {
		t.Fatalf("walk %s: %v", root, err)
	}
	return total
}

// TestRemoteVolumeEmptyFile checks that an empty file still uploads its header.
// Some remote backends (the 189 driver behind AList) reject a zero length PUT
// with 500, so the engine must never send one.
func TestRemoteVolumeEmptyFile(t *testing.T) {
	volumeDir := createTestVolume(t)
	baseURL, _ := startWebDAV(t, volumeDir)
	current := openTestSession(t, baseURL)

	mustWriteFile(t, current, "/empty.bin", nil)
	entry, err := current.stat("/empty.bin")
	if err != nil || entry == nil {
		t.Fatalf("stat /empty.bin: %v (entry %v)", err, entry)
	}
	if entry.size != 0 {
		t.Fatalf("empty file reports %d bytes", entry.size)
	}
	if got := readWhole(t, current, "/empty.bin"); len(got) != 0 {
		t.Fatalf("empty file returned %d bytes", len(got))
	}

	var cipherSizes []int64
	err = filepath.WalkDir(volumeDir, func(walkPath string, entry fs.DirEntry, walkErr error) error {
		if walkErr != nil || entry.IsDir() || strings.HasPrefix(entry.Name(), "gocryptfs.") {
			return nil
		}
		info, infoErr := entry.Info()
		if infoErr != nil {
			return nil
		}
		cipherSizes = append(cipherSizes, info.Size())
		return nil
	})
	if err != nil {
		t.Fatalf("walk %s: %v", volumeDir, err)
	}
	if len(cipherSizes) != 1 {
		t.Fatalf("expected one ciphertext file, got %d", len(cipherSizes))
	}
	if cipherSizes[0] != contentenc.HeaderLen {
		t.Fatalf("empty file ciphertext is %d bytes, want %d", cipherSizes[0], contentenc.HeaderLen)
	}
}

func TestRemoteVolumeCache(t *testing.T) {
	baseURL, counter := startWebDAV(t, createTestVolume(t))
	cacheDir := t.TempDir()
	current := openTestSessionWithCache(t, baseURL, cacheDir, 64<<20)

	// Several cache chunks worth of payload.
	content := bytes.Repeat([]byte("cache-me-please"), 300000)
	mustWriteFile(t, current, "/cached.bin", content)

	// The first read downloads and stores the ciphertext.
	if got := readWhole(t, current, "/cached.bin"); !bytes.Equal(got, content) {
		t.Fatalf("first read mismatch (%d bytes)", len(got))
	}
	if cachedBytes(t, cacheDir) == 0 {
		t.Fatalf("cache directory stayed empty")
	}

	// A second read must not touch the network.
	counter.reset()
	if got := readWhole(t, current, "/cached.bin"); !bytes.Equal(got, content) {
		t.Fatalf("cached read mismatch (%d bytes)", len(got))
	}
	if gets, _ := counter.counts(); gets != 0 {
		t.Fatalf("cached read still issued %d GETs", gets)
	}

	// Overwriting invalidates the cached blocks.
	mustWriteFile(t, current, "/cached.bin", []byte("replaced content"))
	counter.reset()
	if got := readWhole(t, current, "/cached.bin"); string(got) != "replaced content" {
		t.Fatalf("overwrite served stale content: %q", got)
	}
	if gets, _ := counter.counts(); gets == 0 {
		t.Fatalf("expected GETs after the overwrite invalidated the cache")
	}
}

func TestRemoteVolumeCacheEviction(t *testing.T) {
	baseURL, _ := startWebDAV(t, createTestVolume(t))
	cacheDir := t.TempDir()
	const limit = 1 << 20
	current := openTestSessionWithCache(t, baseURL, cacheDir, limit)

	content := bytes.Repeat([]byte("evict-me"), 700000) // ~4.9 MiB
	mustWriteFile(t, current, "/big.bin", content)
	if got := readWhole(t, current, "/big.bin"); !bytes.Equal(got, content) {
		t.Fatalf("read mismatch with a tiny cache budget (%d bytes)", len(got))
	}
	if used := cachedBytes(t, cacheDir); used > limit {
		t.Fatalf("cache uses %d bytes, limit is %d", used, limit)
	}
}

// logCacheTree prints the cached paths so a rename can be inspected in the test
// output (`go test -v`).
func logCacheTree(t *testing.T, root, label string) {
	t.Helper()
	t.Logf("--- cache tree %s ---", label)
	err := filepath.WalkDir(root, func(path string, entry fs.DirEntry, walkErr error) error {
		if walkErr != nil || entry.IsDir() {
			return nil
		}
		rel, err := filepath.Rel(root, path)
		if err != nil {
			return nil
		}
		info, _ := entry.Info()
		size := int64(0)
		if info != nil {
			size = info.Size()
		}
		t.Logf("%s (%d bytes)", rel, size)
		return nil
	})
	if err != nil {
		t.Fatalf("walk %s: %v", root, err)
	}
}

// TestRemoteVolumeCacheInvalidatedByRename checks that renaming a directory
// drops the cached blocks of everything below it, so no orphaned chunks survive.
func TestRemoteVolumeCacheInvalidatedByRename(t *testing.T) {
	baseURL, counter := startWebDAV(t, createTestVolume(t))
	cacheDir := t.TempDir()
	current := openTestSessionWithCache(t, baseURL, cacheDir, 64<<20)

	if err := current.mkdir("/folder"); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	content := bytes.Repeat([]byte("dir-rename"), 120000)
	mustWriteFile(t, current, "/folder/inner.bin", content)
	if got := readWhole(t, current, "/folder/inner.bin"); !bytes.Equal(got, content) {
		t.Fatalf("read before the rename mismatch (%d bytes)", len(got))
	}
	logCacheTree(t, cacheDir, "before rename")
	beforeRename := cachedBytes(t, cacheDir)
	if beforeRename == 0 {
		t.Fatalf("nothing was cached before the rename")
	}

	if err := current.rename("/folder", "/moved"); err != nil {
		t.Fatalf("rename directory: %v", err)
	}
	logCacheTree(t, cacheDir, "after rename")
	if afterRename := cachedBytes(t, cacheDir); afterRename >= beforeRename {
		t.Fatalf("directory rename kept %d bytes cached (was %d)", afterRename, beforeRename)
	}

	counter.reset()
	if got := readWhole(t, current, "/moved/inner.bin"); !bytes.Equal(got, content) {
		t.Fatalf("read after the rename mismatch (%d bytes)", len(got))
	}
	if gets, _ := counter.counts(); gets == 0 {
		t.Fatalf("expected GETs for the file below the renamed directory")
	}
}
