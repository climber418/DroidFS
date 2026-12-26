package sushi.hardcore.droidfs.tools

import android.os.Bundle
import android.os.Environment
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.Tool
import sushi.hardcore.droidfs.databinding.ActivityDownloaderBinding
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Minimal m3u8 (HLS) downloader: downloads every MPEG-TS segment of a playlist and concatenates
 * them into a single .ts file.
 */
class M3u8DownloaderActivity : DrawerHostActivity() {
    companion object {
        private const val TAG = "M3u8Downloader"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android) DroidFS"
        private const val BANDWIDTH_REGEX = "BANDWIDTH=(\\d+)"
        private const val KEY_TAG = "#EXT-X-KEY"
        private const val KEY_METHOD_NONE = "METHOD=NONE"
        private const val STREAM_INF_TAG = "#EXT-X-STREAM-INF"
        private const val DEFAULT_FILE_NAME = "video"
        private const val OUTPUT_SUB_DIR = "m3u8"
        private const val OUTPUT_EXTENSION = ".ts"
        private const val PERCENT_MAX = 100
        private val ILLEGAL_FILE_NAME_CHARS = Regex("[\\\\/:*?\"<>|]")
    }

    override val tool = Tool.DOWNLOADER

    private lateinit var binding: ActivityDownloaderBinding
    private var downloadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDownloaderBinding.inflate(layoutInflater, contentContainer, true)
        binding.buttonStart.setOnClickListener { startDownload() }
    }

    private fun startDownload() {
        val url = binding.editUrl.text.toString().trim()
        if (url.isEmpty()) {
            Toast.makeText(this, R.string.downloader_url_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val fileName = binding.editName.text.toString().trim().ifEmpty { DEFAULT_FILE_NAME }
        binding.buttonStart.isEnabled = false
        binding.progress.progress = 0
        binding.textPercent.text = ""
        binding.textStatus.text = ""
        downloadJob = lifecycleScope.launch {
            try {
                val output = withContext(Dispatchers.IO) { download(url, fileName) }
                binding.textStatus.text = getString(R.string.downloader_finished, output.absolutePath)
            } catch (e: Exception) {
                Log.e(TAG, "download failed", e)
                binding.textStatus.text = getString(
                    R.string.downloader_failed,
                    e.message ?: e.javaClass.simpleName
                )
            } finally {
                binding.buttonStart.isEnabled = true
            }
        }
    }

    private suspend fun download(url: String, fileName: String): File {
        val segments = resolveSegments(url)
        val outputDir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), OUTPUT_SUB_DIR)
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            Log.e(TAG, "cannot create output directory: $outputDir")
            throw IOException("cannot create output directory: $outputDir")
        }
        val safeName = fileName.replace(ILLEGAL_FILE_NAME_CHARS, "_")
        val output = File(outputDir, safeName + OUTPUT_EXTENSION)
        output.outputStream().use { stream ->
            segments.forEachIndexed { index, segmentUrl ->
                stream.write(fetchBytes(segmentUrl))
                withContext(Dispatchers.Main) { updateProgress(index + 1, segments.size) }
            }
        }
        return output
    }

    private fun updateProgress(done: Int, total: Int) {
        val percent = done * PERCENT_MAX / total
        binding.progress.progress = percent
        binding.textPercent.text = "$percent%"
        binding.textStatus.text = getString(R.string.downloader_downloading, done, total)
    }

    private fun resolveSegments(url: String): List<String> {
        var playlistUrl = url
        var playlist = fetchText(playlistUrl)
        val variant = findBestVariant(playlist, playlistUrl)
        if (variant != null) {
            playlistUrl = variant
            playlist = fetchText(variant)
        }
        for (line in playlist.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith(KEY_TAG) && !trimmed.contains(KEY_METHOD_NONE)) {
                Log.e(TAG, "encrypted playlist is not supported: $playlistUrl")
                throw IOException(getString(R.string.downloader_unsupported_encryption))
            }
        }
        val base = URI(playlistUrl)
        val segments = playlist.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { base.resolve(it).toString() }
            .toList()
        if (segments.isEmpty()) {
            Log.e(TAG, "no segment found in playlist: $playlistUrl")
            throw IOException(getString(R.string.downloader_no_segments))
        }
        return segments
    }

    private fun findBestVariant(playlist: String, playlistUrl: String): String? {
        val lines = playlist.lines()
        var bestBandwidth = -1L
        var bestVariant: String? = null
        val bandwidthRegex = Regex(BANDWIDTH_REGEX)
        for (index in lines.indices) {
            val line = lines[index].trim()
            if (!line.startsWith(STREAM_INF_TAG)) {
                continue
            }
            val bandwidth = bandwidthRegex.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val variantLine = lines.drop(index + 1)
                .firstOrNull { it.isNotBlank() && !it.trim().startsWith("#") }
                ?.trim() ?: continue
            if (bandwidth > bestBandwidth) {
                bestBandwidth = bandwidth
                bestVariant = URI(playlistUrl).resolve(variantLine).toString()
            }
        }
        return bestVariant
    }

    private fun fetchText(url: String): String {
        val connection = openConnection(url)
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                Log.e(TAG, "HTTP $code while fetching $url")
                throw IOException("HTTP $code")
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchBytes(url: String): ByteArray {
        val connection = openConnection(url)
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                Log.e(TAG, "HTTP $code while fetching segment $url")
                throw IOException("HTTP $code: $url")
            }
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", USER_AGENT)
        return connection
    }

    override fun onDestroy() {
        super.onDestroy()
        downloadJob?.cancel()
    }
}
