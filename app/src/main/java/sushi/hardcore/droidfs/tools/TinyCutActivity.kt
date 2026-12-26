package sushi.hardcore.droidfs.tools

import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.Tool
import sushi.hardcore.droidfs.databinding.ActivityTinyCutBinding
import java.io.File
import java.util.Locale

/**
 * Simple MP4 trimmer based on media3-transformer.
 */
class TinyCutActivity : DrawerHostActivity() {
    companion object {
        private const val TAG = "TinyCut"
        private const val MS_PER_SECOND = 1000L
        private const val SECONDS_PER_MINUTE = 60L
        private const val MINUTES_PER_HOUR = 60L
        private const val MAX_TIME_PARTS = 3
        private const val OUTPUT_SUB_DIR = "TinyCut"
        private const val OUTPUT_PREFIX = "trim_"
        private const val OUTPUT_EXTENSION = ".mp4"
    }

    override val tool = Tool.TINY_CUT

    private lateinit var binding: ActivityTinyCutBinding
    private var sourceUri: Uri? = null
    private var durationMs = 0L
    private var transformer: Transformer? = null

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                Log.w(TAG, "cannot persist read permission for $uri", e)
            }
            sourceUri = uri
            loadVideoInfo(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTinyCutBinding.inflate(layoutInflater, contentContainer, true)
        binding.buttonPick.setOnClickListener { pickVideo.launch(arrayOf("video/*")) }
        binding.buttonExport.setOnClickListener { export() }
    }

    private fun loadVideoInfo(uri: Uri) {
        durationMs = 0L
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(this, uri)
            durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            Log.e(TAG, "cannot read metadata of $uri", e)
        } finally {
            retriever.release()
        }
        binding.textFile.text = uri.lastPathSegment ?: uri.toString()
        if (durationMs <= 0L) {
            Log.e(TAG, "invalid duration for $uri")
            binding.textDuration.text = ""
            binding.buttonExport.isEnabled = false
            return
        }
        binding.textDuration.text = getString(R.string.tiny_cut_duration, formatTime(durationMs))
        binding.editStart.setText(formatTime(0L))
        binding.editEnd.setText(formatTime(durationMs))
        binding.buttonExport.isEnabled = true
    }

    private fun export() {
        val uri = sourceUri
        if (uri == null) {
            Log.e(TAG, "export requested without source video")
            Toast.makeText(this, R.string.tiny_cut_no_video, Toast.LENGTH_SHORT).show()
            return
        }
        val startMs = parseTime(binding.editStart.text.toString())
        val endMs = parseTime(binding.editEnd.text.toString())
        if (startMs == null || endMs == null) {
            Toast.makeText(this, R.string.tiny_cut_invalid_time, Toast.LENGTH_SHORT).show()
            return
        }
        val clippedEnd = if (durationMs > 0L) minOf(endMs, durationMs) else endMs
        if (clippedEnd <= startMs) {
            Toast.makeText(this, R.string.tiny_cut_time_range, Toast.LENGTH_SHORT).show()
            return
        }
        val outputDir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), OUTPUT_SUB_DIR)
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            Log.e(TAG, "cannot create output directory: $outputDir")
            binding.textStatus.text = getString(R.string.tiny_cut_failed, outputDir.absolutePath)
            return
        }
        val outputFile = File(outputDir, OUTPUT_PREFIX + System.currentTimeMillis() + OUTPUT_EXTENSION)
        val mediaItem = MediaItem.Builder()
            .setUri(uri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(clippedEnd)
                    .build()
            )
            .build()
        val newTransformer = Transformer.Builder(this)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    setExporting(false)
                    binding.textStatus.text =
                        getString(R.string.tiny_cut_success, outputFile.absolutePath)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    Log.e(TAG, "export failed", exportException)
                    setExporting(false)
                    binding.textStatus.text = getString(
                        R.string.tiny_cut_failed,
                        exportException.message ?: exportException.javaClass.simpleName
                    )
                }
            })
            .build()
        transformer = newTransformer
        setExporting(true)
        newTransformer.start(EditedMediaItem.Builder(mediaItem).build(), outputFile.absolutePath)
    }

    private fun setExporting(exporting: Boolean) {
        binding.buttonPick.isEnabled = !exporting
        binding.buttonExport.isEnabled = !exporting
        binding.progress.isVisible = exporting
        if (exporting) {
            binding.textStatus.text = getString(R.string.tiny_cut_exporting)
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = ms / MS_PER_SECOND
        val hours = totalSeconds / (SECONDS_PER_MINUTE * MINUTES_PER_HOUR)
        val minutes = totalSeconds % (SECONDS_PER_MINUTE * MINUTES_PER_HOUR) / SECONDS_PER_MINUTE
        val seconds = totalSeconds % SECONDS_PER_MINUTE
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun parseTime(text: String): Long? {
        val parts = text.trim().split(":")
        if (parts.isEmpty() || parts.size > MAX_TIME_PARTS) {
            return null
        }
        var totalSeconds = 0L
        for (part in parts) {
            val value = part.trim().toLongOrNull() ?: return null
            totalSeconds = totalSeconds * SECONDS_PER_MINUTE + value
        }
        return totalSeconds * MS_PER_SECOND
    }

    override fun onDestroy() {
        super.onDestroy()
        transformer?.cancel()
    }
}
