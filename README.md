# 行车记录仪（xingchejiluyi）

个人用 Android 行车记录仪 App（目标机：小米 13 / HyperOS / Android 16）。需求以仓库外 V1.1 文档为准。

## Build

```bash
export ANDROID_SDK_ROOT=/path/to/android-sdk   # if needed
./gradlew assembleDebug
```

Debug APK (debuggable=true — HyperOS may restrict):

- `app/build/outputs/apk/debug/app-debug.apk`

Release APK (debuggable=false; requires local signing env, never commit keystore):

```bash
# Provide a private upload keystore via env (example names):
# DASHCAM_STORE_FILE / DASHCAM_STORE_PASSWORD / DASHCAM_KEY_ALIAS / DASHCAM_KEY_PASSWORD
./gradlew assembleRelease
```

- `app/build/outputs/apk/release/app-release.apk`

Install on device:

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

## Notes

- Package / applicationId: `com.mahaiz.dashcam`
- Recordings are published to MediaStore under `Movies/Dashcam`
- Filenames: `dashcam_YYYYMMDD_HHMMSS_<lens>_<res>.mp4`
- Incomplete segments (process kill / missing `moov`) are scanned on next launch and repaired when possible before appearing in playback
