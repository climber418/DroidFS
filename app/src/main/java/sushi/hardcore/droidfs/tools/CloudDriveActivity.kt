package sushi.hardcore.droidfs.tools

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.addCallback
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.Tool
import sushi.hardcore.droidfs.VolumeData
import sushi.hardcore.droidfs.VolumeManagerApp
import sushi.hardcore.droidfs.databinding.ActivityCloudDriveBinding
import sushi.hardcore.droidfs.explorers.ExplorerActivity
import sushi.hardcore.droidfs.filesystems.EncryptedVolume
import sushi.hardcore.droidfs.filesystems.RemoteGocryptfsVolume
import sushi.hardcore.droidfs.tools.cloud189.AlistServer
import sushi.hardcore.droidfs.tools.cloud189.CacheStorage
import sushi.hardcore.droidfs.tools.cloud189.CloudDriveEntry
import sushi.hardcore.droidfs.tools.cloud189.CloudDriveEntryAdapter
import sushi.hardcore.droidfs.tools.cloud189.WebDavBrowser
import java.util.Arrays

/**
 * Opens a gocryptfs volume stored on the 189 cloud drive.
 *
 * The 189 drive is served by the embedded AList engine (or by an external AList
 * server); the encrypted folder picked here is opened as a remote gocryptfs
 * volume, so the existing explorer and video player can browse and stream it.
 */
class CloudDriveActivity : DrawerHostActivity() {
    companion object {
        private const val TAG = "CloudDriveActivity"

        private const val PREFS_NAME = "cloud_drive"
        private const val KEY_SERVER = "server"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD = "password"

        private const val ROOT_PATH = ""
        private const val PATH_SEPARATOR = "/"
        private const val ROOT_LABEL = "/"
        private const val REMOTE_VOLUME_PREFIX = "remote:"
        private const val VOLUME_NAME_PREFIX = "189:"

        // A freshly created AList storage signs in to 189 in the background, so
        // the first directory listing may race with the driver initialisation.
        private const val LIST_RETRY_ATTEMPTS = 4
        private const val LIST_RETRY_DELAY_MS = 700L
    }

    override val tool = Tool.CLOUD_DRIVE

    private lateinit var binding: ActivityCloudDriveBinding
    private lateinit var adapter: CloudDriveEntryAdapter
    private val directoryStack = mutableListOf<String>()
    private var browser: WebDavBrowser? = null
    private var endpoint: AlistServer.Endpoint? = null
    private var busy = false
    private var cachePermissionRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCloudDriveBinding.inflate(layoutInflater, contentContainer, true)
        adapter = CloudDriveEntryAdapter { onItemClick(it) }
        binding.listFiles.layoutManager = LinearLayoutManager(this)
        binding.listFiles.adapter = adapter
        loadSavedSettings()
        binding.buttonConnect.setOnClickListener { connect() }
        binding.buttonOpen.setOnClickListener { openVolume() }
        onBackPressedDispatcher.addCallback(this) {
            if (!busy && directoryStack.isNotEmpty()) {
                navigateUp()
            } else if (directoryStack.isEmpty()) {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        }
        setStatus(R.string.cloud_drive_select_hint)
        updateLocation()
    }

    private fun loadSavedSettings() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        binding.editServer.setText(prefs.getString(KEY_SERVER, ""))
        binding.editUsername.setText(prefs.getString(KEY_USERNAME, ""))
        binding.editPassword.setText(prefs.getString(KEY_PASSWORD, ""))
    }

    private fun saveSettings(server: String, username: String, password: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(KEY_SERVER, server)
            .putString(KEY_USERNAME, username)
            .putString(KEY_PASSWORD, password)
            .apply()
    }

    private fun connect() {
        if (busy) {
            return
        }
        val serverInput = binding.editServer.text?.toString()?.trim().orEmpty()
        val username = binding.editUsername.text?.toString()?.trim().orEmpty()
        val password = binding.editPassword.text?.toString().orEmpty()
        if (username.isEmpty() || password.isEmpty()) {
            setStatus(R.string.cloud_drive_sign_in_required)
            return
        }
        val externalEndpoint = if (serverInput.isNotEmpty()) {
            val normalized = AlistServer.normalizeExternalDavUrl(serverInput)
            if (normalized == null) {
                setStatus(R.string.cloud_drive_server_url_invalid)
                return
            }
            AlistServer.Endpoint(normalized, username, password)
        } else {
            null
        }
        saveSettings(serverInput, username, password)
        setBusy(true, indeterminate = true)
        setStatus(R.string.cloud_drive_connecting)
        lifecycleScope.launch {
            try {
                val resolved = withContext(Dispatchers.IO) {
                    externalEndpoint
                        ?: AlistServer.ensureStarted(this@CloudDriveActivity, username, password)
                }
                if (resolved == null) {
                    Log.e(TAG, "cannot start or reach the AList server")
                    setStatus(getString(R.string.cloud_drive_failed, getString(R.string.cloud_drive_connecting)))
                    return@launch
                }
                endpoint = resolved
                browser = WebDavBrowser(resolved)
                directoryStack.clear()
                loadCurrentDirectory()
            } catch (e: Exception) {
                handleFailure(e)
            } finally {
                setBusy(false, indeterminate = true)
            }
        }
    }

    private suspend fun loadCurrentDirectory() {
        val currentBrowser = browser
        if (currentBrowser == null) {
            Log.e(TAG, "loadCurrentDirectory called without a browser")
            setStatus(R.string.cloud_drive_not_connected)
            return
        }
        setStatus(R.string.cloud_drive_loading)
        val path = currentPath()
        val directories = fetchDirectories(currentBrowser, path)
        val rows = mutableListOf<CloudDriveEntry>()
        if (directoryStack.isNotEmpty()) {
            rows.add(CloudDriveEntry(getString(R.string.cloud_drive_parent), ROOT_PATH, isFolder = true, isParent = true))
        }
        for (directory in directories) {
            rows.add(CloudDriveEntry(directory.name, directory.relativePath, isFolder = true))
        }
        adapter.submit(rows)
        updateLocation()
        if (directories.isEmpty()) {
            setStatus(R.string.cloud_drive_empty)
        } else {
            setStatus(getString(R.string.cloud_drive_item_count, directories.size))
        }
    }

    private suspend fun fetchDirectories(
        currentBrowser: WebDavBrowser,
        path: String,
    ): List<WebDavBrowser.RemoteDirectory> {
        var lastError: Exception? = null
        for (attempt in 1..LIST_RETRY_ATTEMPTS) {
            try {
                return withContext(Dispatchers.IO) { currentBrowser.listDirectories(path) }
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "listing $path failed (attempt $attempt/$LIST_RETRY_ATTEMPTS)", e)
                delay(LIST_RETRY_DELAY_MS)
            }
        }
        throw lastError ?: IllegalStateException("listing $path failed")
    }

    private fun onItemClick(entry: CloudDriveEntry) {
        if (busy) {
            return
        }
        if (entry.isParent) {
            navigateUp()
        } else if (entry.isFolder) {
            directoryStack.add(entry.relativePath)
            lifecycleScope.launch {
                try {
                    loadCurrentDirectory()
                } catch (e: Exception) {
                    handleFailure(e)
                }
            }
        }
    }

    private fun navigateUp() {
        if (busy || directoryStack.isEmpty()) {
            return
        }
        directoryStack.removeAt(directoryStack.lastIndex)
        lifecycleScope.launch {
            try {
                loadCurrentDirectory()
            } catch (e: Exception) {
                handleFailure(e)
            }
        }
    }

    private fun openVolume() {
        if (busy) {
            return
        }
        val currentEndpoint = endpoint
        if (currentEndpoint == null) {
            setStatus(R.string.cloud_drive_not_connected)
            return
        }
        val currentBrowser = browser
        if (currentBrowser == null) {
            Log.e(TAG, "openVolume called without a browser")
            setStatus(R.string.cloud_drive_not_connected)
            return
        }
        val volumePassword = binding.editVolumePassword.text?.toString().orEmpty()
        if (volumePassword.isEmpty()) {
            setStatus(R.string.cloud_drive_volume_password_required)
            return
        }
        val cipherRoot = currentBrowser.cipherRootOf(currentPath())
        val volumeName = VOLUME_NAME_PREFIX + currentPath().ifEmpty { ROOT_LABEL }
        setBusy(true, indeterminate = true)
        setStatus(R.string.cloud_drive_loading)
        val engineLogPath = RemoteGocryptfsVolume.prepareLogFile(this)
        lifecycleScope.launch {
            val passwordBytes = volumePassword.toByteArray(Charsets.UTF_8)
            try {
                val cache = withContext(Dispatchers.IO) { CacheStorage.resolve(this@CloudDriveActivity) }
                if (!cache.external) {
                    requestAllFilesAccessOnce()
                    Toast.makeText(this@CloudDriveActivity, R.string.cloud_drive_cache_fallback, Toast.LENGTH_LONG).show()
                }
                val initResult = withContext(Dispatchers.IO) {
                    RemoteGocryptfsVolume.init(
                        currentEndpoint.davBaseUrl,
                        currentEndpoint.user,
                        currentEndpoint.password,
                        cipherRoot,
                        passwordBytes,
                        engineLogPath,
                        cache.dir.absolutePath,
                        cacheDir.absolutePath,
                        cache.limitBytes,
                    )
                }
                val volume = initResult.volume
                if (volume == null) {
                    Log.e(TAG, "volume init failed with code ${initResult.errorCode}")
                    val statusText = if (initResult.errorStringId != 0) {
                        getString(initResult.errorStringId)
                    } else {
                        getString(R.string.cloud_drive_open_failed, initResult.errorCode)
                    }
                    setStatus(statusText)
                    return@launch
                }
                val app = application as VolumeManagerApp
                val volumeData = VolumeData(
                    uuid = REMOTE_VOLUME_PREFIX + cipherRoot,
                    name = volumeName,
                    isHidden = true,
                    type = EncryptedVolume.GOCRYPTFS_VOLUME_TYPE,
                    isRemote = true,
                )
                val volumeId = app.volumeManager.insert(volume, volumeData)
                startActivity(
                    Intent(this@CloudDriveActivity, ExplorerActivity::class.java)
                        .putExtra("volumeId", volumeId)
                        .putExtra("volumeName", volumeName)
                )
                setStatus(R.string.cloud_drive_select_hint)
            } catch (e: Exception) {
                handleFailure(e)
            } finally {
                Arrays.fill(passwordBytes, 0)
                setBusy(false, indeterminate = true)
            }
        }
    }

    private fun currentPath(): String = directoryStack.joinToString(PATH_SEPARATOR)

    /**
     * The 20 GiB cache lives on shared storage, which needs the "all files
     * access" permission on Android 11 and newer. Ask for it once per screen;
     * until it is granted the engine uses the app-private cache directory.
     */
    private fun requestAllFilesAccessOnce() {
        if (cachePermissionRequested || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return
        }
        if (Environment.isExternalStorageManager()) {
            return
        }
        cachePermissionRequested = true
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName"),
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "cannot open the all files access settings", e)
        }
    }

    private fun updateLocation() {
        binding.textLocation.text = PATH_SEPARATOR + currentPath()
    }

    private fun handleFailure(e: Exception) {
        Log.e(TAG, "cloud drive operation failed", e)
        setStatus(getString(R.string.cloud_drive_failed, e.message ?: e.javaClass.simpleName))
        setBusy(false, indeterminate = true)
    }

    private fun setBusy(value: Boolean, indeterminate: Boolean) {
        busy = value
        binding.buttonConnect.isEnabled = !value
        binding.buttonOpen.isEnabled = !value
        binding.progress.visibility = if (value) View.VISIBLE else View.GONE
        binding.progress.isIndeterminate = indeterminate
        if (value) {
            binding.progress.progress = 0
        }
    }

    private fun setStatus(resId: Int) {
        binding.textStatus.setText(resId)
    }

    private fun setStatus(text: String) {
        binding.textStatus.text = text
    }
}
