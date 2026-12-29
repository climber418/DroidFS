package sushi.hardcore.droidfs.tools.cloud189

import org.json.JSONObject

/**
 * Creates/updates the 189 cloud storage inside the embedded AList server.
 *
 * Only the fields DroidFS needs are set; AList fills the remaining storage
 * options with the driver defaults.
 */
object AlistStorage {
    const val DRIVER_189_PC = "189CloudPC"
    const val MOUNT_PATH = "/189"

    private const val KEY_LOGIN_TYPE = "login_type"
    private const val KEY_USERNAME = "username"
    private const val KEY_PASSWORD = "password"
    private const val KEY_ROOT_FOLDER_ID = "root_folder_id"
    private const val KEY_ACCOUNT_TYPE = "type"
    private const val LOGIN_TYPE_PASSWORD = "password"
    private const val ACCOUNT_TYPE_PERSONAL = "personal"
    private const val DEFAULT_ROOT_FOLDER_ID = "-11"
    private const val DEFAULT_CACHE_EXPIRATION_SECONDS = 30
    private const val DEFAULT_ORDER = 0
    private const val STATUS_WORK = "work"
    // Stream the bytes through AList so that HTTP Range requests keep working
    // even when the 189 driver hands out short lived links.
    private const val WEBDAV_POLICY_NATIVE_PROXY = "native_proxy"
    private const val REMARK = "DroidFS 189"

    /**
     * Builds the storage JSON consumed by the embedded AList engine.
     *
     * The engine call lives in [AlistService] so the main process never loads
     * the AList Go runtime.
     */
    fun buildCloud189Config(username: String, password: String): String {
        val addition = JSONObject()
            .put(KEY_LOGIN_TYPE, LOGIN_TYPE_PASSWORD)
            .put(KEY_USERNAME, username)
            .put(KEY_PASSWORD, password)
            .put(KEY_ROOT_FOLDER_ID, DEFAULT_ROOT_FOLDER_ID)
            .put(KEY_ACCOUNT_TYPE, ACCOUNT_TYPE_PERSONAL)

        val storage = JSONObject()
            .put("mount_path", MOUNT_PATH)
            .put("order", DEFAULT_ORDER)
            .put("driver", DRIVER_189_PC)
            .put("cache_expiration", DEFAULT_CACHE_EXPIRATION_SECONDS)
            .put("status", STATUS_WORK)
            .put("addition", addition.toString())
            .put("remark", REMARK)
            .put("webdav_policy", WEBDAV_POLICY_NATIVE_PROXY)

        return storage.toString()
    }
}
