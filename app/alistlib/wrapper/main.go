package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/OpenListTeam/OpenList/v4/alistlib/internal"
	"github.com/OpenListTeam/OpenList/v4/cmd"
	"github.com/OpenListTeam/OpenList/v4/cmd/flags"
	"github.com/OpenListTeam/OpenList/v4/internal/bootstrap"
	"github.com/OpenListTeam/OpenList/v4/internal/conf"
	"github.com/OpenListTeam/OpenList/v4/internal/db"
	"github.com/OpenListTeam/OpenList/v4/internal/model"
	"github.com/OpenListTeam/OpenList/v4/internal/op"
	"github.com/OpenListTeam/OpenList/v4/pkg/utils"
	"github.com/OpenListTeam/OpenList/v4/server"
	"github.com/gin-gonic/gin"
	log "github.com/sirupsen/logrus"
	"gorm.io/gorm"
)

// Embedded AList (OpenList) server, exported to Android through a JNI C
// interface (see app/src/main/native/alistlib_jni.c).
//
// Only the lifecycle helpers DroidFS needs are exposed: configure the data
// directory, initialise, set the admin password used by the WebDAV endpoint,
// create/update a storage, start and stop the server. Logs are buffered here and
// polled by the Java side to avoid shipping Java callbacks through cgo.

const (
	shutdownDefaultTimeoutMs = 5000
	// maxStoredLogBytes bounds the in-memory log ring buffer.
	maxStoredLogBytes = 64 << 10
	logTimeLayout     = "15:04:05"
	errorCodeOK       = 0
	errorCodeFailure  = -1
)

var (
	httpSrv, httpsSrv, unixSrv *http.Server
	initialized                bool

	logMu     sync.Mutex
	logBuffer []byte

	// stdioFile keeps the redirected stdout/stderr file alive for the process
	// lifetime so its descriptor is not closed by a finalizer.
	stdioFile *os.File
	stdioOnce sync.Once
)

// main is required to build the package with -buildmode=c-shared.
func main() {}

func appendLog(level int16, msg string) {
	entry := fmt.Sprintf("%s [%d] %s\n", time.Now().Format(logTimeLayout), level, msg)
	logMu.Lock()
	logBuffer = append(logBuffer, entry...)
	if len(logBuffer) > maxStoredLogBytes {
		logBuffer = logBuffer[len(logBuffer)-maxStoredLogBytes:]
	}
	logMu.Unlock()
}

// tracef keeps lifecycle diagnostics in two places: the in-memory ring buffer
// polled by Kotlin and stdio.log (readable via `run-as` on debug builds),
// because OEM logcat restrictions can hide the app's own Log tags.
func tracef(format string, args ...any) {
	msg := fmt.Sprintf(format, args...)
	appendLog(4, msg)
	if stdioFile != nil {
		fmt.Fprintf(stdioFile, "[trace %s] %s\n", time.Now().Format(logTimeLayout), msg)
	}
}

//export alist_set_config_data
func alist_set_config_data(dataDir string) {
	redirectStdio(dataDir)
	// The argument aliases JNI-owned UTF storage that is released as soon as
	// this call returns; clone it because flags.DataDir outlives the call.
	flags.DataDir = strings.Clone(dataDir)
}

// redirectStdio sends stdout/stderr (logrus output and Go runtime fatal
// messages alike) to <dataDir>/stdio.log. Android discards stdio for regular
// applications, which otherwise makes native startup failures silent.
func redirectStdio(dataDir string) {
	stdioOnce.Do(func() {
		if err := os.MkdirAll(dataDir, 0o700); err != nil {
			return
		}
		f, err := os.OpenFile(filepath.Join(dataDir, "stdio.log"),
			os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600)
		if err != nil {
			return
		}
		stdioFile = f
		fd := int(f.Fd())
		// arm64 Linux only provides dup3; dup2 is not wired there.
		if err := syscall.Dup3(fd, int(os.Stdout.Fd()), 0); err != nil {
			fmt.Fprintf(os.Stderr, "dup3 stdout failed: %v\n", err)
		}
		if err := syscall.Dup3(fd, int(os.Stderr.Fd()), 0); err != nil {
			fmt.Fprintf(os.Stderr, "dup3 stderr failed: %v\n", err)
		}
		fmt.Fprintf(f, "\n=== alist stdio session starts, pid=%d ===\n", os.Getpid())
	})
}

//export alist_init
func alist_init() int {
	if initialized {
		return errorCodeOK
	}
	tracef("alist_init: calling cmd.Init")
	cmd.Init()
	tracef("alist_init: cmd.Init returned")
	if utils.Log == nil {
		appendLog(1, "utils.Log is nil after cmd.Init")
		return errorCodeFailure
	}
	utils.Log.SetFormatter(&internal.MyFormatter{OnLog: appendLog})
	flags.LogStd = false
	initialized = true
	tracef("alist_init: done")
	return errorCodeOK
}

//export alist_set_http_listen
func alist_set_http_listen(address string, port int64) int {
	// Clone for the same JNI lifetime reason as alist_set_config_data: the
	// address is read later by alist_start.
	conf.Conf.Scheme.Address = strings.Clone(address)
	conf.Conf.Scheme.HttpPort = int(port)
	conf.Conf.Scheme.HttpsPort = -1
	conf.Conf.Scheme.UnixFile = ""
	tracef("alist_set_http_listen: %s:%d", conf.Conf.Scheme.Address, port)
	return errorCodeOK
}

// defaultAdminUser is the local administrator created on a fresh database.
// This OpenList fork leaves setup to a web wizard (POST /api/public/init/setup)
// when OPENLIST_ADMIN_PASSWORD is unset; the embedded engine has no web UI
// walk-through, so provision the same admin account programmatically.
const defaultAdminUser = "admin"

// adminPermission mirrors model initAdmin/InitSetup permission bits:
// see hidden items, full WebDAV, archives and sharing.
//
// webdavManagePermission is bit 9 (model.CanWebdavManage). AList rejects WebDAV
// PUT/MKCOL/MOVE/COPY/DELETE with 403 while it is unset, which would leave the
// remote volume read-only for every DroidFS write (create, rename, delete).
const webdavManagePermission int32 = 1 << 9

const defaultAdminPermission = 0x71FF | webdavManagePermission

//export alist_set_admin_password
func alist_set_admin_password(password string) int {
	admin, err := op.GetAdmin()
	if err != nil {
		if !errors.Is(err, gorm.ErrRecordNotFound) {
			tracef("alist_set_admin_password: get admin failed: %v", err)
			appendLog(1, fmt.Sprintf("failed to get admin user: %v", err))
			return errorCodeFailure
		}
		tracef("alist_set_admin_password: no admin row, creating %q", defaultAdminUser)
		admin = &model.User{
			Username:   defaultAdminUser,
			Role:       model.ADMIN,
			BasePath:   "/",
			Authn:      "[]",
			Permission: defaultAdminPermission,
		}
		admin.SetPassword(password)
		if err := op.CreateUser(admin); err != nil {
			tracef("alist_set_admin_password: create admin failed: %v", err)
			appendLog(1, fmt.Sprintf("failed to create admin user: %v", err))
			return errorCodeFailure
		}
		cmd.DelAdminCacheOnline()
		tracef("alist_set_admin_password: admin created")
		return errorCodeOK
	}
	admin.SetPassword(password)
	// Databases created by earlier builds were provisioned without the WebDAV
	// manage bit, so grant it to existing administrators too.
	if admin.Permission&webdavManagePermission == 0 {
		admin.Permission |= webdavManagePermission
	}
	if err := op.UpdateUser(admin); err != nil {
		tracef("alist_set_admin_password: update admin failed: %v", err)
		appendLog(1, fmt.Sprintf("failed to update admin user: %v", err))
		return errorCodeFailure
	}
	cmd.DelAdminCacheOnline()
	tracef("alist_set_admin_password: admin password updated, permission=%d", admin.Permission)
	return errorCodeOK
}

//export alist_admin_user
func alist_admin_user(dst []byte) int {
	admin, err := op.GetAdmin()
	name := "admin"
	if err != nil {
		appendLog(1, fmt.Sprintf("failed to get admin user: %v", err))
	} else {
		name = admin.Username
	}
	return copyInto(dst, name)
}

// storageRegistrationTimeout bounds the wait for alist_start's background
// LoadStorages goroutine to register a database row in the in-memory map.
const (
	storageRegistrationTimeout = 60 * time.Second
	storageRegistrationPoll    = 200 * time.Millisecond
)

//export alist_add_storage
func alist_add_storage(storageJSON string) int {
	var storage model.Storage
	if err := json.Unmarshal([]byte(storageJSON), &storage); err != nil {
		tracef("alist_add_storage: invalid storage json: %v", err)
		appendLog(1, fmt.Sprintf("invalid storage json: %v", err))
		return errorCodeFailure
	}
	if storage.MountPath == "" || storage.Driver == "" {
		tracef("alist_add_storage: missing mount_path/driver")
		appendLog(1, "storage json must contain mount_path and driver")
		return errorCodeFailure
	}
	storage.MountPath = utils.FixAndCleanPath(storage.MountPath)
	tracef("alist_add_storage: mount=%s driver=%s", storage.MountPath, storage.Driver)
	// alist_start loads persisted storages in a background goroutine. A row
	// left by a previous run can exist in x_storages before its driver is
	// registered in op's in-memory map; a blind INSERT would then violate
	// the mount_path UNIQUE constraint. Wait for the background registration
	// and take the update path below.
	if _, dbErr := db.GetStorageByMountPath(storage.MountPath); dbErr == nil {
		deadline := time.Now().Add(storageRegistrationTimeout)
		for !op.HasStorage(storage.MountPath) && time.Now().Before(deadline) {
			time.Sleep(storageRegistrationPoll)
		}
		if !op.HasStorage(storage.MountPath) {
			tracef("alist_add_storage: stored %s did not register within %s", storage.MountPath, storageRegistrationTimeout)
			appendLog(1, fmt.Sprintf("stored storage %s did not finish loading", storage.MountPath))
			return errorCodeFailure
		}
	} else if !errors.Is(dbErr, gorm.ErrRecordNotFound) {
		tracef("alist_add_storage: lookup %s failed: %v", storage.MountPath, dbErr)
		appendLog(1, fmt.Sprintf("failed to query storage %s: %v", storage.MountPath, dbErr))
		return errorCodeFailure
	}
	if op.HasStorage(storage.MountPath) {
		storageDriver, err := op.GetStorageByMountPath(storage.MountPath)
		if err != nil {
			tracef("alist_add_storage: get existing %s failed: %v", storage.MountPath, err)
			appendLog(1, fmt.Sprintf("failed to get storage at %s: %v", storage.MountPath, err))
			return errorCodeFailure
		}
		current := storageDriver.GetStorage()
		if current.Driver != storage.Driver {
			tracef("alist_add_storage: driver mismatch %s != %s", current.Driver, storage.Driver)
			appendLog(1, fmt.Sprintf("driver of storage %s cannot be changed", storage.MountPath))
			return errorCodeFailure
		}
		current.Addition = storage.Addition
		current.WebdavPolicy = storage.WebdavPolicy
		current.Disabled = false
		if storage.Remark != "" {
			current.Remark = storage.Remark
		}
		if err := op.UpdateStorage(context.Background(), *current); err != nil {
			tracef("alist_add_storage: update %s failed: %v", storage.MountPath, err)
			appendLog(1, fmt.Sprintf("failed to update storage %s: %v", storage.MountPath, err))
			return errorCodeFailure
		}
		tracef("alist_add_storage: %s updated", storage.MountPath)
		appendLog(4, fmt.Sprintf("storage %s has been updated", storage.MountPath))
		return errorCodeOK
	}
	id, err := op.CreateStorage(context.Background(), storage)
	if err != nil {
		tracef("alist_add_storage: create %s failed: %v", storage.MountPath, err)
		appendLog(1, fmt.Sprintf("failed to create storage %s: %v", storage.MountPath, err))
		return errorCodeFailure
	}
	tracef("alist_add_storage: %s created id=%d", storage.MountPath, id)
	appendLog(4, fmt.Sprintf("storage %s has been created with id %d", storage.MountPath, id))
	return errorCodeOK
}

//export alist_start
func alist_start() {
	tracef("alist_start: enter")
	if conf.Conf.DelayedStart != 0 {
		utils.Log.Infof("delayed start for %d seconds", conf.Conf.DelayedStart)
		time.Sleep(time.Duration(conf.Conf.DelayedStart) * time.Second)
	}
	tracef("alist_start: InitOfflineDownloadTools")
	bootstrap.InitOfflineDownloadTools()
	tracef("alist_start: LoadStorages")
	bootstrap.LoadStorages()
	tracef("alist_start: InitTaskManager")
	bootstrap.InitTaskManager()
	if !flags.Debug && !flags.Dev {
		gin.SetMode(gin.ReleaseMode)
	}
	router := gin.New()
	router.Use(gin.LoggerWithWriter(log.StandardLogger().Out), gin.RecoveryWithWriter(log.StandardLogger().Out))
	server.Init(router)
	if conf.Conf.Scheme.HttpPort != -1 {
		address := fmt.Sprintf("%s:%d", conf.Conf.Scheme.Address, conf.Conf.Scheme.HttpPort)
		utils.Log.Infof("start HTTP server @ %s", address)
		tracef("alist_start: binding http %s", address)
		httpSrv = &http.Server{Addr: address, Handler: router}
		go func() {
			if err := httpSrv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
				tracef("alist_start: http listen error: %v", err)
				utils.Log.Errorf("failed to start http: %s", err.Error())
			}
		}()
	}
	if conf.Conf.Scheme.HttpsPort != -1 {
		address := fmt.Sprintf("%s:%d", conf.Conf.Scheme.Address, conf.Conf.Scheme.HttpsPort)
		utils.Log.Infof("start HTTPS server @ %s", address)
		httpsSrv = &http.Server{Addr: address, Handler: router}
		go func() {
			if err := httpsSrv.ListenAndServeTLS(conf.Conf.Scheme.CertFile, conf.Conf.Scheme.KeyFile); err != nil && err != http.ErrServerClosed {
				utils.Log.Errorf("failed to start https: %s", err.Error())
			}
		}()
	}
	if conf.Conf.Scheme.UnixFile != "" {
		unixPath := conf.Conf.Scheme.UnixFile
		utils.Log.Infof("start unix server @ %s", unixPath)
		unixSrv = &http.Server{Handler: router}
		go func() {
			listener, err := net.Listen("unix", unixPath)
			if err != nil {
				utils.Log.Errorf("failed to listen unix: %+v", err)
				return
			}
			mode, err := strconv.ParseUint(conf.Conf.Scheme.UnixFilePerm, 8, 32)
			if err != nil {
				utils.Log.Errorf("failed to parse socket file permission: %+v", err)
			} else if err := os.Chmod(unixPath, os.FileMode(mode)); err != nil {
				utils.Log.Errorf("failed to chmod socket file: %+v", err)
			}
			if err := unixSrv.Serve(listener); err != nil && err != http.ErrServerClosed {
				utils.Log.Errorf("failed to start unix: %s", err.Error())
			}
		}()
	}
	tracef("alist_start: setup complete")
}

//export alist_is_running
func alist_is_running() bool {
	return httpSrv != nil
}

//export alist_shutdown
func alist_shutdown(timeoutMs int64) int {
	timeout := time.Duration(timeoutMs) * time.Millisecond
	if timeout <= 0 {
		timeout = time.Duration(shutdownDefaultTimeoutMs) * time.Millisecond
	}
	if httpSrv != nil {
		if err := shutdownServer(httpSrv, timeout); err != nil {
			appendLog(1, fmt.Sprintf("http shutdown failed: %v", err))
			return errorCodeFailure
		}
		httpSrv = nil
	}
	if httpsSrv != nil {
		if err := shutdownServer(httpsSrv, timeout); err != nil {
			appendLog(1, fmt.Sprintf("https shutdown failed: %v", err))
			return errorCodeFailure
		}
		httpsSrv = nil
	}
	if unixSrv != nil {
		if err := shutdownServer(unixSrv, timeout); err != nil {
			appendLog(1, fmt.Sprintf("unix shutdown failed: %v", err))
			return errorCodeFailure
		}
		unixSrv = nil
	}
	return errorCodeOK
}

func shutdownServer(srv *http.Server, timeout time.Duration) error {
	db.Close()
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	return srv.Shutdown(ctx)
}

//export alist_logs
func alist_logs(dst []byte) int {
	logMu.Lock()
	defer logMu.Unlock()
	if len(dst) < len(logBuffer) {
		return len(logBuffer)
	}
	copied := copy(dst, logBuffer)
	logBuffer = nil
	return copied
}

// copyInto implements the "query then fetch" buffer protocol used by the JNI
// bridge: a too small buffer returns the required size without copying.
func copyInto(dst []byte, value string) int {
	if len(dst) < len(value) {
		return len(value)
	}
	return copy(dst, value)
}
