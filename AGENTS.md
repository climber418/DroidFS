# AGENTS.md

Guidance for AI coding agents working in this repository.

## Project overview

DroidFS is an Android application that browses encrypted virtual filesystems (gocryptfs and CryFS) with its own internal file explorer instead of mounting volumes. Native encryption/muxing code comes from git submodules (`app/libgocryptfs`, `app/libcryfs`, `app/ffmpeg/ffmpeg`) and is compiled through CMake with NDK `28.2.13676358`. `libpdfviewer` is a sibling Gradle module used by the PDF viewer.

- Language: Kotlin (Java 17 bytecode target), view binding enabled.
- `compileSdk = 37`, `targetSdkVersion = 36`, `minSdkVersion = 21`.
- Package / applicationId: `sushi.hardcore.droidfs` (debug builds get the `.debug` suffix).
- Only `arm64-v8a` is built; ABI splits are locked to it in `app/build.gradle` (no other ABI, no universal APK).

## Build (mandatory environment)

Build inside the Microsandbox dev sandbox. Do **not** build from WSL or from the Windows host.

```bash
msb start MyDroidFS-dev
msb exec MyDroidFS-dev -- /bin/bash -lc \
  'export JAVA_HOME=/usr/lib/jvm/jdk-25.0.5.1+2; export ANDROID_HOME=/opt/android-sdk; export ANDROID_NDK_HOME=/opt/android-sdk/ndk/28.2.13676358; cd /workspace/DroidFS && ./gradlew assembleDebug --console=plain'
```

- `/workspace/DroidFS` is a bind mount of this repository, so edits are visible immediately.
- The sandbox SDK lives at `/opt/android-sdk`. The repo's `local.properties` contains a Windows `sdk.dir`, so always export `ANDROID_HOME` / `ANDROID_NDK_HOME` for sandbox builds.
- The Gradle daemon JVM is pinned to JDK 25 in `gradle/gradle-daemon-jvm.properties`. JDK 25 is installed in the sandbox at `/usr/lib/jvm/jdk-25.0.5.1+2`; export `JAVA_HOME` to it, otherwise Gradle tries to download the toolchain via `api.foojay.io` → GitHub, which may be blocked.
- Debug APK: `app/build/outputs/apk/debug/DroidFS-v<version>-debug-arm64-v8a.apk`.
- Release flavors use `-PdisableCryFS=true` / `-PdisableGocryptfs=true` (see [BUILD.md](BUILD.md)); the ABI is always `arm64-v8a`.
- Native submodules must be initialized (`git submodule update --init`) before a full build.
- Two Go libraries are built from this repository **before** Gradle (CMake imports their `.so`):
  - `./x-build-native` → `app/remotegocryptfs/build/arm64-v8a/libremotegocryptfs.so` (remote gocryptfs engine).
  - `./x-build-alist` → `app/alistlib/build/arm64-v8a/libalistlib.so` (embedded AList server). It downloads the pinned OpenList sources once into `app/alistlib/sources` and trims `drivers/all.go` to the 189/local drivers. Both `sources/` and `build/` are git-ignored.
- Convenience scripts: `x-build` runs `assembleDebug`. `x-install-debug` still hard-codes the stale package `com.langrasp.masternumber`; the real launch component is `sushi.hardcore.droidfs.debug/sushi.hardcore.droidfs.MainActivity`.

## Source layout

- [app/src/main/java/sushi/hardcore/droidfs](app/src/main/java/sushi/hardcore/droidfs) — volume lifecycle (`VolumeManager`, `VolumeDatabase`, `VolumeOpener`, `FingerprintProtector`), `MainActivity`, and [AppDrawer.kt](app/src/main/java/sushi/hardcore/droidfs/AppDrawer.kt) which defines every side-drawer entry via the `Tool` enum.
- `explorers/` file browser, `filesystems/` gocryptfs/CryFS wrappers, `file_viewers/` media/text/PDF viewers, `file_operations/` copy/move/delete service, `content_providers/`, `adapters/`, `widgets/`, `util/`.
- `tools/` self-contained tool screens hosted by the drawer (SlimBrowser, m3u8 Downloader, CloudDrive, GridPlayer, TinyCut). They extend [DrawerHostActivity](app/src/main/java/sushi/hardcore/droidfs/tools/DrawerHostActivity.kt).
- `tools/CloudDriveActivity` opens a gocryptfs volume stored on the 189 cloud drive. It starts the embedded AList server (or uses an external one provided by the user), browses the encrypted folders over WebDAV, then registers the decrypted folder as a remote volume: `VolumeData.isRemote = true`, never persisted in `VolumeDatabase`, never exposed by `VolumeProvider`.
- [app/alistlib](app/alistlib) — Go `package main` (`//export` C API) wrapping the OpenList server: data directory, admin password, storage creation, start/stop, in-memory log ring buffer. JNI bridge: `app/src/main/native/alistlib_jni.c`; Kotlin: `tools/cloud189/AlistBridge.kt` / `AlistServer.kt` / `AlistStorage.kt`. Fixes to the downloaded OpenList sources (e.g. zero length uploads on the 189 driver) are kept as diffs in [app/alistlib/patches](app/alistlib/patches) and applied by `x-build-alist`; never edit `app/alistlib/sources` in place, it is re-downloaded when `OPENLIST_TAG` changes.
- [app/remotegocryptfs](app/remotegocryptfs) — read/write gocryptfs engine operating on WebDAV instead of a local directory. Its module path is `libgocryptfs/v2/remotegocryptfs` with `replace libgocryptfs/v2 => ../libgocryptfs`, which lets it reuse `app/libgocryptfs/internal/{configfile,contentenc,cryptocore,nametransform}` without forking the submodule. JNI bridge: `app/src/main/native/remotegocryptfs_jni.c`; Kotlin: `filesystems/RemoteGocryptfsVolume.kt`.
- Resources: `app/src/main/res/{layout,drawable,values}`; localized strings live in both `values/strings.xml` and `values-zh-rCN/strings.xml`.

## Adding a tool screen

1. Create `MyToolActivity` in `tools/`, extend `DrawerHostActivity`, override `val tool = Tool.MY_TOOL`, inflate into `contentContainer`.
2. Add an entry to `AppDrawer.Tool` (title res, icon res, accent color res).
3. Register the activity in [AndroidManifest.xml](app/src/main/AndroidManifest.xml) with `android:exported="false"`.
4. Add the title string to both `values/strings.xml` and `values-zh-rCN/strings.xml`.

## Engineering conventions

- Use generated view bindings for new screens; avoid `findViewById` in new code.
- No magic numbers or magic strings — put them in a `companion object` constant (see [GridPlayerActivity.kt](app/src/main/java/sushi/hardcore/droidfs/tools/GridPlayerActivity.kt)) or in a resource.
- Never swallow errors: log before any early failure return; do not propagate with a bare `?: return` / `?`.
- Do not add `@NoArgsConstructor` merely to satisfy JSON deserialization.
- Do not route data through intermediate RAW files; keep it in memory unless a viewer genuinely requires a file.
- GridPlayer has a single drawer entry; the 1/2/4-cell switch is handled inside `GridPlayerActivity`, not in the drawer.
- Keep secrets and passwords out of logs; wipe sensitive material with `util/Wiper.kt`. The 189 cloud drive is reached only through AList/WebDAV — do not reintroduce direct 189 API clients or hard-coded credentials.
- The remote gocryptfs engine does its own WebDAV I/O in Go: `EncryptedVolume` implementations must stay free of networking code.
- The engine keeps a ciphertext block cache on disk (`cache.go`) below `/storage/emulated/0/store189` (20 GiB LRU, falls back to `cacheDir/remotegocryptfs`). Only ciphertext, directory IVs and long name sidecars may be cached — never plaintext or plaintext file names.
- Follow the existing naming style: snake_case resource ids, `activity_*.xml` / `drawer_*.xml` layouts, English code comments.

## Verification

There is no automated test suite. Verify changes by building the debug APK in the sandbox, and when a device is available install and launch it:

```bash
adb install -r app/build/outputs/apk/debug/DroidFS-v<version>-debug-arm64-v8a.apk
adb shell am start -n sushi.hardcore.droidfs.debug/sushi.hardcore.droidfs.MainActivity
```
