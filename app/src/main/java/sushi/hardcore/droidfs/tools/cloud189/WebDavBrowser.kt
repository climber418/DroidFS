package sushi.hardcore.droidfs.tools.cloud189

import android.util.Xml
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Minimal WebDAV client used by the cloud drive screen to pick a directory.
 *
 * The remote gocryptfs engine has its own (Go) WebDAV client; this one only
 * needs to list directories so the user can select the encrypted volume root.
 * OkHttp is used because [java.net.HttpURLConnection] rejects the PROPFIND
 * method as non-standard.
 */
class WebDavBrowser(private val endpoint: AlistServer.Endpoint) {
    companion object {
        private const val PROPFIND_METHOD = "PROPFIND"
        private const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>"""
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val READ_TIMEOUT_MS = 30_000L
        private const val STATUS_MULTI_STATUS = 207
        private const val STATUS_OK = 200
        private const val ENCODING = "UTF-8"
        private val XML_MEDIA_TYPE = "application/xml; charset=$ENCODING".toMediaType()
    }

    class WebDavException(message: String) : Exception(message)

    data class RemoteDirectory(val name: String, val relativePath: String)

    private val client = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    /**
     * Lists the sub-directories of [relativePath] ("" means the drive root).
     */
    fun listDirectories(relativePath: String): List<RemoteDirectory> {
        val requestUrl = buildUrl(relativePath)
        val request = Request.Builder()
            .url(requestUrl)
            .method(PROPFIND_METHOD, PROPFIND_BODY.toRequestBody(XML_MEDIA_TYPE))
            .header("Depth", "1")
            .header("Authorization", Credentials.basic(endpoint.user, endpoint.password, Charsets.UTF_8))
            .build()
        client.newCall(request).execute().use { response ->
            val status = response.code
            if (status != STATUS_MULTI_STATUS && status != STATUS_OK) {
                throw WebDavException("PROPFIND ${mountPath(relativePath)} failed with HTTP $status")
            }
            val body = response.body
                ?: throw WebDavException("PROPFIND ${mountPath(relativePath)} returned an empty body")
            val directories = mutableListOf<RemoteDirectory>()
            BufferedInputStream(body.byteStream()).use { stream ->
                parseDirectories(stream, requestUrl, relativePath, directories)
            }
            return directories.sortedBy { it.name.lowercase() }
        }
    }

    private fun parseDirectories(
        stream: BufferedInputStream,
        requestUrl: String,
        relativePath: String,
        directories: MutableList<RemoteDirectory>,
    ) {
        // The server echoes the request URL as the self-response href; compare
        // decoded paths so percent-encoding and the /dav prefix do not mismatch.
        val selfPath = decodeHrefPath(URI(requestUrl).rawPath ?: requestUrl).trimEnd('/')
        val parser = Xml.newPullParser()
        parser.setInput(stream, null)
        var href: String? = null
        var isCollection = false
        var insideResponse = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "response" -> {
                        insideResponse = true
                        href = null
                        isCollection = false
                    }
                    "href" -> if (insideResponse) {
                        href = parser.nextText()
                    }
                    "collection" -> if (insideResponse) {
                        isCollection = true
                    }
                }
                XmlPullParser.END_TAG -> if (parser.name == "response") {
                    insideResponse = false
                    addDirectory(href, isCollection, selfPath, relativePath, directories)
                }
            }
            event = parser.next()
        }
    }

    private fun addDirectory(
        href: String?,
        isCollection: Boolean,
        selfPath: String,
        relativePath: String,
        directories: MutableList<RemoteDirectory>,
    ) {
        if (!isCollection || href == null) {
            return
        }
        val decodedPath = decodeHrefPath(href).trimEnd('/')
        if (decodedPath.isEmpty() || decodedPath == selfPath) {
            return
        }
        val name = decodedPath.substringAfterLast('/')
        if (name.isEmpty()) {
            return
        }
        directories.add(RemoteDirectory(name, joinPath(relativePath, name)))
    }

    /**
     * Normalises a response href (path-absolute or absolute URL, possibly
     * percent-encoded) to a decoded path.
     */
    private fun decodeHrefPath(href: String): String {
        val rawPath = if (href.startsWith("http://", ignoreCase = true) ||
            href.startsWith("https://", ignoreCase = true)
        ) {
            runCatching { URI(href).rawPath }.getOrNull() ?: href
        } else {
            href
        }
        return URLDecoder.decode(rawPath, ENCODING)
    }

    private fun buildUrl(relativePath: String): String {
        val base = endpoint.davBaseUrl + AlistStorage.MOUNT_PATH
        val relative = relativePath.trim('/')
        if (relative.isEmpty()) {
            return "$base/"
        }
        return "$base/" + relative.split('/').joinToString("/") { escapeSegment(it) } + "/"
    }

    private fun mountPath(relativePath: String): String {
        val relative = relativePath.trim('/')
        return if (relative.isEmpty()) {
            AlistStorage.MOUNT_PATH
        } else {
            "${AlistStorage.MOUNT_PATH}/$relative"
        }
    }

    private fun escapeSegment(segment: String): String {
        return URLEncoder.encode(segment, ENCODING).replace("+", "%20")
    }

    private fun joinPath(parent: String, name: String): String {
        val trimmedParent = parent.trim('/')
        return if (trimmedParent.isEmpty()) {
            name
        } else {
            "$trimmedParent/$name"
        }
    }

    /** Directory path relative to the 189 mount, ready to be used as cipher root. */
    fun cipherRootOf(relativePath: String): String {
        return mountPath(relativePath)
    }
}
