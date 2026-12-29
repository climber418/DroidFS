package sushi.hardcore.droidfs.tools.cloud189

import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * Location of the ciphertext cache used by the remote gocryptfs engine.
 *
 * The cache keeps encrypted blocks only, so it can live on shared storage where
 * other apps can read it: without the volume master key it is useless. A 20 GiB
 * budget is used for both locations; when the external directory is not writable
 * (for example because the "all files access" permission was never granted) the
 * engine falls back to the app-private cache directory.
 */
data class CacheLocation(val dir: File, val limitBytes: Long, val external: Boolean)

object CacheStorage {
    private const val TAG = "CacheStorage"
    private const val EXTERNAL_DIR_NAME = "store189"
    private const val FALLBACK_DIR_NAME = "remotegocryptfs"
    private const val PROBE_FILE_NAME = ".probe"
    private const val BYTES_PER_GIB = 1024L * 1024L * 1024L
    private const val CACHE_LIMIT_GIB = 20L

    fun resolve(context: Context): CacheLocation {
        val limitBytes = CACHE_LIMIT_GIB * BYTES_PER_GIB
        val external = File(Environment.getExternalStorageDirectory(), EXTERNAL_DIR_NAME)
        if (ensureWritable(external)) {
            return CacheLocation(external, limitBytes, true)
        }
        Log.w(TAG, "cache directory ${external.absolutePath} is not writable, using the app cache")
        val fallback = File(context.cacheDir, FALLBACK_DIR_NAME)
        if (!ensureWritable(fallback)) {
            Log.e(TAG, "fallback cache directory ${fallback.absolutePath} is not writable either")
        }
        return CacheLocation(fallback, limitBytes, false)
    }

    private fun ensureWritable(dir: File): Boolean {
        if (!dir.isDirectory && !dir.mkdirs()) {
            return false
        }
        val probe = File(dir, PROBE_FILE_NAME)
        return try {
            probe.writeText("")
            if (!probe.delete()) {
                Log.w(TAG, "cannot remove the probe file ${probe.absolutePath}")
            }
            true
        } catch (e: IOException) {
            Log.w(TAG, "cannot write into ${dir.absolutePath}", e)
            false
        }
    }
}
