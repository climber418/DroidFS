#include <jni.h>
#include <string.h>

#include "libalistlib.h"

/*
 * JNI bridge for the embedded AList (OpenList) server built by x-build-alist.
 * See app/alistlib/wrapper/main.go for the exported Go API.
 */

static GoString to_go_string(JNIEnv *env, jstring value, const char **chars) {
    GoString result = {NULL, 0};
    *chars = NULL;
    if (value == NULL) {
        return result;
    }
    *chars = (*env)->GetStringUTFChars(env, value, NULL);
    if (*chars == NULL) {
        return result;
    }
    result.p = (void *) *chars;
    result.n = (GoInt) strlen(*chars);
    return result;
}

static void release_go_string(JNIEnv *env, jstring value, const char *chars) {
    if (value != NULL && chars != NULL) {
        (*env)->ReleaseStringUTFChars(env, value, chars);
    }
}

JNIEXPORT void JNICALL
Java_sushi_hardcore_droidfs_tools_cloud189_AlistBridge_nativeSetConfigData(JNIEnv *env, jobject thiz,
                                                                           jstring jdata_dir) {
    const char *data_dir_chars;
    GoString data_dir = to_go_string(env, jdata_dir, &data_dir_chars);
    alist_set_config_data(data_dir);
    release_go_string(env, jdata_dir, data_dir_chars);
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_tools_cloud189_AlistBridge_nativeInit(JNIEnv *env, jobject thiz) {
    return (jint) alist_init();
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_tools_cloud189_AlistBridge_nativeSetHttpListen(JNIEnv *env, jobject thiz,
                                                                           jstring jaddress, jlong port) {
    const char *address_chars;
    GoString address = to_go_string(env, jaddress, &address_chars);
    GoInt result = alist_set_http_listen(address, (GoInt64) port);
    release_go_string(env, jaddress, address_chars);
    return (jint) result;
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_tools_cloud189_AlistBridge_nativeSetAdminPassword(JNIEnv *env, jobject thiz,
                                                                              jstring jpassword) {
    const char *password_chars;
    GoString password = to_go_string(env, jpassword, &password_chars);
    GoInt result = alist_set_admin_password(password);
    release_go_string(env, jpassword, password_chars);
    return (jint) result;
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_tools_cloud189_AlistBridge_nativeAdminUser(JNIEnv *env, jobject thiz,
                                                                       jbyteArray jdst) {
    jsize dst_len = (*env)->GetArrayLength(env, jdst);
    jbyte *dst = (*env)->GetByteArrayElements(env, jdst, NULL);
    GoSlice go_dst = {dst, (GoInt) dst_len, (GoInt) dst_len};
    GoInt written = alist_admin_user(go_dst);
    if (dst != NULL) {
        (*env)->ReleaseByteArrayElements(env, jdst, dst, written > 0 && written <= dst_len ? 0 : JNI_ABORT);
    }
    return (jint) written;
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_tools_cloud189_AlistBridge_nativeAddStorage(JNIEnv *env, jobject thiz,
                                                                        jstring jstorage_json) {
    const char *storage_chars;
    GoString storage_json = to_go_string(env, jstorage_json, &storage_chars);
    GoInt result = alist_add_storage(storage_json);
    release_go_string(env, jstorage_json, storage_chars);
    return (jint) result;
}

JNIEXPORT void JNICALL
Java_sushi_hardcore_droidfs_tools_cloud189_AlistBridge_nativeStart(JNIEnv *env, jobject thiz) {
    alist_start();
}

JNIEXPORT jboolean JNICALL
Java_sushi_hardcore_droidfs_tools_cloud189_AlistBridge_nativeIsRunning(JNIEnv *env, jobject thiz) {
    return alist_is_running();
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_tools_cloud189_AlistBridge_nativeShutdown(JNIEnv *env, jobject thiz,
                                                                      jlong timeout_ms) {
    return (jint) alist_shutdown((GoInt64) timeout_ms);
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_tools_cloud189_AlistBridge_nativeLogs(JNIEnv *env, jobject thiz,
                                                                  jbyteArray jdst) {
    jsize dst_len = (*env)->GetArrayLength(env, jdst);
    jbyte *dst = (*env)->GetByteArrayElements(env, jdst, NULL);
    GoSlice go_dst = {dst, (GoInt) dst_len, (GoInt) dst_len};
    GoInt written = alist_logs(go_dst);
    if (dst != NULL) {
        (*env)->ReleaseByteArrayElements(env, jdst, dst, written > 0 && written <= dst_len ? 0 : JNI_ABORT);
    }
    return (jint) written;
}
