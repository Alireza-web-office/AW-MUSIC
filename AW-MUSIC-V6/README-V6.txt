AW MUSIC 6.0.0 — ALIREZA WEB

This is the V6 development source package based on the supplied V5.2 project.

Included in this iteration:
- Version bumped to 6.0.0 (versionCode 9).
- Persisted shuffle, repeat and sort preferences.
- Artwork loading on a bounded worker pool with a larger in-memory LRU cache and duplicate-job suppression.
- Player screen artwork now loads asynchronously rather than reading artwork on the UI thread.
- Track metadata extraction runs on the media worker rather than the UI thread.
- RGB animations are cancelled when pages are rebuilt and when the Activity is destroyed.
- Stale MediaPlayer callbacks are ignored; playback errors release the failed player safely.
- GitHub Actions workflow builds the debug APK from the project root.

Important engineering status:
This package is a V6 development build, not a certified or fully tested release.
The current player engine is still Activity-owned MediaPlayer. Therefore uninterrupted playback after Android destroys the Activity, a full MediaSession/foreground playback service, lock-screen media controls, notification controls, and robust Bluetooth headset integration still require a dedicated follow-up implementation and real-device testing. No claim is made that all previously discussed features are complete or bug-free.

Build:
1. Put the CONTENTS of this folder at the root of your GitHub repository (including .github).
2. Open Actions and run “AW MUSIC V6 Android Build”.
3. Download artifact AW-MUSIC-V6-DEBUG-APK.

The debug APK is not a Play Protect certification. For public release, use a protected, persistent release-signing key and test the signed APK on real devices.
