# ClipSync handoff

Last updated: 24 December 2026, at commit `d97243d`.
Read this first when picking the project up. Setup and use are in `README.md`; the wire format is in `protocol/PROTOCOL.md`.

## What it is

Clipboard sync between one Android phone and one Mac. Text only, end-to-end encrypted. A Cloudflare relay holds
a clip until the other device confirms it, then deletes it.

## Status

| Part | State | Checked how |
| --- | --- | --- |
| Android | Works | The user confirmed build `38b62a1` on their phone. `d97243d` only removes unused code and passed the emulator test, but has not been confirmed on the phone. |
| Mac | Works | `d97243d` builds and passes its tests on GitHub. The user has not said which Mac build they run. |
| Relay | Live | Deployed from `f35b348`; 10 of 10 tests passed. |

Everything is on `master`. There is no open branch or pull request.

## How a phone copy reaches the Mac

1. `ClipAccessService` (accessibility service) sees the system's "Copied to clipboard" message, or a tap on Copy.
   `CopySignals` holds the rules. Samsung's System UI shows that message for every copy, in any language.
2. `ClipWatchService` adds a 1-pixel focusable window, because Android only lets the focused app read the clipboard.
3. It compares the clipboard's timestamp with the last one it handled. If it is new, it reads the text and closes the window.
4. `ClipRepo` encrypts the text, puts it in the outbox (SQLite) and uploads it. It retries by itself while offline.
5. The relay passes it to the Mac over a WebSocket. The Mac writes the clipboard and confirms.

Mac to phone: the watcher's WebSocket announces a clip, then the phone fetches it over HTTP, writes it with a marker and confirms.

Both Android services run in the `:watch` process; the screens run in the main process. They share state through SQLite only.

## Rules that must not be broken

Each of these was a real bug.

- **Never remove the reading window inside `onWindowFocusChanged`.** Android is still using it, and the process crashes.
  Post the work to the main handler first. The crash also disconnects copy detection, while Settings still shows it as on.
- **Never use WorkManager in the `:watch` process.** It is only set up in the main process and throws elsewhere.
- **Nothing may throw out of a thread or callback in the watcher.** Use `safely { }`.
- **Do not go back to reading the system log.** Android 13+ needs a new approval for each connection, only while the app is on
  screen, and repeats its last answer for a minute. That code was removed in `d97243d`.
- **"Enabled" is not "running".** `ClipAccessService.enabled()` reads the setting; `running()` says whether Android has it connected.
- **Upload in order and stop at the first failure**, so that an older clip never lands after a newer one.
- **The relay answers 400 only for malformed requests.** Clients drop the clip on 400 and retry on 5xx.
- **The Mac keeps its old keys until the relay reports `paired`.** Opening "Pair phone…" alone must not break the current pairing.
- **Answer the relay's close frame** (`onClosing` in OkHttp), or the connection looks open but is dead.

## Where things are

| File | Job |
| --- | --- |
| `android/.../ClipAccessService.kt`, `CopySignals.kt` | Notice copies |
| `android/.../ClipWatchService.kt` | Read the clipboard, live connection, retries |
| `android/.../ClipRepo.kt`, `Db.kt`, `Relay.kt` | Encrypt and queue, storage and settings, HTTP |
| `android/.../ClipApp.kt` | Remembers the last crash for the Setup tab |
| `android/.../GrabActivity.kt`, `SendActivity.kt` | Quick Settings tile; "Send to Mac" in the text menu and share sheet |
| `mac/Sources/ClipSync/Model.swift` | All Mac logic: connection, clipboard, pairing, outbox |
| `mac/Sources/ClipSync/LoginItem.swift` | Launch at login through a LaunchAgent file (SMAppService rejects rebuilt ad hoc apps) |
| `relay/src/user.ts` | All relay logic |

## Build, test and release

A push to `master` releases:

- `android/**` or `protocol/**`: unit tests, then the auto mode test on an Android 15 emulator, then the signed APK replaces the one
  on the `android-latest` release. A failed test means nothing is published. Takes about 6 minutes.
- `relay/**` or `protocol/**`: tests, then deployment to the live relay.
- Mac: nothing automatic. Run **Actions → Mac helper (manual)**, or `mac/build-app.sh` on the Mac (the Command Line Tools are enough).
  "Job was not acquired by Runner" means GitHub had no free Mac; run it again.

Local tests: `cd relay && npm ci && npm test`, `cd android && ./gradlew testDebugUnitTest`, `cd mac && swift test`.

Signing and Cloudflare credentials are GitHub Actions secrets, listed in `README.md`. The repo is public: never commit them.

`AutoModeTest` imitates the "Copied" message with an accessibility event. It does not cover Samsung's own message, so changes
to copy detection still need a try on the phone.

## If something breaks

1. Phone, **Setup** tab, **Recent activity**: shows whether a copy was noticed, read and queued, and the last crash. Never clip text.
2. "Detection stopped": switch **ClipSync copy detection** off and on under Accessibility.
3. "The two keys do not match": pair again from the Mac.
4. More detail: `adb logcat -s ClipSync`.

## Open points

- Not yet confirmed on the phone: sync after a reboot, copying while offline, and a full day in the background.
- An app that shows no "Copied" message and whose Copy button is not recognised is missed. "Send to Mac" covers it.
- The Mac keeps unsent clips in memory only, so quitting it while offline loses them. The phone's outbox survives a restart.
- `SYSTEM_ALERT_WINDOW` and the **Overlay** button remain as a second way to get focus. If the accessibility window proves enough, both can go.
- If a phone blocks the accessibility method, the next option to look at is Shizuku. It normally has to be started again after each reboot.
- The GitHub workflows use some actions that GitHub has marked as deprecated (`setup-java@v4` and others on Node 20). They still work.
