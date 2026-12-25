AW MUSIC V5.2 - PERFORMANCE FOUNDATION

Version: 5.2.0 (versionCode 8)
Application ID: ir.alirezaweb.awmusic

Changes in this engineering pass:
- MediaStore library scan moved off the Android main/UI thread.
- Added a bounded two-worker artwork executor instead of creating an unbounded thread per artwork request.
- Increased the small artwork cache from 12 to 16 entries.
- Added safe UI-thread result delivery and executor cleanup on Activity destruction.
- Updated GitHub Actions workflow for building this project from repository root.

Important:
This is the first stabilization pass, not the completed feature roadmap. A full foreground playback service, notification/media-session controls, deeper queue/shuffle/repeat validation, RecyclerView-based library, and device testing remain to be implemented. Do not describe this build as fully tested until GitHub Actions and real-device tests pass.

Build:
Run `gradle clean assembleDebug` from this folder, or use the included GitHub Actions workflow after placing the contents of this folder at the repository root.
