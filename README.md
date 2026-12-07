# 行车记录仪（xingchejiluyi）

个人用 Android 行车记录仪 App（目标机：小米 13 / HyperOS / Android 16）。需求以仓库外 V1.1 文档为准。

## Build

```bash
export ANDROID_SDK_ROOT=/path/to/android-sdk   # if needed
./gradlew assembleDebug
```

Debug APK:

- `app/build/outputs/apk/debug/app-debug.apk`

Install on device:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Notes

- Package / applicationId: `com.mahaiz.dashcam`
- Recordings are published to MediaStore under `Movies/Dashcam`
- Filenames: `dashcam_YYYYMMDD_HHMMSS_<lens>_<res>.mp4`
- Incomplete segments (process kill / missing `moov`) are scanned on next launch and repaired when possible before appearing in playback
