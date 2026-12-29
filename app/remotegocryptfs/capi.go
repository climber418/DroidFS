package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"bytes"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"runtime/debug"
	"strings"
	"sync"
	"syscall"
)

// main is required to build the package with -buildmode=c-shared.
func main() {}

var logRedirectOnce sync.Once

// gcfr_set_log_file redirects the Go engine stdout/stderr and the standard
// logger into an app-private file. The Honor test device blocks app logcat
// tags, so this file is the only way to inspect engine failures on device.
//
//export gcfr_set_log_file
func gcfr_set_log_file(logPath string) {
	// Clone because the JNI UTF storage is released as soon as the call returns.
	logPath = strings.Clone(logPath)
	logRedirectOnce.Do(func() {
		// A runtime throw on device otherwise prints only the first frames to
		// the redirected stderr; ask for every goroutine stack.
		debug.SetTraceback("all")
		if logPath == "" {
			return
		}
		if err := os.MkdirAll(filepath.Dir(logPath), 0o700); err != nil {
			log.Printf("remote gocryptfs: cannot create log directory: %v", err)
			return
		}
		f, err := os.OpenFile(logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600)
		if err != nil {
			log.Printf("remote gocryptfs: cannot open log file %s: %v", logPath, err)
			return
		}
		fd := int(f.Fd())
		// arm64 Linux only provides dup3; dup2 is not wired there.
		if err := syscall.Dup3(fd, int(os.Stdout.Fd()), 0); err != nil {
			fmt.Fprintf(os.Stderr, "dup3 stdout failed: %v\n", err)
		}
		if err := syscall.Dup3(fd, int(os.Stderr.Fd()), 0); err != nil {
			fmt.Fprintf(os.Stderr, "dup3 stderr failed: %v\n", err)
		}
		log.SetOutput(f)
		log.Printf("=== remote gocryptfs stdio session starts, pid=%d ===", os.Getpid())
	})
}

// JSON payloads. Keeping the C surface at plain strings avoids hand written JNI
// object construction for every directory listing.
type listEntryJSON struct {
	Name  string `json:"name"`
	Type  int    `json:"type"`
	Size  int64  `json:"size"`
	MTime int64  `json:"mtime"`
}

type statJSON struct {
	Type  int   `json:"type"`
	Size  int64 `json:"size"`
	MTime int64 `json:"mtime"`
}

func modeOf(isDir bool) int {
	if isDir {
		return statusDir
	}
	return statusFile
}

//export gcfr_init
func gcfr_init(baseURL string, user string, pass string, cipherRoot string, password []byte,
	cacheDir string, tempDir string, cacheLimit int64) int {
	// These strings alias JNI-owned UTF storage that is released when the
	// native call returns, while the WebDAV client and session retain them for
	// their whole lifetime. Copy at the boundary to avoid use-after-free.
	baseURL = strings.Clone(baseURL)
	user = strings.Clone(user)
	pass = strings.Clone(pass)
	cipherRoot = strings.Clone(cipherRoot)
	cacheDir = strings.Clone(cacheDir)
	tempDir = strings.Clone(tempDir)
	// The password slice also aliases the JNI byte array; detach it before it
	// travels into key derivation.
	password = bytes.Clone(password)
	sessionID, err := openSession(baseURL, user, pass, cipherRoot, password, cacheDir, tempDir, cacheLimit)
	if err != nil {
		log.Printf("remote gocryptfs: session init failed: %v", err)
	} else {
		log.Printf("gcfr_init ok: sessionID=%d cache=%q temp=%q limit=%d",
			sessionID, cacheDir, tempDir, cacheLimit)
	}
	return sessionID
}

//export gcfr_close
func gcfr_close(sessionID int) {
	dropSession(sessionID)
}

// gcfr_is_closed reports whether the session has already been closed.
//
//export gcfr_is_closed
func gcfr_is_closed(sessionID int) bool {
	sessionsMu.Lock()
	defer sessionsMu.Unlock()
	_, ok := sessions[sessionID]
	return !ok
}

// gcfr_list writes a JSON array of directory entries into dst and returns its
// length. When dst is too small nothing is copied and the required length is
// returned, so callers can retry with a larger buffer. A negative result is an
// error.
//
//export gcfr_list
func gcfr_list(sessionID int, plainDir string, dst []byte) int {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return -1
	}
	entries, err := current.readDir(plainDir)
	if err != nil {
		log.Printf("remote gocryptfs: cannot list %s: %v", plainDir, err)
		return -1
	}
	items := make([]listEntryJSON, 0, len(entries))
	for _, entry := range entries {
		items = append(items, listEntryJSON{
			Name:  entry.name,
			Type:  modeOf(entry.isDir),
			Size:  entry.size,
			MTime: entry.mtime,
		})
	}
	return writeJSON(dst, jsonString(items))
}

// gcfr_stat writes a JSON object describing plainPath into dst. An empty result
// means the path does not exist. A negative result is an error.
//
//export gcfr_stat
func gcfr_stat(sessionID int, plainPath string, dst []byte) int {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return -1
	}
	entry, err := current.stat(plainPath)
	if err != nil {
		log.Printf("remote gocryptfs: cannot stat %s: %v", plainPath, err)
		return -1
	}
	if entry == nil {
		return writeJSON(dst, "")
	}
	return writeJSON(dst, jsonString(statJSON{
		Type:  modeOf(entry.isDir),
		Size:  entry.size,
		MTime: entry.mtime,
	}))
}

//export gcfr_open
func gcfr_open(sessionID int, plainPath string, flags uint32) int {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return -1
	}
	handleID, err := current.open(plainPath, flags)
	if err != nil {
		log.Printf("remote gocryptfs: cannot open %s: %v", plainPath, err)
		return -1
	}
	return handleID
}

//export gcfr_create
func gcfr_create(sessionID int, plainPath string, flags uint32, mode uint32) int {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return -1
	}
	handleID, err := current.create(plainPath, flags)
	if err != nil {
		log.Printf("remote gocryptfs: cannot create %s: %v", plainPath, err)
		return -1
	}
	return handleID
}

//export gcfr_read
func gcfr_read(sessionID int, handleID int, offset uint64, dst []byte) int {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return 0
	}
	read, err := current.read(handleID, offset, dst)
	if err != nil {
		log.Printf("remote gocryptfs: read failed at %d: %v", offset, err)
		return 0
	}
	return read
}

//export gcfr_write
func gcfr_write(sessionID int, handleID int, offset uint64, src []byte) int {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return 0
	}
	written, err := current.write(handleID, offset, src)
	if err != nil {
		log.Printf("remote gocryptfs: write failed at %d: %v", offset, err)
		return 0
	}
	return written
}

//export gcfr_truncate
func gcfr_truncate(sessionID int, handleID int, size uint64) bool {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return false
	}
	return current.truncate(handleID, size) == nil
}

//export gcfr_close_file
func gcfr_close_file(sessionID int, handleID int) bool {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return false
	}
	return current.closeFile(handleID) == nil
}

//export gcfr_unlink
func gcfr_unlink(sessionID int, plainPath string) bool {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return false
	}
	return current.unlink(plainPath) == nil
}

//export gcfr_rename
func gcfr_rename(sessionID int, oldPath string, newPath string) bool {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return false
	}
	return current.rename(oldPath, newPath) == nil
}

//export gcfr_mkdir
func gcfr_mkdir(sessionID int, plainPath string, mode uint32) bool {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return false
	}
	return current.mkdir(plainPath) == nil
}

//export gcfr_rmdir
func gcfr_rmdir(sessionID int, plainPath string) bool {
	current, err := getSession(sessionID)
	if err != nil {
		log.Printf("remote gocryptfs: %v", err)
		return false
	}
	return current.rmdir(plainPath) == nil
}

// writeJSON copies data into dst and returns its length. When dst is smaller
// than data only the required length is returned.
func writeJSON(dst []byte, data string) int {
	if len(dst) < len(data) {
		return len(data)
	}
	copy(dst, data)
	return len(data)
}
