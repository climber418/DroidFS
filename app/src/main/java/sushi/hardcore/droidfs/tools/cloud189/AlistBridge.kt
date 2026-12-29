package sushi.hardcore.droidfs.tools.cloud189

/**
 * JNI bridge to the embedded AList (OpenList) server built by x-build-alist.
 * See app/src/main/native/alistlib_jni.c.
 */
object AlistBridge {
    init {
        System.loadLibrary("alistlib_jni")
    }

    external fun nativeSetConfigData(dataDir: String)
    external fun nativeInit(): Int
    external fun nativeSetHttpListen(address: String, port: Long): Int
    external fun nativeSetAdminPassword(password: String): Int
    external fun nativeAdminUser(dst: ByteArray): Int
    external fun nativeAddStorage(storageJson: String): Int
    external fun nativeStart()
    external fun nativeIsRunning(): Boolean
    external fun nativeShutdown(timeoutMs: Long): Int
    external fun nativeLogs(dst: ByteArray): Int
}
