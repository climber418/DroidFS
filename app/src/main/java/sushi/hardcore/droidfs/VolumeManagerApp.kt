package sushi.hardcore.droidfs

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import sushi.hardcore.droidfs.content_providers.TemporaryFileProvider
import sushi.hardcore.droidfs.util.AndroidUtils
import java.io.File

class VolumeManagerApp : Application(), DefaultLifecycleObserver {
    companion object {
        const val ACTION_CLOSE_ALL_VOLUMES = "close_all"
        private const val ALIST_PROCESS_SUFFIX = ":alist"
    }

    private val closingServiceIntent by lazy {
        Intent(this, ClosingService::class.java)
    }
    private val keepAliveServiceStartIntent by lazy {
        Intent(this, KeepAliveService::class.java).apply {
            action = KeepAliveService.ACTION_START
        }.putExtra(
            "notification", KeepAliveService.NotificationDetails(
                "KeepAlive",
                getString(R.string.keep_alive_notification_title),
                getString(R.string.keep_alive_notification_text),
                KeepAliveService.NotificationDetails.NotificationAction(
                    R.drawable.icon_lock,
                    getString(R.string.close_all),
                    ACTION_CLOSE_ALL_VOLUMES,
                )
            )
        )
    }
    private val usfBackgroundDelegate = AndroidUtils.LiveBooleanPreference("usf_background", false) { _ ->
        updateServicesStates()
    }
    private val usfBackground by usfBackgroundDelegate
    private val usfKeepOpenDelegate = AndroidUtils.LiveBooleanPreference("usf_keep_open", false) { _ ->
        updateServicesStates()
    }
    private val usfKeepOpen by usfKeepOpenDelegate
    private val lockOnScreenLockDelegate = AndroidUtils.LiveBooleanPreference("lock_on_screen_lock", true)
    private val lockOnScreenLock by lockOnScreenLockDelegate
    var isExporting = false
    var isStartingExternalApp = false
    private val screenLockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF && (lockOnScreenLock || !usfBackground)) {
                volumeManager.closeAll()
                TemporaryFileProvider.instance.wipe()
            }
        }
    }
    val volumeManager = VolumeManager(this).also {
        it.observe(object : VolumeManager.Observer {
            override fun onVolumeStateChanged(volume: VolumeData) {
                updateServicesStates()
            }

            override fun onAllVolumesClosed() {
                stopKeepAliveService()
                // closingService should not be running when this callback is triggered
            }
        })
    }

    override fun onCreate() {
        super<Application>.onCreate()
        if (isAlistProcess()) {
            // The AList process only hosts AlistService. It must not observe
            // app foreground/background transitions or wipe shared temp files.
            return
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        AndroidUtils.LiveBooleanPreference.init(this, usfBackgroundDelegate, usfKeepOpenDelegate, lockOnScreenLockDelegate)
        ContextCompat.registerReceiver(
            this,
            screenLockReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun isAlistProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            try {
                File("/proc/self/cmdline").readText(Charsets.UTF_8)
                    .substringBefore('\u0000')
            } catch (e: Exception) {
                null
            }
        }
        return processName?.endsWith(ALIST_PROCESS_SUFFIX) == true
    }

    fun updateServicesStates() {
        if (usfBackground && volumeManager.getVolumeCount() > 0) {
            if (usfKeepOpen) {
                stopService(closingServiceIntent)
                if (!AndroidUtils.isServiceRunning(this@VolumeManagerApp, KeepAliveService::class.java)) {
                    ContextCompat.startForegroundService(this, keepAliveServiceStartIntent)
                }
            } else {
                stopKeepAliveService()
                if (!AndroidUtils.isServiceRunning(this@VolumeManagerApp, ClosingService::class.java)) {
                    startService(closingServiceIntent)
                }
            }
        } else {
            stopService(closingServiceIntent)
            stopKeepAliveService()
        }
    }

    private fun stopKeepAliveService() {
        stopService(Intent(this, KeepAliveService::class.java))
    }

    override fun onResume(owner: LifecycleOwner) {
        isStartingExternalApp = false
    }

    override fun onStop(owner: LifecycleOwner) {
        if (!isStartingExternalApp) {
            if (!usfBackground) {
                volumeManager.closeAll()
            }
            if (!usfBackground || !isExporting) {
                TemporaryFileProvider.instance.wipe()
            }
        }
    }
}