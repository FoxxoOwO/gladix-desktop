Gladix Desktop 1.4.12 — smoother streaming and UI bug fixes.

## Download

`Gladix-1.4.12-windows-x64.zip` — self-contained folder with its own JVM runtime, no JDK
needed. Unzip and run `Gladix\Gladix.exe`.

`Gladix-1.4.12-linux-x64.zip` — same shape for 64-bit Linux with a GTK/OpenGL desktop
(GNOME, KDE, and anything else with a current libgtk-3). Unzip and run `Gladix/bin/Gladix`.

The macOS builds are unsigned and not notarized, so Gatekeeper refuses the first launch.
Right-click the app → Open, or run `xattr -dr com.apple.quarantine Gladix.app` once.

`Gladix-1.4.12-macos-arm64.zip` — Apple Silicon (M1 and later).
`Gladix-1.4.12-macos-x64.zip` — Intel Macs.

```
SHA-256
```

## Fixed

- **Mid-track playback stalls.**
  - Added progressive background spooling in `AudioCacheManager` so tracks download at full
    speed to a local file (even when caching is disabled), preventing pauses or brief CDN drops
    from cutting playback short.
  - Raised the audio stream `readTimeout` to 30 seconds in `DeezerTrackClient`.
  - Fixed Blowfish block alignment for small/unaligned and single-byte reads in
    `AudioStreamProvider.DecryptingInputStream`.
  - Guarded `AudioEngine` against infinite `read() == 0` loops and added automatic mid-track
    retry from the current position in `PlayerController`.
- **Playback UI & queue.**
  - Surfaced `player.error` toasts in `App`, showed a buffering spinner on the Play/Pause
    button, reset seek-bar drag state when switching tracks, and kept `onPointerScroll` up to
    date.
  - Preserved `FLOW` `refillTag` in `HomeScreen` so endless Flow restores across restarts.
  - Updated `NowPlayingScreen` Up Next to reflect `shuffleOrder` and observe live download
    status in the Info tab.
- **Browse, search & dialogs.**
  - Applied fetched `albumDetail` / `playlistDetail` metadata in `ItemScreen`, fixed Play/Pause
    toggle on active collections, made Shuffle always enable shuffle, and skipped empty
    downloads.
  - Made the Search clear button clear submitted results and saved recent chip clicks to
    `state.searchQuery`.
  - Deduplicated paginated `AllItemsScreen` entries, fixed its pagination retry button, and
    guarded `SaveToPlaylistDialog` against double-submission while adding a Cancel button when
    creating a playlist.

## Verified

- `:deezer:test` — `AudioStreamProviderTest` (3 tests, including unaligned/single-byte Blowfish
  decryption).
- `:desktop:test` — `AuditRegressionTest` (9 tests, including progressive spooling, stream
  recovery, and shuffle Up Next ordering).
- `:desktop:selfCheck` — headless checks for models, decoders, cache, and SMTC.
- `:desktop:updateProbe` — the PowerShell swap script in three scenarios.
