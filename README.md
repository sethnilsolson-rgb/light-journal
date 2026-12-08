# Journal for Light Phone III

A private voice + written journal, guided breathing & meditation timer, and multi-device synced notebook crafted for the Light Phone III (`com.setholson.journal`, v1.9.0) using the official Light SDK.

## What It Can Do
- **Voice & Written Entries** — Launch a voice memo or written entry in one tap from the clean LightOS home screen. Add titles, photos, `#tags`, favorites (`★`), and optional writing prompts when you don't know what to write.
- **Voice Memos & Transcription** — Record and play back audio memos inside any journal entry (`detached-audio`) with on-device transcription support.
- **On This Day Memories** — Automatically surfaces past entries from the same calendar day in previous years.
- **Meditate & Guided Breathing** — Start immediately with 1-tap breathing + stillness presets (`Box + 5m`, `4-7-8 + 5m`, `5-5 + 10m`, `Box + 15m`), or dial in any custom stillness duration (`−5m / −1m / +1m / +5m` and quick chips from `0m` to `30m`) with haptic pacing and gentle chimes.
- **3 Ways to Sync, Write on a Computer & Back Up**
  - **2-Way GitHub Cloud Sync:** Privately sync Markdown entries over Wi-Fi or cellular and write/edit from any laptop or desktop browser using [Light Web Editor](https://github.com/sethnilsolson-rgb/light-web-editor).
  - **Live Wi-Fi Browser Editor:** Start a local server on your phone to write and edit entries live from a browser on the same Wi-Fi network, or download/restore a complete `.zip` backup (entries, photos, and voice memos).
  - **USB Dashboard Import, Backup & 1-Tap Repair (`tool-manager-provider`):** Plug in via USB to drop either a `.zip` backup or an unzipped backup folder (entries, photos, and voice memos) into Import without duplicates or broken voice memo links, export a full backup `.zip`, or run **Clean Up & Repair Journal** in one tap (from the phone, Light Dashboard, or Wi-Fi browser).

## Privacy & Permissions
Your journal stays under your control — local-first on your phone, with sync and backups only going to the private repo or computer you explicitly configure.
- `RECORD_AUDIO` & `detached-audio` — Voice memo recording and playback.
- `READ_MEDIA_IMAGES` — Attaching photos to journal entries.
- `VIBRATE`, `POST_NOTIFICATIONS`, `WAKE_LOCK` — Meditation timer cues and completion alerts.
- `INTERNET`, `ACCESS_NETWORK_STATE` — Optional GitHub Cloud Sync and local Wi-Fi browser server.

## Building & Testing
```bash
./gradlew -DlightSdk.toolOnly=true :tool:lightSdkValidateDependencies :tool:testDebugUnitTest :tool:lintRelease :tool:assembleRelease
```

## Support
If this tool is helpful to you, you can support ongoing development on [Ko-fi](https://ko-fi.com/seth205189).
