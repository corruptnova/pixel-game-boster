# Changelog

## [Unreleased]

- Game Mode now records the original value of every system setting it changes and restores exactly that value when the session ends, including after a crash, a direct switch between games, or Shizuku being unavailable at exit.
- Fixed: auto-brightness being switched on after a session for people who use manual brightness.
- Fixed: Private DNS being switched on after a session when it was off but still had a saved hostname.
- Fixed: Smooth Display / refresh rate settings being overwritten on every game exit, even when the profile didn't lock the refresh rate.
- Fixed: Wi-Fi scanning being switched on at exit even when it was off before.
- Fixed: apps suspended for one game staying suspended after switching straight to another game.
- The refresh-rate lock now uses the panel's highest supported rate instead of always asking for 120 Hz.
- Shell commands now time out properly, so one stuck command can no longer block every later change.
- Settings Intelligence is no longer disabled while gaming. Disabling it made the phone lock and ask for your PIN, fingerprint or face as soon as Game Mode started. If an earlier version left it disabled, it is switched back on.
- The Shizuku "Grant Permission" button now shows Shizuku's error instead of silently doing nothing.

## [v1.0.0]

- Initial release
