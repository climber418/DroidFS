package sushi.hardcore.droidfs.tools.cloud189

import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * Client for the China Telecom 189 cloud drive PC endpoints.
 *
 * The login flow is the same one used by the 189 PC client: fetch the login page parameters,
 * encrypt the credentials with the server RSA key, submit them, then exchange the login redirect
 * for a session key/secret used to sign every API request.
 */
class Cloud189Client {
    companion object {
        private const val TAG = "Cloud189Client"

        private const val APP_ID = "9317140619"
        private const val ACCOUNT_TYPE = "02"
        private const val CLIENT_TYPE = "10020"
        private const val VERSION = "7.2.4.0"
        private const val PC = "TELEPC"
        private const val CHANNEL_ID = "web_cloud.189.cn"

        private const val WEB_URL = "https://cloud.189.cn"
        private const val AUTH_URL = "https://open.e.189.cn"
        private const val API_URL = "https://api.cloud.189.cn"
        private const val RETURN_URL = "https://m.cloud.189.cn/zhuanti/2020/loginErrorPc/index.html"

        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
        private const val ACCEPT_JSON = "application/json;charset=UTF-8"

        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_REDIRECTS = 5
        private const val BUFFER_SIZE = 64 * 1024
        private const val PAGE_SIZE = 1000
        private const val MAX_PAGES = 100
        private const val PERCENT_MAX = 100
        private const val CAPTCHA_MIN_BYTES = 20
        private const val PART_SUFFIX = ".part"

        private val LT_REGEX = Regex("lt\\s*=\\s*\"([^\"]+)\"")
        private val REQ_ID_REGEX = Regex("reqId\\s*=\\s*\"([^\"]+)\"")
        private val PARAM_ID_REGEX = Regex("paramId\\s*=\\s*\"([^\"]+)\"")
        private val CAPTCHA_TOKEN_REGEX = Regex("'captchaToken'\\s+value='([^']+)'")

        private val SESSION_EXPIRED_MARKERS = listOf(
            "InvalidSessionKey",
            "userSessionBO is null",
            "session expired",
        )

        private const val PNG_MAGIC_FIRST = 0x89
        private const val JPEG_MAGIC_FIRST = 0xFF
        private const val JPEG_MAGIC_SECOND = 0xD8
        private const val IMAGE_MAGIC_MIN_LENGTH = 4

        private const val PARAM_SEPARATOR = "&"
        private const val PARAM_ASSIGN = "="
    }

    private val cookies = mutableMapOf<String, String>()
    private var sessionKey: String? = null
    private var sessionSecret: String? = null

    private class HttpResult(
        val code: Int,
        val body: ByteArray,
        val location: String?,
        val url: String,
    ) {
        fun text(): String = String(body, StandardCharsets.UTF_8)
    }

    private class LoginPage(
        val referer: String,
        val lt: String,
        val reqId: String,
        val paramId: String,
        val captchaToken: String,
        val userFinger: String,
    )

    /**
     * State kept between [beginLogin] and [finishLogin] so the user can solve a captcha.
     */
    class LoginAttempt internal constructor(
        internal val headers: Map<String, String>,
        internal val paramId: String,
        internal val captchaToken: String,
        internal val rsaUsername: String,
        internal val rsaPassword: String,
        internal val returnUrl: String,
        internal val accountType: String,
        internal val clientType: String,
        internal val pageKey: String,
        val captchaImage: ByteArray?,
    )

    /**
     * Fetches the login page, prepares the encrypted credentials and returns a captcha image when
     * the server asks for one. On success [LoginAttempt.captchaImage] is null.
     */
    fun beginLogin(username: String, password: String): LoginAttempt {
        resetSession()
        val page = fetchLoginPage()
        val headers = loginHeaders(page.referer, page.lt, page.reqId, page.userFinger)

        val appConfResponse = postForm(
            "$AUTH_URL/api/logbox/oauth2/appConf.do",
            mapOf("version" to "2.0", "appKey" to APP_ID),
            headers,
        )
        val appConf = parseJson(appConfResponse.text(), "login configuration")
        val appConfResult = appConf.optString("result")
        if (appConfResult.isNotEmpty() && appConfResult != "0") {
            throw Cloud189Exception(appConf.optString("msg").ifEmpty { "login configuration failed" })
        }
        val appConfData = appConf.optJSONObject("data")
            ?: throw Cloud189Exception("missing login configuration")
        val paramId = appConfData.optString("paramId").ifEmpty { page.paramId }
        if (paramId.isEmpty()) {
            throw Cloud189Exception("missing login parameter")
        }
        val accountType = appConfData.optString("accountType").ifEmpty { ACCOUNT_TYPE }
        val clientType = appConfData.optString("clientType").ifEmpty { CLIENT_TYPE }
        val pageKey = appConfData.optString("pageKey").ifEmpty { "normal" }
        val returnUrl = appConfData.optString("returnUrl").ifEmpty { RETURN_URL }

        val encryptResponse = postForm(
            "$AUTH_URL/api/logbox/config/encryptConf.do",
            mapOf("appId" to APP_ID),
            headers,
        )
        val encryptData = parseJson(encryptResponse.text(), "login key").optJSONObject("data")
            ?: throw Cloud189Exception("missing login key")
        val publicKey = encryptData.optString("pubKey")
        if (publicKey.isEmpty()) {
            throw Cloud189Exception("missing login key")
        }
        val keyPrefix = encryptData.optString("pre")
        val rsaUsername = keyPrefix + rsaEncrypt(publicKey, username)
        val rsaPassword = keyPrefix + rsaEncrypt(publicKey, password)

        val needCaptchaResponse = postForm(
            "$AUTH_URL/api/logbox/oauth2/needcaptcha.do",
            mapOf(
                "appKey" to APP_ID,
                "accountType" to accountType,
                "userName" to rsaUsername,
            ),
            headers,
        )
        val captchaImage = if (needCaptchaResponse.text().trim() == "0") {
            null
        } else {
            fetchCaptcha(headers, page)
        }

        return LoginAttempt(
            headers = headers,
            paramId = paramId,
            captchaToken = page.captchaToken,
            rsaUsername = rsaUsername,
            rsaPassword = rsaPassword,
            returnUrl = returnUrl,
            accountType = accountType,
            clientType = clientType,
            pageKey = pageKey,
            captchaImage = captchaImage,
        )
    }

    /**
     * Submits the credentials (and the optional captcha code) and stores the resulting session.
     */
    fun finishLogin(attempt: LoginAttempt, captchaCode: String) {
        val form = linkedMapOf(
            "version" to "v2.0",
            "apToken" to "",
            "pageKey" to attempt.pageKey,
            "epd" to attempt.rsaPassword,
            "appKey" to APP_ID,
            "accountType" to attempt.accountType,
            "userName" to attempt.rsaUsername,
            "password" to attempt.rsaPassword,
            "validateCode" to captchaCode,
            "captchaToken" to attempt.captchaToken,
            "returnUrl" to attempt.returnUrl,
            "mailSuffix" to "",
            "dynamicCheck" to "FALSE",
            "clientType" to attempt.clientType,
            "cb_SaveName" to "1",
            "isOauth2" to "false",
            "state" to "",
            "paramId" to attempt.paramId,
            "captchaType" to "",
            "smsValidateCode" to "",
        )
        val response = postForm(
            "$AUTH_URL/api/logbox/oauth2/loginSubmit.do",
            form,
            attempt.headers,
        )
        val json = parseJson(response.text(), "login result")
        val result = json.optInt("result", -1)
        if (result != 0) {
            throw Cloud189Exception(json.optString("msg").ifEmpty { "sign in failed ($result)" })
        }
        val redirectUrl = json.optString("toUrl")
        if (redirectUrl.isEmpty()) {
            throw Cloud189Exception(json.optString("msg").ifEmpty { "sign in failed: no redirect" })
        }
        exchangeSession(redirectUrl)
    }

    /**
     * Lists every child of [folderId]. Folders come first, then files sorted by name.
     */
    fun listFolder(folderId: String): List<Cloud189Item> {
        val items = mutableListOf<Cloud189Item>()
        var page = 1
        while (page <= MAX_PAGES) {
            val json = signedGet(
                "$API_URL/listFiles.action",
                linkedMapOf(
                    "folderId" to folderId,
                    "fileType" to "0",
                    "mediaAttr" to "0",
                    "iconOption" to "5",
                    "pageNum" to page.toString(),
                    "pageSize" to PAGE_SIZE.toString(),
                    "recursive" to "0",
                    "orderBy" to "filename",
                    "descending" to "false",
                ),
            )
            val fileList = json.optJSONObject("fileListAO")
            if (fileList == null) {
                Log.w(TAG, "list response without fileListAO")
                break
            }
            val folders = fileList.optJSONArray("folderList")
            val files = fileList.optJSONArray("fileList")
            val folderCount = folders?.length() ?: 0
            val fileCount = files?.length() ?: 0
            for (index in 0 until folderCount) {
                val folder = folders?.optJSONObject(index) ?: continue
                items.add(
                    Cloud189Item(
                        id = folder.optString("id"),
                        name = folder.optString("name"),
                        isFolder = true,
                        size = 0L,
                        modified = folder.optString("lastOpTime"),
                    )
                )
            }
            for (index in 0 until fileCount) {
                val file = files?.optJSONObject(index) ?: continue
                items.add(
                    Cloud189Item(
                        id = file.optString("id"),
                        name = file.optString("name"),
                        isFolder = false,
                        size = file.optLong("size"),
                        modified = file.optString("lastOpTime"),
                    )
                )
            }
            if (folderCount + fileCount == 0) {
                break
            }
            val total = fileList.optInt("count", 0)
            if (total > 0 && items.size >= total) {
                break
            }
            page++
        }
        if (page > MAX_PAGES) {
            Log.w(TAG, "folder listing reached the page limit")
        }
        items.sortWith(
            compareByDescending<Cloud189Item> { it.isFolder }
                .thenBy { it.name.lowercase() }
        )
        return items
    }

    /**
     * Resolves the final CDN URL of a file.
     */
    fun getDownloadUrl(fileId: String): String {
        val json = signedGet(
            "$API_URL/getFileDownloadUrl.action",
            linkedMapOf(
                "fileId" to fileId,
                "dt" to "3",
                "flag" to "1",
            ),
        )
        var url = json.optString("fileDownloadUrl").ifEmpty { json.optString("downloadUrl") }
        if (url.isEmpty()) {
            throw Cloud189Exception("missing download URL")
        }
        url = url.replace("&amp;", "&")
        if (url.startsWith("http://")) {
            url = "https://" + url.removePrefix("http://")
        }
        return resolveRedirect(url)
    }

    /**
     * Downloads [url] into [target] and reports progress as (downloadedBytes, totalBytes).
     */
    fun download(url: String, target: File, onProgress: (Long, Long) -> Unit) {
        var currentUrl = url
        var redirects = 0
        while (true) {
            val connection = openConnection(
                currentUrl,
                "GET",
                mapOf("Referer" to WEB_URL, "Accept" to "*/*"),
                null,
            )
            try {
                val code = connection.responseCode
                captureCookies(connection)
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                    connection.disconnect()
                    if (location.isNullOrEmpty()) {
                        throw Cloud189Exception("download redirect without location")
                    }
                    if (++redirects > MAX_REDIRECTS) {
                        throw Cloud189Exception("too many download redirects")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw Cloud189Exception("download HTTP $code")
                }
                val total = connection.contentLength.toLong()
                val parent = target.parentFile
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw Cloud189Exception("cannot create directory: $parent")
                }
                val part = File(parent, target.name + PART_SUFFIX)
                try {
                    connection.inputStream.use { input ->
                        part.outputStream().use { output ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            var written = 0L
                            var lastPercent = -1
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) {
                                    break
                                }
                                output.write(buffer, 0, read)
                                written += read
                                if (total > 0) {
                                    val percent = (written * PERCENT_MAX / total).toInt()
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        onProgress(written, total)
                                    }
                                }
                            }
                            onProgress(written, if (total > 0) total else written)
                        }
                    }
                } catch (e: Exception) {
                    part.delete()
                    throw e
                }
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                return
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun fetchLoginPage(): LoginPage {
        val loginUrl = "$WEB_URL/api/portal/unifyLoginForPC.action" +
            "?appId=$APP_ID" +
            "&clientType=$CLIENT_TYPE" +
            "&returnURL=${urlEncode(RETURN_URL)}" +
            "&timeStamp=${System.currentTimeMillis()}"
        val response = execute(loginUrl, "GET", emptyMap(), null, true)
        if (response.code != HttpURLConnection.HTTP_OK) {
            throw Cloud189Exception("login page HTTP ${response.code}")
        }
        val finalUrl = response.url
        var lt = queryParam(finalUrl, "lt").orEmpty()
        var reqId = queryParam(finalUrl, "reqId").orEmpty()
        var paramId = queryParam(finalUrl, "paramId").orEmpty()
        var captchaToken = queryParam(finalUrl, "captchaToken").orEmpty()
        if (lt.isEmpty() || reqId.isEmpty()) {
            val body = response.text()
            if (lt.isEmpty()) {
                lt = regexGroup(LT_REGEX, body).orEmpty()
            }
            if (reqId.isEmpty()) {
                reqId = regexGroup(REQ_ID_REGEX, body).orEmpty()
            }
            if (paramId.isEmpty()) {
                paramId = regexGroup(PARAM_ID_REGEX, body).orEmpty()
            }
            if (captchaToken.isEmpty()) {
                captchaToken = regexGroup(CAPTCHA_TOKEN_REGEX, body).orEmpty()
            }
        }
        if (lt.isEmpty() || reqId.isEmpty()) {
            throw Cloud189Exception("missing login page parameters")
        }
        val userFinger = Random.nextLong(1_000_000_000L, 10_000_000_000L).toString()
        return LoginPage(finalUrl, lt, reqId, paramId, captchaToken, userFinger)
    }

    private fun fetchCaptcha(headers: Map<String, String>, page: LoginPage): ByteArray {
        val url = "$AUTH_URL/api/logbox/oauth2/picCaptcha.do" +
            "?token=${urlEncode(page.captchaToken)}" +
            "&REQID=${urlEncode(page.reqId)}" +
            "&rnd=${System.currentTimeMillis()}"
        val response = execute(url, "GET", headers, null, true)
        if (
            response.code != HttpURLConnection.HTTP_OK ||
            response.body.size <= CAPTCHA_MIN_BYTES ||
            !isImage(response.body)
        ) {
            Log.w(
                TAG,
                "captcha image unavailable (HTTP ${response.code}, ${response.body.size} bytes)"
            )
            throw Cloud189Exception("captcha required but image unavailable")
        }
        return response.body
    }

    private fun exchangeSession(redirectUrl: String) {
        val query = "returnType=JSON" +
            "&redirectURL=${urlEncode(redirectUrl)}" +
            "&${clientSuffix()}"
        val response = postForm(
            "$API_URL/getSessionForPC.action?$query",
            emptyMap(),
            mapOf(
                "X-Request-ID" to UUID.randomUUID().toString(),
                "Referer" to WEB_URL,
            ),
        )
        val json = parseJson(response.text(), "session")
        val resCode = json.optString("res_code")
        if (resCode.isNotEmpty() && resCode != "0") {
            throw Cloud189Exception(errorMessage(json).ifEmpty { "session error $resCode" })
        }
        val key = json.optString("sessionKey")
        val secret = json.optString("sessionSecret")
        if (key.isEmpty() || secret.isEmpty()) {
            throw Cloud189Exception(errorMessage(json).ifEmpty { "missing session key" })
        }
        sessionKey = key
        sessionSecret = secret
    }

    private fun signedGet(baseUrl: String, params: Map<String, String>): JSONObject {
        val key = sessionKey ?: throw Cloud189SessionExpiredException()
        val secret = sessionSecret ?: throw Cloud189SessionExpiredException()
        val query = params.entries.joinToString(PARAM_SEPARATOR) {
            urlEncode(it.key) + PARAM_ASSIGN + urlEncode(it.value)
        }
        val fullUrl = "$baseUrl?$query&${clientSuffix()}"
        val date = httpDate()
        val headers = mapOf(
            "Date" to date,
            "SessionKey" to key,
            "X-Request-ID" to UUID.randomUUID().toString(),
            "Signature" to signature(secret, key, baseUrl, date),
            "Referer" to WEB_URL,
        )
        val response = execute(fullUrl, "GET", headers, null, true)
        if (response.code != HttpURLConnection.HTTP_OK) {
            throw Cloud189Exception("HTTP ${response.code}")
        }
        val json = parseJson(response.text(), "API")
        checkApiError(json)
        return json
    }

    private fun checkApiError(json: JSONObject) {
        val resCode = json.optString("res_code")
        val errorCode = json.optString("errorCode")
        val code = json.optString("code")
        val hasError = (resCode.isNotEmpty() && resCode != "0") ||
            errorCode.isNotEmpty() ||
            (code.isNotEmpty() && code != "SUCCESS")
        if (!hasError) {
            return
        }
        val message = errorMessage(json)
        val marker = "$resCode $errorCode $code $message"
        if (SESSION_EXPIRED_MARKERS.any { marker.contains(it, ignoreCase = true) }) {
            throw Cloud189SessionExpiredException()
        }
        throw Cloud189Exception(
            message.ifEmpty { "189 API error: $resCode $errorCode $code".trim() }
        )
    }

    private fun signature(secret: String, key: String, baseUrl: String, date: String): String {
        val path = URI(baseUrl).path ?: "/"
        val data = "SessionKey=$key&Operate=GET&RequestURI=$path&Date=$date"
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA1"))
        return mac.doFinal(data.toByteArray(StandardCharsets.UTF_8)).toHexUpper()
    }

    private fun resolveRedirect(url: String): String {
        var currentUrl = url
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            val connection = openConnection(
                currentUrl,
                "GET",
                mapOf("Referer" to WEB_URL, "Accept" to "*/*"),
                null,
            )
            try {
                val code = connection.responseCode
                captureCookies(connection)
                if (code !in 300..399) {
                    return currentUrl
                }
                val location = connection.getHeaderField("Location")
                if (location.isNullOrEmpty()) {
                    return currentUrl
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                redirects++
            } finally {
                connection.disconnect()
            }
        }
        return currentUrl
    }

    private fun openConnection(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("User-Agent", USER_AGENT)
        connection.setRequestProperty("Accept", ACCEPT_JSON)
        if (cookies.isNotEmpty()) {
            connection.setRequestProperty("Cookie", cookieHeader())
        }
        for ((key, value) in headers) {
            connection.setRequestProperty(key, value)
        }
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty(
                "Content-Type",
                "application/x-www-form-urlencoded; charset=UTF-8"
            )
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }
        return connection
    }

    private fun execute(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
        followRedirects: Boolean,
    ): HttpResult {
        var currentUrl = url
        var currentMethod = method
        var currentBody = body
        var redirects = 0
        while (true) {
            val connection = openConnection(currentUrl, currentMethod, headers, currentBody)
            val code = connection.responseCode
            captureCookies(connection)
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (!followRedirects || location.isNullOrEmpty()) {
                    return HttpResult(code, ByteArray(0), location, currentUrl)
                }
                if (++redirects > MAX_REDIRECTS) {
                    throw Cloud189Exception("too many redirects")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                if (code == HttpURLConnection.HTTP_SEE_OTHER || currentMethod == "POST") {
                    currentMethod = "GET"
                    currentBody = null
                }
                continue
            }
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            connection.disconnect()
            return HttpResult(code, bytes, null, currentUrl)
        }
    }

    private fun postForm(
        url: String,
        form: Map<String, String>,
        headers: Map<String, String>,
    ): HttpResult {
        val response = execute(url, "POST", headers, encodeForm(form), true)
        if (response.code != HttpURLConnection.HTTP_OK) {
            throw Cloud189Exception("HTTP ${response.code}")
        }
        return response
    }

    private fun captureCookies(connection: HttpURLConnection) {
        val headerFields = connection.headerFields ?: return
        for ((key, values) in headerFields) {
            if (!"Set-Cookie".equals(key, ignoreCase = true)) {
                continue
            }
            for (raw in values) {
                val pair = raw.substringBefore(';').trim()
                val separator = pair.indexOf('=')
                if (separator <= 0) {
                    continue
                }
                val name = pair.substring(0, separator).trim()
                val value = pair.substring(separator + 1).trim()
                if (
                    value.isEmpty() ||
                    raw.contains("Max-Age=0", ignoreCase = true) ||
                    raw.contains("01 Jan 1970", ignoreCase = true)
                ) {
                    cookies.remove(name)
                } else {
                    cookies[name] = value
                }
            }
        }
    }

    private fun cookieHeader(): String =
        cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    private fun loginHeaders(
        referer: String,
        lt: String,
        reqId: String,
        userFinger: String,
    ): Map<String, String> = mapOf(
        "REQID" to reqId,
        "lt" to lt,
        "Referer" to referer,
        "user-finger" to userFinger,
        "Accept" to ACCEPT_JSON,
    )

    private fun clientSuffix(): String =
        "clientType=$PC" +
            "&version=$VERSION" +
            "&channelId=$CHANNEL_ID" +
            "&rand=${Random.nextLong(100_000)}_${Random.nextLong(10_000_000_000L)}"

    private fun resetSession() {
        sessionKey = null
        sessionSecret = null
        cookies.clear()
    }

    private fun encodeForm(form: Map<String, String>): ByteArray =
        form.entries.joinToString(PARAM_SEPARATOR) {
            urlEncode(it.key) + PARAM_ASSIGN + urlEncode(it.value)
        }.toByteArray(StandardCharsets.UTF_8)

    private fun queryParam(url: String, key: String): String? {
        val query = URI(url).rawQuery ?: return null
        for (part in query.split(PARAM_SEPARATOR)) {
            val separator = part.indexOf('=')
            if (separator <= 0) {
                continue
            }
            if (urlDecode(part.substring(0, separator)) == key) {
                return urlDecode(part.substring(separator + 1))
            }
        }
        return null
    }

    private fun regexGroup(regex: Regex, text: String): String? =
        regex.find(text)?.groupValues?.getOrNull(1)

    private fun rsaEncrypt(publicKey: String, value: String): String {
        val keyBytes = Base64.decode(publicKey, Base64.DEFAULT)
        val key = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(keyBytes))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8)).toHexUpper()
    }

    private fun isImage(bytes: ByteArray): Boolean {
        if (bytes.size < IMAGE_MAGIC_MIN_LENGTH) {
            return false
        }
        val png = (bytes[0].toInt() and 0xFF) == PNG_MAGIC_FIRST &&
            bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() &&
            bytes[3] == 'G'.code.toByte()
        val jpeg = (bytes[0].toInt() and 0xFF) == JPEG_MAGIC_FIRST &&
            (bytes[1].toInt() and 0xFF) == JPEG_MAGIC_SECOND
        return png || jpeg
    }

    private fun parseJson(text: String, context: String): JSONObject =
        try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.e(TAG, "invalid $context response", e)
            throw Cloud189Exception("invalid $context response")
        }

    private fun errorMessage(json: JSONObject): String =
        json.optString("res_message").ifEmpty {
            json.optString("errorMsg").ifEmpty {
                json.optString("message").ifEmpty {
                    json.optString("msg")
                }
            }
        }

    private fun httpDate(): String {
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("GMT")
        return format.format(Date())
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun urlDecode(value: String): String =
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())

    private fun ByteArray.toHexUpper(): String =
        joinToString("") { "%02X".format(it.toInt() and 0xFF) }
}

open class Cloud189Exception(message: String) : IOException(message)

class Cloud189SessionExpiredException : Cloud189Exception("189 session expired")

/**
 * One file or folder returned by the 189 cloud drive.
 */
data class Cloud189Item(
    val id: String,
    val name: String,
    val isFolder: Boolean,
    val size: Long,
    val modified: String,
    val isParent: Boolean = false,
)
