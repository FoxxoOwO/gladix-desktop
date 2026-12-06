Gladix Desktop 1.4.11 — security, stability and playback fixes.

## Download

`Gladix-1.4.11-windows-x64.zip` — self-contained folder with its own JVM runtime, no JDK
needed. Unzip and run `Gladix\Gladix.exe`.

`Gladix-1.4.11-linux-x64.zip` — same shape for 64-bit Linux with a GTK/OpenGL desktop
(GNOME, KDE, and anything else with a current libgtk-3). Unzip and run `Gladix/bin/Gladix`.

The macOS builds are unsigned and not notarized, so Gatekeeper refuses the first launch.
Right-click the app → Open, or run `xattr -dr com.apple.quarantine Gladix.app` once.

`Gladix-1.4.11-macos-arm64.zip` — Apple Silicon (M1 and later).
`Gladix-1.4.11-macos-x64.zip` — Intel Macs.

```
SHA-256
```

## Security & Persistence

- **Credentials protected at rest.** Stored user session data is encrypted via Windows DPAPI
  (and restricted to owner-only permissions on POSIX), and plaintext passwords are stripped
  before saving. Existing sessions migrate automatically on startup.
- **Atomic settings and JSON writes.** Preferences and app state files are written via temp
  files and atomic moves so an interrupted write cannot corrupt saved data.
- **Strict update verification.** Update downloads now require a valid SHA-256 entry from the
  release notes, sanitize archive filenames, synchronize state transitions, and keep the
  Windows swap script until elevated execution finishes.

## Fixed

- **Stream and buffer pool safety.** Closed open HTTP streams in downloads and cache preloading,
  isolated audio cache entries by quality, discarded truncated cache files on write errors,
  and made `AudioStreamProvider` buffer pooling thread-safe and idempotent on `close()`.
- **Audio playback and queue state.** Made `AudioEngine` session tracking atomic, preserved
  pause state when seeking, wired accurate buffering status, fixed queue index tracking on
  duplicate tracks, and counted only active playing time toward scrobbles.
- **Platform integrations.** Moved Windows SMTC cover downloads off the caller thread, pinned
  JNA COM memory and added `CoUninitialize()` in `AppIdentity`, restricted `WindowChrome`
  to windows owned by the current process, and added Unix domain socket IPC plus proper
  PONG replies (`opcode 5`) for Discord Rich Presence.
- **UI and lifecycle.** Added full resource cleanup on exit, debounced settings text inputs,
  kept the download folder button visible for manual read-only installs, and cleared the queue
  on sign out.
- **Build and CI.** Unified version sourcing in `AppVersion.kt`, updated `release.yml`
  `workflow_dispatch` checkout ref, and added JUnit 5 regression tests.

## Verified

- `:deezer:test` — `AudioStreamProviderTest` (buffer pool concurrency and reuse).
- `:desktop:test` — `AuditRegressionTest` (DPAPI vault, atomic persistence, update checksums,
  quality-isolated cache, queue move with duplicates, Discord PONG).
- `:desktop:selfCheck` — headless checks for models, decoders, cache, and SMTC.
- `:desktop:updateProbe` — the PowerShell swap script in three scenarios.
