package sushi.hardcore.droidfs.tools.cloud189

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Hosts the embedded Go AList runtime in a dedicated `:alist` process.
 *
 * This isolation is required because a Go `-buildmode=c-shared` library owns
 * process-global runtime state (signals, threads and heap metadata). Loading
 * both libalistlib.so and libremotegocryptfs.so in the main process caused
 * non-deterministic heap corruption. The remote gocryptfs engine therefore
 * stays in the app process while AList runs here and is reached over loopback.
 */
class AlistService : Service() {
    companion object {
        private const val FALLBACK_ADMIN_USER = "admin"
    }

    private val binder = object : IAlistService.Stub() {
        override fun setConfigData(dataDir: String) {
            AlistBridge.nativeSetConfigData(dataDir)
        }

        override fun initEngine(): Int = AlistBridge.nativeInit()

        override fun setHttpListen(address: String, port: Long): Int =
            AlistBridge.nativeSetHttpListen(address, port)

        override fun setAdminPassword(password: String): Int =
            AlistBridge.nativeSetAdminPassword(password)

        override fun adminUser(): String {
            val required = AlistBridge.nativeAdminUser(ByteArray(0))
            if (required <= 0) {
                return FALLBACK_ADMIN_USER
            }
            val buffer = ByteArray(required)
            val written = AlistBridge.nativeAdminUser(buffer)
            if (written <= 0) {
                return FALLBACK_ADMIN_USER
            }
            return String(buffer, 0, written, Charsets.UTF_8)
        }

        override fun addStorage(storageJson: String): Int =
            AlistBridge.nativeAddStorage(storageJson)

        override fun startEngine() {
            AlistBridge.nativeStart()
        }

        override fun isRunning(): Boolean = AlistBridge.nativeIsRunning()

        override fun shutdownEngine(timeoutMs: Long): Int =
            AlistBridge.nativeShutdown(timeoutMs)

        override fun logs(): String {
            val required = AlistBridge.nativeLogs(ByteArray(0))
            if (required <= 0) {
                return ""
            }
            val buffer = ByteArray(required)
            val written = AlistBridge.nativeLogs(buffer)
            if (written <= 0) {
                return ""
            }
            return String(buffer, 0, written, Charsets.UTF_8)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder
}
