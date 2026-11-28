# Media Converter for Android

An Android utility for combining separate DASH audio/video files into a shareable MP4.

## First version
- Scan a user-selected PiliPlus download folder using Android Storage Access Framework.
- Detect video_id/c_cid/quality_id/video.m4s and audio.m4s pairs.
- Remux with FFmpeg stream copy (no re-encoding).
- Share output or save it to a user-selected destination.
- Manually select video and audio sources.

## Build
Requires JDK 17 and Android SDK 36. Run `gradle assembleDebug`.

The debug APK is produced at `app/build/outputs/apk/debug/app-debug.apk`.

## Notes
The app does not request broad storage permissions. The user grants access through Android's folder picker. Remuxing assumes the M4S files contain required fragmented MP4 initialization metadata. If a source is incomplete or has a different layout, FFmpeg reports the failure.
FFmpegKit dependency: dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.9 (LGPL).

## Android protected folders

Android 11 and newer normally prevent the system document picker from granting ordinary apps access to Android/data. The folder scanner therefore works only for folders the user can actually grant. For PiliPlus private downloads, use PiliPlus's share action if it can share both streams, or use a file manager with the required access to share audio.m4s and video.m4s into this app. Root/Shizuku-assisted browsing is not implemented in this first version.
