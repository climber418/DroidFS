package sushi.hardcore.droidfs.tools

import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.addCallback
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.Tool
import sushi.hardcore.droidfs.databinding.ActivityCloudDriveBinding
import sushi.hardcore.droidfs.tools.cloud189.Cloud189Adapter
import sushi.hardcore.droidfs.tools.cloud189.Cloud189Client
import sushi.hardcore.droidfs.tools.cloud189.Cloud189Exception
import sushi.hardcore.droidfs.tools.cloud189.Cloud189Item
import sushi.hardcore.droidfs.tools.cloud189.Cloud189SessionExpiredException
import sushi.hardcore.droidfs.tools.cloud189.Cloud189Client.LoginAttempt
import java.io.File

/**
 * Browses a China Telecom 189 cloud drive folder and caches selected files under
 * the app private directory "189".
 */
class CloudDriveActivity : DrawerHostActivity() {
    companion object {
        private const val TAG = "CloudDriveActivity"

        private const val PREFS_NAME = "cloud_drive"
        private const val KEY_FOLDER = "folder"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD = "password"

        private const val DEFAULT_FOLDER =
            "https://cloud.189.cn/web/main/file/folder/223291290718099021"
        private const val DEFAULT_USERNAME = "18923885226"
        private const val DEFAULT_PASSWORD = "Zds185452.1"

        private const val CACHE_DIR = "189"
        private const val ROOT_FOLDER_ID = "-11"
        private const val DEFAULT_FILE_NAME = "file"
        private const val PERCENT_MAX = 100
        private const val CAPTCHA_DIALOG_PADDING_DP = 16
        private const val PARENT_ITEM_ID = ""

        private val FOLDER_ID_REGEX = Regex("(?:/folder/|folderId=)(\\d+)")
        private val DIGITS_REGEX = Regex("-?\\d+")
        private val ILLEGAL_NAME_CHARS = Regex("[\\\\/:*?\"<>|]")
    }

    override val tool = Tool.CLOUD_DRIVE

    private lateinit var binding: ActivityCloudDriveBinding
    private lateinit var adapter: Cloud189Adapter
    private val client = Cloud189Client()
    private val folderStack = mutableListOf<FolderNode>()
    private var rootFolderId = ROOT_FOLDER_ID
    private var currentFolderId = ROOT_FOLDER_ID
    private var pendingAttempt: LoginAttempt? = null
    private var pendingFolderId: String? = null
    private var pendingResetStack = false
    private var busy = false

    private data class FolderNode(val id: String, val name: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCloudDriveBinding.inflate(layoutInflater, contentContainer, true)
        adapter = Cloud189Adapter { onItemClick(it) }
        binding.listFiles.layoutManager = LinearLayoutManager(this)
        binding.listFiles.adapter = adapter
        loadSavedSettings()
        binding.buttonSave.setOnClickListener { startLoad(resetStack = true) }
        binding.buttonRefresh.setOnClickListener { startLoad(resetStack = false) }
        onBackPressedDispatcher.addCallback(this) {
            if (!busy && folderStack.isNotEmpty()) {
                navigateUp()
            } else if (folderStack.isEmpty()) {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        }
        if (binding.editUsername.text?.isNotEmpty() == true &&
            binding.editPassword.text?.isNotEmpty() == true
        ) {
            startLoad(resetStack = true)
        }
    }

    private fun loadSavedSettings() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        binding.editFolder.setText(prefs.getString(KEY_FOLDER, DEFAULT_FOLDER))
        binding.editUsername.setText(prefs.getString(KEY_USERNAME, DEFAULT_USERNAME))
        binding.editPassword.setText(prefs.getString(KEY_PASSWORD, DEFAULT_PASSWORD))
    }

    private fun saveSettings(folder: String, username: String, password: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(KEY_FOLDER, folder)
            .putString(KEY_USERNAME, username)
            .putString(KEY_PASSWORD, password)
            .apply()
    }

    private fun startLoad(resetStack: Boolean) {
        val folderInput = binding.editFolder.text?.toString()?.trim().orEmpty()
        val username = binding.editUsername.text?.toString()?.trim().orEmpty()
        val password = binding.editPassword.text?.toString().orEmpty()
        if (folderInput.isEmpty() || username.isEmpty() || password.isEmpty()) {
            setStatus(R.string.cloud_drive_sign_in_required)
            return
        }
        val configuredFolderId = parseFolderId(folderInput)
        if (configuredFolderId == null) {
            setStatus(R.string.cloud_drive_invalid_folder)
            return
        }
        saveSettings(folderInput, username, password)
        setBusy(true, indeterminate = true)
        setStatus(R.string.cloud_drive_signing_in)
        lifecycleScope.launch {
            try {
                val attempt = withContext(Dispatchers.IO) { client.beginLogin(username, password) }
                if (attempt.captchaImage != null) {
                    pendingAttempt = attempt
                    pendingFolderId = configuredFolderId
                    pendingResetStack = resetStack
                    setBusy(false, indeterminate = true)
                    showCaptchaDialog(attempt.captchaImage)
                    return@launch
                }
                withContext(Dispatchers.IO) { client.finishLogin(attempt, "") }
                enterFolder(configuredFolderId, resetStack)
                loadCurrentFolder()
            } catch (e: Exception) {
                handleFailure(e)
            }
        }
    }

    private fun showCaptchaDialog(captchaImage: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(captchaImage, 0, captchaImage.size)
        if (bitmap == null) {
            handleFailure(Cloud189Exception("invalid captcha image"))
            return
        }
        val padding = (CAPTCHA_DIALOG_PADDING_DP * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        val imageView = ImageView(this).apply {
            setImageBitmap(bitmap)
            contentDescription = getString(R.string.cloud_drive_captcha_title)
        }
        val input = EditText(this).apply {
            hint = getString(R.string.cloud_drive_captcha_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            maxLines = 1
        }
        container.addView(imageView)
        container.addView(input)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cloud_drive_captcha_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                finishCaptchaLogin(input.text?.toString()?.trim().orEmpty())
            }
            .setNegativeButton(R.string.cancel) { _, _ ->
                pendingAttempt = null
                pendingFolderId = null
                setStatus(R.string.cloud_drive_captcha_cancelled)
            }
            .setOnCancelListener {
                pendingAttempt = null
                pendingFolderId = null
                setStatus(R.string.cloud_drive_captcha_cancelled)
            }
            .show()
    }

    private fun finishCaptchaLogin(captchaCode: String) {
        val attempt = pendingAttempt
        val folderId = pendingFolderId
        pendingAttempt = null
        pendingFolderId = null
        if (attempt == null || folderId == null || captchaCode.isEmpty()) {
            setStatus(R.string.cloud_drive_captcha_cancelled)
            return
        }
        setBusy(true, indeterminate = true)
        setStatus(R.string.cloud_drive_signing_in)
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { client.finishLogin(attempt, captchaCode) }
                enterFolder(folderId, pendingResetStack)
                loadCurrentFolder()
            } catch (e: Exception) {
                handleFailure(e)
            }
        }
    }

    private fun enterFolder(folderId: String, resetStack: Boolean) {
        if (resetStack) {
            rootFolderId = folderId
            currentFolderId = folderId
            folderStack.clear()
        }
    }

    private suspend fun loadCurrentFolder() {
        setBusy(true, indeterminate = true)
        setStatus(R.string.cloud_drive_loading)
        try {
            val items = withContext(Dispatchers.IO) { client.listFolder(currentFolderId) }
            val rows = mutableListOf<Cloud189Item>()
            if (folderStack.isNotEmpty()) {
                rows.add(
                    Cloud189Item(
                        id = PARENT_ITEM_ID,
                        name = getString(R.string.cloud_drive_parent),
                        isFolder = true,
                        size = 0L,
                        modified = "",
                        isParent = true,
                    )
                )
            }
            rows.addAll(items)
            adapter.submit(rows)
            binding.textLocation.text = "/" + relativePath()
            if (items.isEmpty()) {
                setStatus(R.string.cloud_drive_empty)
            } else {
                setStatus(getString(R.string.cloud_drive_item_count, items.size))
            }
        } finally {
            setBusy(false, indeterminate = true)
        }
    }

    private fun onItemClick(item: Cloud189Item) {
        if (busy) {
            return
        }
        when {
            item.isParent -> navigateUp()
            item.isFolder -> navigateInto(item)
            else -> download(item)
        }
    }

    private fun navigateUp() {
        if (busy || folderStack.isEmpty()) {
            return
        }
        folderStack.removeAt(folderStack.lastIndex)
        currentFolderId = folderStack.lastOrNull()?.id ?: rootFolderId
        lifecycleScope.launch {
            try {
                loadCurrentFolder()
            } catch (e: Exception) {
                handleFailure(e)
            }
        }
    }

    private fun navigateInto(folder: Cloud189Item) {
        folderStack.add(FolderNode(folder.id, folder.name))
        currentFolderId = folder.id
        lifecycleScope.launch {
            try {
                loadCurrentFolder()
            } catch (e: Exception) {
                handleFailure(e)
            }
        }
    }

    private fun download(item: Cloud189Item) {
        val target = File(cacheDirectory(), sanitize(item.name))
        if (target.isFile && target.length() == item.size) {
            setStatus(getString(R.string.cloud_drive_already_cached, target.absolutePath))
            return
        }
        setBusy(true, indeterminate = false)
        setStatus(getString(R.string.cloud_drive_downloading, item.name))
        lifecycleScope.launch {
            try {
                val url = withContext(Dispatchers.IO) { client.getDownloadUrl(item.id) }
                withContext(Dispatchers.IO) {
                    client.download(url, target) { read, total ->
                        runOnUiThread { showDownloadProgress(item.name, read, total) }
                    }
                }
                setStatus(getString(R.string.cloud_drive_cached, target.absolutePath))
            } catch (e: Exception) {
                handleFailure(e)
            } finally {
                setBusy(false, indeterminate = true)
            }
        }
    }

    private fun showDownloadProgress(name: String, read: Long, total: Long) {
        val percent = if (total > 0) (read * PERCENT_MAX / total).toInt() else 0
        binding.progress.progress = percent
        binding.textStatus.text = getString(R.string.cloud_drive_download_progress, name, percent)
    }

    private fun handleFailure(e: Exception) {
        Log.e(TAG, "cloud drive operation failed", e)
        if (e is Cloud189SessionExpiredException) {
            setStatus(R.string.cloud_drive_session_expired)
        } else {
            setStatus(getString(R.string.cloud_drive_failed, e.message ?: e.javaClass.simpleName))
        }
        setBusy(false, indeterminate = true)
    }

    private fun setBusy(value: Boolean, indeterminate: Boolean) {
        busy = value
        binding.buttonSave.isEnabled = !value
        binding.buttonRefresh.isEnabled = !value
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

    private fun cacheDirectory(): File {
        var directory = File(filesDir, CACHE_DIR)
        for (node in folderStack) {
            directory = File(directory, sanitize(node.name))
        }
        return directory
    }

    private fun relativePath(): String =
        folderStack.joinToString("/") { sanitize(it.name) }

    private fun parseFolderId(value: String): String? {
        val trimmed = value.trim()
        FOLDER_ID_REGEX.find(trimmed)?.let { return it.groupValues[1] }
        return if (DIGITS_REGEX.matches(trimmed)) trimmed else null
    }

    private fun sanitize(name: String): String {
        val cleaned = name.replace(ILLEGAL_NAME_CHARS, "_").trim()
        return cleaned.ifEmpty { DEFAULT_FILE_NAME }
    }
}
