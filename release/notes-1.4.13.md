Gladix Desktop 1.4.13 — reliable login persistence across restarts and token rotations.

## Download

`Gladix-1.4.13-windows-x64.zip` — self-contained folder with its own JVM runtime, no JDK
needed. Unzip and run `Gladix\Gladix.exe`.

`Gladix-1.4.13-linux-x64.zip` — same shape for 64-bit Linux with a GTK/OpenGL desktop
(GNOME, KDE, and anything else with a current libgtk-3). Unzip and run `Gladix/bin/Gladix`.

The macOS builds are unsigned and not notarized, so Gatekeeper refuses the first launch.
Right-click the app → Open, or run `xattr -dr com.apple.quarantine Gladix.app` once.

`Gladix-1.4.13-macos-arm64.zip` — Apple Silicon (M1 and later).
`Gladix-1.4.13-macos-x64.zip` — Intel Macs.

```
SHA-256
```

## Fixed

- **Keep encrypted credentials for silent ARL renewal.** `DeezerClient` no longer strips
  `pass` from `user.extras` in memory or inside the DPAPI-encrypted `user.json` (and `0600`
  POSIX file), allowing `DeezerExtension` to silently renew expired ARL/SID tokens without
  forgetting the session.
- **Persist refreshed tokens to disk.** Updated `arl`, `sid`, `token`, `user_id`, and
  `license_token` values written to `DeezerSession` by the extension are now synchronized
  back to the encrypted `user.json`.
- **Recover cleanly from `LoginRequired`.** When Deezer permanently rejects stored
  credentials, `DeezerClient` clears the dead session and returns directly to `LoginScreen`
  instead of getting stuck on `LoginRequired` / `Try again`.

## Verified

- `:deezer:test` — `AudioStreamProviderTest` (3 tests).
- `:desktop:test` — `AuditRegressionTest` (10 tests, including encrypted credential
  retention, refreshed token persistence, and `LoginRequired` detection).
- `:desktop:selfCheck` — headless checks for models, decoders, cache, and SMTC.
- `:desktop:updateProbe` — the PowerShell swap script in three scenarios.
