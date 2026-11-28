# Media Converter for Android

A small Android app for combining separate DASH audio/video files into a shareable MP4.

## Main workflow

1. Tap **Root 掃描 PiliPlus 下載**.
2. Grant Media Converter superuser access in Magisk / KernelSU.
3. Select a detected video and quality level.
4. Tap **合併選取的影片**.
5. Share the MP4 immediately or use **另存檔案** to export it.

The default root scanner targets:

`/storage/emulated/0/Android/data/com.example.piliplus/files/download/`

Expected layout:

```text
<download>/<video_id>/c_<cid>/<quality_id>/
    video.m4s
    audio.m4s
```

The scanner pairs files within each quality directory. It uses root only to list and copy the selected M4S files into the app's private files directory. FFmpeg then remuxes them with stream copy; it does not re-encode audio or video.

## Other import options

- Android Storage Access Framework folder picker (only for folders Android allows the app to access).
- Manual video/audio file pickers.
- Android Sharesheet for shared media files.

## Output

Converted MP4 files are kept in the app's private `files/converted/` directory so they survive normal app restarts. Use Share for one-time sharing or Save As to export a copy to a public folder.

## Build

Requires JDK 17 and Android SDK 36.

```bash
gradle assembleDebug
```

The debug APK is produced at `app/build/outputs/apk/debug/app-debug.apk`.

## FFmpeg

Uses `dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.9`, a community-maintained FFmpegKit-compatible Android package. The conversion command uses `-c copy` to remux without re-encoding.

## Current limitations

- The root scanner currently uses the fixed PiliPlus package path above.
- Metadata parsing, cover thumbnails, batch conversion, conversion cancellation, and a conversion history UI are not implemented yet.
- Some M4S variants may need container-specific preprocessing. The app currently passes the source streams directly to FFmpeg and reports its diagnostic log if remuxing fails.
