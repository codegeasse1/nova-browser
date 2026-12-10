
All notable changes to Nova Browser are listed here, newest first.

## [1.4.9] - 2026-12-10

### Added
- Built-in Nova video player: full-featured player (ExoPlayer/Media3 with HLS/DASH, quality/speed/audio/subtitle sheets, gestures, PiP, brightness/volume OSD) opened from any web video via the nova-video extension (2.0.0), with yt-dlp stream pre-extraction/probing and background downloads.

## [1.4.8] - 2026-12-09

### Fixed
- PiP pause/resume on YouTube/media: keeps the MediaSessionService alive during PiP pauses (Android 12-16 audio-focus safe), skips transient focus-loss pauses while in PiP, preserves video visibility during isolation, and re-nudges playback + explicit resume on Play tap.

### Added
- Quetta-style Developer Tools (3-dot menu -> Developer Tools): dark-themed inspector with Network waterfall/headers/payload/response/cURL, Elements DOM tree + tap-to-inspect + style/attribute editor, Console + JS REPL, Sources viewer, Application cookies/localStorage/sessionStorage info.

## [1.4.7] - 2026-12-08

### Fixed
- Fullscreen & crashes: safe toolbar layout casts, immersive/edge-to-edge flag order, Android 16+/large-screen guards, hardened Gecko display re-attach, null-safe browser fragment.
- True video-only PiP: isolates playing <video> fullscreen-on-black, hides toolbars, clamped aspect, Play/Pause action, Android 12+ auto-enter, 3-dot menu PiP item.
- Simultaneous multi-tab audio: keep-alive GeckoSessions on tab switch (0ms gap), masks visibility transitions while media plays.
- Video downloader overhaul (2.5s auto-hide kept): nova-video 1.2.6 SPA/blob handling, native direct downloads, 3-way parallel pool, foreground service, live progress in Downloads list.
## [1.4.6] - 2026-09-24

### Changed
- **Video downloader only.** The experimental Nova PiP mode has been removed, leaving the built-in video downloader as the only Nova feature added to video pages.
- **Cleaner video pages.** The old PiP button, native PiP bridge, PiP setting, and related UI have been removed.
- **Downloader updated.** The bundled video extension was bumped to ensure the updated downloader code is installed correctly.

### Notes
- This release is based on the latest successful video-downloader build from the feature branch.
- Package is `com.nova.browser`.

## [1.4.5] - 2026-09-13

### Added
- **Built-in video downloader.** A download button appears when you play a video on YouTube (and other sites supported by the bundled `yt-dlp` engine). Tap it to open the Nova download panel and save the video.
- **Live download progress.** Every item shows the percentage, downloaded / total size, current speed and estimated time remaining while it downloads.
- **Gallery-friendly downloads.** Videos are saved as MP4 (H.264 video + AAC audio) to your device's Downloads folder, so they play in your phone's stock Gallery as well as VLC/MX Player, and they also appear in the browser's Downloads list.

### Improved
- Closing the download panel (the X) no longer cancels an in-progress download — use the **Cancel** button on a row to cancel just that item.
- Downloads keep running while Nova Browser is in the background or the screen is locked.

### Notes
- Package is `com.nova.browser`. If you have an older Nova build installed, uninstall it first, then install this APK.
