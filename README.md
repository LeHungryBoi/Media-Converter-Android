# Media Converter for Android

A small Android app for combining PiliPlus DASH audio/video streams into a shareable MP4.

## Current version

- CI-generated app version: **`1.0.<GitHub Actions run number>`**
- Android `versionCode` equals the GitHub Actions run number.
- Each push publishes a versioned GitHub Release so tools like Obtainium can detect updates automatically.

## CI and versioned releases

- Every push runs the build. APKs are distributed from **Releases**, not Actions Artifacts.
- Pushes to `main` publish a new `v1.0.<run_number>` Release marked **Latest** with `Media-Converter-v1.0.<run_number>.apk`: [Latest Release](https://github.com/LeHungryBoi/Media-Converter-Android/releases/latest).
- Pushes to any other branch publish a `v1.0.<run_number>-<branch>` **Pre-release** without changing **Latest**.
- Pull requests run validation but do not publish a Release.

## Main workflow

1. Launch the app. It automatically scans using the saved scan method.
2. Browse the video feed, ordered newest first by the video folder's creation timestamp when available. When the filesystem does not expose creation time, Root mode falls back to folder modification time; SAF mode uses the folder modification time and then the media-file timestamps if needed, with parsed titles, cover thumbnails, quality, resolution, and duration. A download present in both PiliPlus and PiliNara is listed once and marked with a small duplicate icon.
3. Select a video. Both **匯出** and **分享** are immediately available in the top bar.
4. Tap **分享** to merge into RAM and open Android's share sheet, or tap **匯出** to choose a destination and merge directly into that file.

The top bar keeps Settings on the far left, the tappable RAM dashboard beside it, a text-only **匯出** action, refresh, and the prominent **分享** button on the far right. Use refresh to rescan. The scan method is configured once in **Settings**:

- **Root**: directly reads the default PiliPlus and PiliNara download paths. This is the default mode.
- **Android folder access**: select the PiliPlus or PiliNara download folder once through Android's folder picker. The persisted folder permission is reused on future launches.

The default root paths are:

`/storage/emulated/0/Android/data/com.example.piliplus/files/download/`

`/storage/emulated/0/Android/data/com.example.pilinara/files/download/`

Both apps use the same download layout. If the same relative download exists under both roots, only one copy is listed and marked with a duplicate icon.

Expected layout:

```text
<download>/<video_id>/
    entry.json
    c_<cid>/
        cover.jpg
        entry.json
        <quality_id>/
            index.json
            video.m4s
            audio.m4s        (omitted when the source has no audio track)
```

The feed parses `entry.json` and `index.json` in memory. Thumbnails are decoded into an 8 MiB in-memory bitmap cache; local covers are read into memory and remote covers are fetched directly into memory. No thumbnail image is written to a cache file.

## Import and output

- Android Storage Access Framework folder picker.
- Video and audio are taken from each parsed PiliPlus quality folder. When a download has no `audio.m4s` (the source video has no audio track), the video is still listed and merged as a silent MP4. There are no separate video/audio file pickers. The app can still accept an externally shared matched pair.
- Source `.m4s` files are streamed to FFmpeg; the app does not stage duplicate input files.
- **Share** creates a seekable RAM-backed output session with a unique `content://` URI, then opens Android's share sheet. A later share conversion gets a separate session so it cannot overwrite a result another app may still be reading.
- **Export** opens Android's Create Document picker first, then FFmpeg writes the MP4 directly to the selected SAF document URI. It does not create a full RAM output session or copy a completed RAM file afterward.
- The 128 MiB per-output cap, 256 MiB combined RAM cap, and 64 MiB large-source confirmation apply to **Share** only. Direct Export does not use those RAM output limits.
- The top-bar RAM dashboard refreshes every second. Tap it to inspect app PSS, Java heap, allocated output pages, logical output size, thumbnail bitmap cache, open readers, and sessions awaiting release.
- **Release video RAM** invalidates retained Share output sessions for new opens. A file descriptor already opened by a receiving app can finish reading; its buffer is actually reclaimed after the last open descriptor closes. A receiver that has not opened the URI yet will no longer be able to read it after manual release.
- All RAM sessions disappear if Android kills the app process. The dashboard is diagnostic, not a way to pin the app in memory.

## Signing

Release APKs are signed with the same key as VoltChime (keystore alias `upload`).

- Locally, the keystore path and passwords are read from the user-level `GRADLE_USER_HOME/gradle.properties`: `VOLTCHIME_KEYSTORE_PATH`, `VOLTCHIME_STORE_PASSWORD`, `VOLTCHIME_KEY_PASSWORD` (optional `VOLTCHIME_KEY_ALIAS`, default `upload`). Debug builds use the standard Android debug key.
- In CI, `.github/workflows/android.yml` reads the same values from repository Actions secrets: `VOLTCHIME_KEYSTORE_BASE64` (base64 of `voltchime-release.jks`), `VOLTCHIME_STORE_PASSWORD`, `VOLTCHIME_KEY_PASSWORD`, builds a signed release APK, and publishes it. Keystore and passwords are never committed.

## Build

Requires JDK 17 and Android SDK 36.

```bash
gradle assembleDebug
gradle assembleRelease
```

The debug APK is produced at `app/build/outputs/apk/debug/app-debug.apk` and the signed release APK at `app/build/outputs/apk/release/app-release.apk`.

## FFmpeg

Uses `dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.9`, a community-maintained FFmpegKit-compatible Android package. The conversion command uses `-c copy` to remux without re-encoding.

## Current limitations

- The Root scanner targets the fixed PiliPlus and PiliNara package paths above.
- Batch conversion, conversion cancellation, and a conversion history UI are not implemented yet.
- Some M4S variants have a 9-byte private prefix. When detected, the stream skips those bytes without creating a normalized copy.
