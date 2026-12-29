package sushi.hardcore.droidfs.tools.cloud189

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URISyntaxException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lifecycle of the embedded AList (OpenList) server.
 *
 * The server listens on the loopback interface only and exposes the configured
 * 189 storage through WebDAV ([DAV_PATH]). [ensureStarted] is idempotent so call
 * sites can simply ask for an endpoint each time they need one.
 */
object AlistServer {
    private const val TAG = "AlistServer"
    private const val TAG_ALIST = "AList"

    private const val PREFS_NAME = "alist_server"
    private const val KEY_ADMIN_PASSWORD = "admin_password"

    private const val DATA_DIR_NAME = "alist"
    private const val LOOPBACK = "127.0.0.1"
    private const val DAV_PATH = "/dav"
    private const val OK = 0

    private const val READINESS_TIMEOUT_MS = 15_000L
    private const val READINESS_RETRY_DELAY_MS = 120L
    private const val CONNECTION_TIMEOUT_MS = 400
    private const val ADMIN_PASSWORD_ENTROPY_BYTES = 18

    data class Endpoint(val davBaseUrl: String, val user: String, val password: String)

    private const val LOCALHOST_HOST = "localhost"
    private const val IPV6_LOOPBACK_HOST = "[::1]"

    /**
     * Normalizes a user supplied external AList origin into its WebDAV base URL.
     *
     * OpenList/AList serves WebDAV under `/dav` even when the web UI is at the
     * host root or a reverse-proxy sub-path, so `https://host` and
     * `https://host/alist` both get `/dav` appended while an explicit `/dav`
     * suffix is preserved. Returns null for malformed or non-loopback plaintext
     * URLs (the network security config blocks cleartext there anyway).
     */
    fun normalizeExternalDavUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) {
            return null
        }
        val uri = try {
            URI(trimmed)
        } catch (e: URISyntaxException) {
            Log.w(TAG, "invalid external AList URL: ${e.message}")
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "https" && scheme != "http") {
            return null
        }
        val host = uri.host?.lowercase() ?: return null
        if (scheme == "http" && host != LOOPBACK && host != LOCALHOST_HOST && host != IPV6_LOOPBACK_HOST) {
            Log.w(TAG, "cleartext external AList host is not loopback: $host")
            return null
        }
        val rawPath = uri.rawPath.orEmpty().trimEnd('/')
        val davPath = if (rawPath == DAV_PATH || rawPath.endsWith(DAV_PATH)) {
            rawPath
        } else {
            "$rawPath$DAV_PATH"
        }
        val portPart = if (uri.port >= 0) ":${uri.port}" else ""
        return "$scheme://$host$portPart$davPath"
    }

    private const val SERVICE_CONNECT_TIMEOUT_MS = 15_000L

    private var initialized = false
    private var serverStarted = false
    private var port = 0
    private var endpoint: Endpoint? = null
    private var configuredAccount: String? = null
    private var configuredPassword: String? = null

    // These fields are also touched from the main-thread service callbacks,
    // which must never take the monitor: ensureStarted() holds it while
    // awaiting the connection latch, so locking in onServiceConnected would
    // deadlock. Volatile gives the callback writes cross-thread visibility.
    @Volatile
    private var service: IAlistService? = null
    @Volatile
    private var serviceConnection: ServiceConnection? = null
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var engineStateDirty = false

    /**
     * Starts the embedded server (once) and makes sure the 189 storage matches
     * [account]/[password]. Returns null when the server could not be reached;
     * the reason is written to the log.
     *
     * The storage is created *after* the server started: AList only loads the
     * existing storages (and instantiates their drivers) while starting, so
     * adding or updating one afterwards is the only reliable order.
     */
    @Synchronized
    fun ensureStarted(context: Context, account: String, password: String): Endpoint? {
        if (engineStateDirty) {
            // The :alist process died since the last call; its Go runtime and
            // every cached port/storage flag are gone.
            resetEngineStateLocked()
            engineStateDirty = false
        }
        val alist = connectService(context.applicationContext) ?: return null
        if (!initialized) {
            val dataDir = File(context.filesDir, DATA_DIR_NAME)
            if (!dataDir.isDirectory && !dataDir.mkdirs()) {
                Log.e(TAG, "cannot create data directory ${dataDir.absolutePath}")
                return null
            }
            alist.setConfigData(dataDir.absolutePath)
            if (alist.initEngine() != OK) {
                Log.e(TAG, "AList initialisation failed")
                drainLogs(alist)
                return null
            }
            initialized = true
            port = pickFreePort()
            if (alist.setHttpListen(LOOPBACK, port.toLong()) != OK) {
                Log.e(TAG, "cannot configure the AList listener")
                drainLogs(alist)
                return null
            }
            val adminPassword = adminPassword(context)
            if (alist.setAdminPassword(adminPassword) != OK) {
                Log.e(TAG, "cannot set the AList admin password")
                drainLogs(alist)
                return null
            }
            endpoint = Endpoint("http://$LOOPBACK:$port$DAV_PATH", alist.adminUser(), adminPassword)
        }
        if (!serverStarted) {
            alist.startEngine()
            if (!waitUntilListening(port)) {
                Log.e(TAG, "AList did not start listening on port $port")
                drainLogs(alist)
                return null
            }
            serverStarted = true
            configuredAccount = null
            configuredPassword = null
        }
        if (account != configuredAccount || password != configuredPassword) {
            val storageJson = AlistStorage.buildCloud189Config(account, password)
            if (alist.addStorage(storageJson) != OK) {
                Log.e(TAG, "failed to configure the 189 storage")
                drainLogs(alist)
                return null
            }
            configuredAccount = account
            configuredPassword = password
        }
        drainLogs(alist)
        return endpoint
    }

    /** True once the embedded server has been started successfully. */
    fun isStarted(): Boolean = synchronized(this) { serverStarted }

    @Synchronized
    private fun connectService(context: Context): IAlistService? {
        service?.let { return it }
        appContext = context.applicationContext
        val connected = CountDownLatch(1)
        var remote: IAlistService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                service = IAlistService.Stub.asInterface(binder)
                engineStateDirty = false
                remote = service
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // Lock-free on purpose (see the volatile fields above): this
                // runs on the main thread while ensureStarted() may hold the
                // monitor and wait for a latch.
                service = null
                engineStateDirty = true
                val staleConnection = serviceConnection
                serviceConnection = null
                val app = appContext
                if (app != null && staleConnection != null) {
                    try {
                        app.unbindService(staleConnection)
                    } catch (e: IllegalArgumentException) {
                        Log.w(TAG, "AlistService binding already unregistered", e)
                    }
                }
            }
        }
        val intent = Intent(context, AlistService::class.java)
        val bound = try {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            Log.e(TAG, "cannot bind AlistService", e)
            false
        }
        if (!bound) {
            Log.e(TAG, "bindService returned false for AlistService")
            return null
        }
        serviceConnection = connection
        if (!connected.await(SERVICE_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            Log.e(TAG, "timed out waiting for AlistService")
            try {
                context.unbindService(connection)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "AlistService binding already unregistered", e)
            }
            serviceConnection = null
            return null
        }
        return service
    }

    /** Clears cached native-engine state after the :alist process dies. */
    @Synchronized
    private fun resetEngineStateLocked() {
        initialized = false
        serverStarted = false
        port = 0
        endpoint = null
        configuredAccount = null
        configuredPassword = null
    }

    private fun pickFreePort(): Int {
        ServerSocket(0).use { socket ->
            return socket.localPort
        }
    }

    private fun waitUntilListening(port: Int): Boolean {
        if (port == 0) {
            Log.e(TAG, "cannot determine the AList port")
            return false
        }
        val deadline = System.currentTimeMillis() + READINESS_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(LOOPBACK, port), CONNECTION_TIMEOUT_MS)
                    return true
                }
            } catch (e: Exception) {
                Log.d(TAG, "AList not ready yet on port $port: ${e.message}")
                Thread.sleep(READINESS_RETRY_DELAY_MS)
            }
        }
        return false
    }

    private fun adminPassword(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_ADMIN_PASSWORD, null)
        if (!saved.isNullOrEmpty()) {
            return saved
        }
        val random = ByteArray(ADMIN_PASSWORD_ENTROPY_BYTES)
        SecureRandom().nextBytes(random)
        val generated = Base64.getUrlEncoder().withoutPadding().encodeToString(random)
        prefs.edit().putString(KEY_ADMIN_PASSWORD, generated).apply()
        return generated
    }

    /** Forwards buffered AList logs to logcat so failures are diagnosable. */
    private fun drainLogs(alist: IAlistService) {
        val logs = try {
            alist.logs()
        } catch (e: Exception) {
            Log.w(TAG, "cannot fetch AList logs", e)
            return
        }
        logs.lineSequence()
            .filter { it.isNotBlank() }
            .forEach { Log.i(TAG_ALIST, it) }
    }
}
