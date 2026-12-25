# ClipSync

Personal clipboard sync between an Android phone and a Mac. Text only, end-to-end encrypted
(AES-256-GCM; the relay only ever sees ciphertext). Sideloaded, not on Play.

```
protocol/   PROTOCOL.md and vectors.json (crypto test vectors checked by Android and Mac tests)
relay/      Cloudflare Worker + Durable Object (free plan). Holds a clip until the receiver acks it.
android/    Kotlin + Jetpack Compose app, glass UI (Haze), watcher service, Quick Settings tile
mac/        Swift menu bar app (SwiftPM). ./build-app.sh makes ClipSync.app
```

## One-time setup

### 1. Relay (Cloudflare)
1. Create a free Cloudflare account. Note the **Account ID** (Workers & Pages overview).
2. Create an API token from the "Edit Cloudflare Workers" template.
3. In this repo: Settings → Secrets and variables → Actions, add `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID`.
4. Push to `master` (or run the *Relay* workflow). It tests and deploys. The Worker URL is
   `https://clipsync-relay.<your-subdomain>.workers.dev` (shown in the workflow log).

### 2. Android APK (GitHub Actions)
1. Add these secrets: `KEYSTORE_B64` (base64 of the release keystore), `KEYSTORE_PASSWORD`,
   `KEY_ALIAS` (`clipsync`), and `KEY_PASSWORD`.
2. Push to `master`. The *Android APK* workflow runs the crypto tests, builds a signed APK, and
   attaches it to the **android-latest** release (also an artifact on the run).
3. Download `ClipSync.apk` on the phone and install it. Every build uses the same key, so updates install over the old one.

### 3. Mac helper
```
cd mac && ./build-app.sh && open ClipSync.app
```
(Needs Xcode or the Command Line Tools. No paid developer account: the app is signed ad hoc.)
For a disk image, run `./make-dmg.sh` to get `mac/ClipSync.dmg`, then drag ClipSync to Applications.
Or run the *Mac helper (manual)* workflow and download the zip.

Menu bar icon → **Relay address…** → paste the Worker URL → **Pair phone…** shows a QR code.

### 4. Pair and enable auto mode
1. On the phone: open ClipSync → **Scan QR code**.
2. For auto sync, run these two commands once from any computer with Google's platform-tools
   (USB debugging on), then force-stop and reopen the app. The Setup tab shows them with live checks.
   ```
   adb shell pm grant app.clipsync android.permission.READ_LOGS
   adb shell appops set app.clipsync SYSTEM_ALERT_WINDOW allow
   ```
3. Setup tab → allow battery optimization exemption. Settings tab → turn on **Auto mode**.
4. Optional: add the **Clip sync** Quick Settings tile for one-tap sync (also fetches Mac clips).

## Behavior
* Phone → Mac: automatic in auto mode, or on tile tap / app open.
* Mac → phone: clips wait on the relay (3 days max) until the phone collects them: tile tap, opening the app, or "Sync now". No push service is used.
* The relay deletes a clip once the receiver confirms it. Clips are never echoed back to the sender.
* Clips marked sensitive (password managers) are not sent from the phone; the Mac skips concealed pasteboard items.
* Mac "Send Mac copies automatically" is off by default. macOS 15.4+ may show a "paste from other apps" alert; set ClipSync to Allow in System Settings → Privacy & Security → Paste from Other Apps.
* **Quit** really quits and nothing relaunches it. **Launch at login** is off by default.

## Tests
* `cd relay && npm test` — integration tests against a local Worker.
* `cd android && ./gradlew testDebugUnitTest` — crypto vs `protocol/vectors.json`.
* `cd mac && swift test` — the same vectors in Swift.

Inter font: SIL Open Font License (`android/INTER_LICENSE.txt`).
