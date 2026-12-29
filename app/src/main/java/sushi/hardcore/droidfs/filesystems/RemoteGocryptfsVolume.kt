package sushi.hardcore.droidfs.filesystems

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.explorers.ExplorerElement
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.math.min

/**
 * Read/write gocryptfs volume living on a WebDAV server (typically the embedded
 * AList server exposing a 189 cloud drive).
 *
 * The Go engine (app/remotegocryptfs) does the WebDAV I/O and the gocryptfs
 * crypto; this class only maps its JNI surface onto [EncryptedVolume] so that
 * the existing explorer and media players work unchanged.
 */
class RemoteGocryptfsVolume private constructor(private val sessionID: Int) : EncryptedVolume() {
    companion object {
        private const val TAG = "RemoteGocryptfsVolume"
        private const val MAX_KERNEL_WRITE = 128 * 1024
        private const val MILLIS_PER_SECOND = 1000
        private const val EMPTY_JSON = ""
        private const val JSON_ERROR = -1
        private const val DEFAULT_DIR_MODE = 448 // 0700, same as GocryptfsVolume

        const val ERROR_INVALID_CONFIG = -1
        const val ERROR_WRONG_PASSWORD = -2
        const val ERROR_UNSUPPORTED_FORMAT = -3

        private const val LOG_DIR_NAME = "remotegocryptfs"
        private const val LOG_FILE_NAME = "stdio.log"

        init {
            System.loadLibrary("remotegocryptfs_jni")
        }

        private external fun nativeInit(
            baseUrl: String,
            user: String,
            password: String,
            cipherRoot: String,
            volumePassword: ByteArray,
            cacheDirPath: String,
            tempDirPath: String,
            cacheLimitBytes: Long,
        ): Int

        private external fun nativeSetLogFile(logFilePath: String)

        /**
         * Prepares the app-private file receiving the Go engine stdout/stderr.
         * The Honor test device blocks app logcat tags, so engine diagnostics
         * are only available through this file.
         */
        fun prepareLogFile(context: Context): String {
            val directory = File(context.filesDir, LOG_DIR_NAME)
            if (!directory.exists() && !directory.mkdirs()) {
                Log.w(TAG, "failed to create engine log directory $directory")
            }
            return File(directory, LOG_FILE_NAME).absolutePath
        }

        /**
         * Opens a remote gocryptfs volume.
         *
         * @param baseUrl WebDAV base URL, e.g. "http://127.0.0.1:5244/dav/189"
         * @param user WebDAV user (the AList admin account)
         * @param cipherRoot ciphertext directory inside [baseUrl], "" for the root
         * @param cacheDirPath directory holding the ciphertext block cache
         * @param tempDirPath directory for the buffers of pending writes
         * @param cacheLimitBytes upper bound of the cache, non-positive disables it
         */
        fun init(
            baseUrl: String,
            user: String,
            password: String,
            cipherRoot: String,
            volumePassword: ByteArray,
            logFilePath: String,
            cacheDirPath: String,
            tempDirPath: String,
            cacheLimitBytes: Long,
        ): InitResult {
            nativeSetLogFile(logFilePath)
            val session = nativeInit(
                baseUrl,
                user,
                password,
                cipherRoot,
                volumePassword,
                cacheDirPath,
                tempDirPath,
                cacheLimitBytes,
            )
            val result = InitResult.Builder()
            if (session < 0) {
                result.errorCode = session
                result.errorStringId = when (session) {
                    ERROR_INVALID_CONFIG -> R.string.config_load_error
                    ERROR_WRONG_PASSWORD -> {
                        result.worthRetry = true
                        R.string.wrong_password
                    }
                    else -> 0
                }
            } else {
                result.volume = RemoteGocryptfsVolume(session)
            }
            return result.build()
        }
    }

    private external fun native_close(sessionID: Int)
    private external fun native_is_closed(sessionID: Int): Boolean
    private external fun native_list(sessionID: Int, path: String, dst: ByteArray): Int
    private external fun native_stat(sessionID: Int, path: String, dst: ByteArray): Int
    private external fun native_open(sessionID: Int, path: String, flags: Int): Int
    private external fun native_create(sessionID: Int, path: String, flags: Int, mode: Int): Int
    private external fun native_read_file(
        sessionID: Int,
        handleID: Int,
        fileOffset: Long,
        buff: ByteArray,
        dstOffset: Long,
        length: Int,
    ): Int
    private external fun native_write_file(
        sessionID: Int,
        handleID: Int,
        fileOffset: Long,
        buff: ByteArray,
        srcOffset: Long,
        length: Int,
    ): Int
    private external fun native_truncate(sessionID: Int, handleID: Int, offset: Long): Boolean
    private external fun native_close_file(sessionID: Int, handleID: Int): Boolean
    private external fun native_remove_file(sessionID: Int, path: String): Boolean
    private external fun native_mkdir(sessionID: Int, path: String, mode: Int): Boolean
    private external fun native_rmdir(sessionID: Int, path: String): Boolean
    private external fun native_rename(sessionID: Int, oldPath: String, newPath: String): Boolean

    /**
     * Helper for the two-pass JSON API: first ask for the required buffer size,
     * then fetch the payload. Returns null on failure.
     */
    private fun fetchJson(call: (ByteArray) -> Int, path: String): String? {
        val required = call(ByteArray(0))
        if (required == JSON_ERROR) {
            Log.e(TAG, "native call failed for $path")
            return null
        }
        if (required == 0) {
            return EMPTY_JSON
        }
        val buffer = ByteArray(required)
        val written = call(buffer)
        if (written < 0) {
            Log.e(TAG, "native call failed for $path (code $written)")
            return null
        }
        return String(buffer, 0, written, StandardCharsets.UTF_8)
    }

    override fun open(path: String, flags: Int): Long {
        val handle = native_open(sessionID, path, flags)
        if (handle < 0) {
            Log.e(TAG, "open($path, $flags) failed")
        }
        return handle.toLong()
    }

    override fun create(path: String, flags: Int, mode: Int): Long {
        val handle = native_create(sessionID, path, flags, mode)
        if (handle < 0) {
            Log.e(TAG, "create($path, $flags) failed")
        }
        return handle.toLong()
    }

    override fun read(fileHandle: Long, fileOffset: Long, buffer: ByteArray, dstOffset: Long, length: Long): Int {
        return native_read_file(
            sessionID,
            fileHandle.toInt(),
            fileOffset,
            buffer,
            dstOffset,
            min(length.toInt(), MAX_KERNEL_WRITE)
        )
    }

    override fun write(fileHandle: Long, fileOffset: Long, buffer: ByteArray, srcOffset: Long, length: Long): Int {
        return native_write_file(
            sessionID,
            fileHandle.toInt(),
            fileOffset,
            buffer,
            srcOffset,
            min(length.toInt(), MAX_KERNEL_WRITE)
        )
    }

    override fun readDir(path: String): MutableList<ExplorerElement>? {
        val json = fetchJson({ buffer -> native_list(sessionID, path, buffer) }, path) ?: return null
        if (json.isEmpty()) {
            Log.e(TAG, "readDir($path) returned no data")
            return null
        }
        val array = JSONArray(json)
        val elements = ArrayList<ExplorerElement>(array.length())
        for (index in 0 until array.length()) {
            val item = array.getJSONObject(index)
            elements.add(ExplorerElement(item.getString("name"), item.toStat(), path))
        }
        return elements
    }

    override fun getAttr(path: String): Stat? {
        val json = fetchJson({ buffer -> native_stat(sessionID, path, buffer) }, path) ?: return null
        if (json.isEmpty()) {
            return null
        }
        return JSONObject(json).toStat()
    }

    private fun JSONObject.toStat(): Stat {
        return Stat(
            getInt("type"),
            getLong("size"),
            getLong("mtime") * MILLIS_PER_SECOND,
        )
    }

    override fun close() {
        native_close(sessionID)
    }

    override fun isClosed(): Boolean {
        return native_is_closed(sessionID)
    }

    override fun mkdir(path: String): Boolean {
        return native_mkdir(sessionID, path, DEFAULT_DIR_MODE)
    }

    override fun rmdir(path: String): Boolean {
        return native_rmdir(sessionID, path)
    }

    override fun closeFile(fileHandle: Long): Boolean {
        return native_close_file(sessionID, fileHandle.toInt())
    }

    override fun truncate(fileHandle: Long, size: Long): Boolean {
        return native_truncate(sessionID, fileHandle.toInt(), size)
    }

    override fun deleteFile(path: String): Boolean {
        return native_remove_file(sessionID, path)
    }

    override fun rename(srcPath: String, dstPath: String): Boolean {
        return native_rename(sessionID, srcPath, dstPath)
    }
}
