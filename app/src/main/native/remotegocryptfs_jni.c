#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "libremotegocryptfs.h"

/*
 * JNI bridge for the remote gocryptfs engine (app/remotegocryptfs).
 *
 * Strings travel as UTF-8 through GetStringUTFChars/NewStringUTF only for paths
 * and URLs; JSON payloads are copied into caller provided byte arrays so that
 * non-BMP file names survive unchanged.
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

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_00024Companion_nativeInit(JNIEnv *env, jclass clazz,
                                                                                        jstring jbase_url,
                                                                                        jstring juser,
                                                                                        jstring jpassword,
                                                                                        jstring jcipher_root,
                                                                                        jbyteArray jvolume_password,
                                                                                        jstring jcache_dir,
                                                                                        jstring jtemp_dir,
                                                                                        jlong jcache_limit) {
    const char *base_url_chars;
    const char *user_chars;
    const char *password_chars;
    const char *cipher_root_chars;
    const char *cache_dir_chars;
    const char *temp_dir_chars;
    GoString base_url = to_go_string(env, jbase_url, &base_url_chars);
    GoString user = to_go_string(env, juser, &user_chars);
    GoString password = to_go_string(env, jpassword, &password_chars);
    GoString cipher_root = to_go_string(env, jcipher_root, &cipher_root_chars);
    GoString cache_dir = to_go_string(env, jcache_dir, &cache_dir_chars);
    GoString temp_dir = to_go_string(env, jtemp_dir, &temp_dir_chars);

    GoInt volume_password_len = (GoInt) (*env)->GetArrayLength(env, jvolume_password);
    jbyte *volume_password = (*env)->GetByteArrayElements(env, jvolume_password, NULL);
    GoSlice go_volume_password = {volume_password, volume_password_len, volume_password_len};

    GoInt session = gcfr_init(base_url, user, password, cipher_root, go_volume_password,
                              cache_dir, temp_dir, (GoInt64) jcache_limit);

    if (volume_password != NULL) {
        (*env)->ReleaseByteArrayElements(env, jvolume_password, volume_password, JNI_ABORT);
    }
    release_go_string(env, jbase_url, base_url_chars);
    release_go_string(env, juser, user_chars);
    release_go_string(env, jpassword, password_chars);
    release_go_string(env, jcipher_root, cipher_root_chars);
    release_go_string(env, jcache_dir, cache_dir_chars);
    release_go_string(env, jtemp_dir, temp_dir_chars);

    return (jint) session;
}

JNIEXPORT void JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_00024Companion_nativeSetLogFile(JNIEnv *env, jclass clazz,
                                                                                              jstring jlog_path) {
    const char *log_path_chars = NULL;
    GoString log_path = to_go_string(env, jlog_path, &log_path_chars);
    gcfr_set_log_file(log_path);
    release_go_string(env, jlog_path, log_path_chars);
}

JNIEXPORT void JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1close(JNIEnv *env, jobject thiz,
                                                                            jint sessionID) {
    gcfr_close((GoInt) sessionID);
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1list(JNIEnv *env, jobject thiz,
                                                                           jint sessionID, jstring jdir,
                                                                           jbyteArray jdst) {
    const char *dir_chars;
    GoString dir = to_go_string(env, jdir, &dir_chars);

    jsize dst_len = (*env)->GetArrayLength(env, jdst);
    jbyte *dst = (*env)->GetByteArrayElements(env, jdst, NULL);
    GoSlice go_dst = {dst, (GoInt) dst_len, (GoInt) dst_len};

    GoInt written = gcfr_list((GoInt) sessionID, dir, go_dst);

    if (dst != NULL) {
        (*env)->ReleaseByteArrayElements(env, jdst, dst, written > 0 && written <= dst_len ? 0 : JNI_ABORT);
    }
    release_go_string(env, jdir, dir_chars);

    return (jint) written;
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1stat(JNIEnv *env, jobject thiz,
                                                                           jint sessionID, jstring jpath,
                                                                           jbyteArray jdst) {
    const char *path_chars;
    GoString path = to_go_string(env, jpath, &path_chars);

    jsize dst_len = (*env)->GetArrayLength(env, jdst);
    jbyte *dst = (*env)->GetByteArrayElements(env, jdst, NULL);
    GoSlice go_dst = {dst, (GoInt) dst_len, (GoInt) dst_len};

    GoInt written = gcfr_stat((GoInt) sessionID, path, go_dst);

    if (dst != NULL) {
        (*env)->ReleaseByteArrayElements(env, jdst, dst, written > 0 && written <= dst_len ? 0 : JNI_ABORT);
    }
    release_go_string(env, jpath, path_chars);

    return (jint) written;
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1open(JNIEnv *env, jobject thiz,
                                                                           jint sessionID, jstring jpath,
                                                                           jint flags) {
    const char *path_chars;
    GoString path = to_go_string(env, jpath, &path_chars);
    GoInt handle = gcfr_open((GoInt) sessionID, path, (GoUint32) flags);
    release_go_string(env, jpath, path_chars);
    return (jint) handle;
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1create(JNIEnv *env, jobject thiz,
                                                                             jint sessionID, jstring jpath,
                                                                             jint flags, jint mode) {
    const char *path_chars;
    GoString path = to_go_string(env, jpath, &path_chars);
    GoInt handle = gcfr_create((GoInt) sessionID, path, (GoUint32) flags, (GoUint32) mode);
    release_go_string(env, jpath, path_chars);
    return (jint) handle;
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1read_1file(JNIEnv *env, jobject thiz,
                                                                                 jint sessionID, jint handleID,
                                                                                 jlong offset, jbyteArray jbuff,
                                                                                 jlong dstOffset, jint length) {
    jbyte *buff = (*env)->GetByteArrayElements(env, jbuff, NULL);
    if (buff == NULL) {
        return 0;
    }
    GoSlice go_buff = {buff + dstOffset, (GoInt) length, (GoInt) length};
    GoInt read = gcfr_read((GoInt) sessionID, (GoInt) handleID, (GoUint64) offset, go_buff);
    (*env)->ReleaseByteArrayElements(env, jbuff, buff, 0);
    return (jint) read;
}

JNIEXPORT jint JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1write_1file(JNIEnv *env, jobject thiz,
                                                                                  jint sessionID, jint handleID,
                                                                                  jlong offset, jbyteArray jbuff,
                                                                                  jlong srcOffset, jint length) {
    jbyte *buff = (*env)->GetByteArrayElements(env, jbuff, NULL);
    if (buff == NULL) {
        return 0;
    }
    GoSlice go_buff = {buff + srcOffset, (GoInt) length, (GoInt) length};
    GoInt written = gcfr_write((GoInt) sessionID, (GoInt) handleID, (GoUint64) offset, go_buff);
    (*env)->ReleaseByteArrayElements(env, jbuff, buff, JNI_ABORT);
    return (jint) written;
}

JNIEXPORT jboolean JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1truncate(JNIEnv *env, jobject thiz,
                                                                               jint sessionID, jint handleID,
                                                                               jlong size) {
    return gcfr_truncate((GoInt) sessionID, (GoInt) handleID, (GoUint64) size);
}

JNIEXPORT jboolean JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1close_1file(JNIEnv *env, jobject thiz,
                                                                                  jint sessionID, jint handleID) {
    return gcfr_close_file((GoInt) sessionID, (GoInt) handleID);
}

JNIEXPORT jboolean JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1remove_1file(JNIEnv *env, jobject thiz,
                                                                                   jint sessionID, jstring jpath) {
    const char *path_chars;
    GoString path = to_go_string(env, jpath, &path_chars);
    GoUint8 result = gcfr_unlink((GoInt) sessionID, path);
    release_go_string(env, jpath, path_chars);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1mkdir(JNIEnv *env, jobject thiz,
                                                                            jint sessionID, jstring jpath,
                                                                            jint mode) {
    const char *path_chars;
    GoString path = to_go_string(env, jpath, &path_chars);
    GoUint8 result = gcfr_mkdir((GoInt) sessionID, path, (GoUint32) mode);
    release_go_string(env, jpath, path_chars);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1rmdir(JNIEnv *env, jobject thiz,
                                                                            jint sessionID, jstring jpath) {
    const char *path_chars;
    GoString path = to_go_string(env, jpath, &path_chars);
    GoUint8 result = gcfr_rmdir((GoInt) sessionID, path);
    release_go_string(env, jpath, path_chars);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1rename(JNIEnv *env, jobject thiz,
                                                                             jint sessionID, jstring jold_path,
                                                                             jstring jnew_path) {
    const char *old_chars;
    const char *new_chars;
    GoString old_path = to_go_string(env, jold_path, &old_chars);
    GoString new_path = to_go_string(env, jnew_path, &new_chars);
    GoUint8 result = gcfr_rename((GoInt) sessionID, old_path, new_path);
    release_go_string(env, jold_path, old_chars);
    release_go_string(env, jnew_path, new_chars);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_sushi_hardcore_droidfs_filesystems_RemoteGocryptfsVolume_native_1is_1closed(JNIEnv *env, jobject thiz,
                                                                                 jint sessionID) {
    return gcfr_is_closed((GoInt) sessionID);
}
