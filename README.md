# ClipSync

Personal clipboard sync between an **Android phone** and a **Mac**. Text only, end-to-end encrypted
(AES-256-GCM, key shared by QR code, the relay only ever sees ciphertext). Sideloaded, not on Play.

```
protocol/   PROTOCOL.md and vectors.json (crypto test vectors checked by Android, Mac and relay tests)
relay/      Cloudflare Worker + Durable Object (free plan). Holds a clip until the receiver acks it.
android/    Kotlin + Jetpack Compose app, glass UI, clipboard watcher service, Quick Settings tile
mac/        Swift menu bar app (SwiftPM). ./build-app.sh makes ClipSync.app
```

How it works: each device encrypts a copied text and posts it to the relay. The other device receives it
(the Mac over a WebSocket; the phone over a WebSocket while auto mode runs, or by fetching when you open the
app or tap the tile), decrypts it, puts it on its clipboard, and confirms. The relay then deletes it. Clips
nobody collects are deleted after 3 days. There is no Firebase and no push service.

---

## What you need

| Item | Notes |
| --- | --- |
| A GitHub account | Hosts the code and builds the Android app (free). Fork or copy this repo, keep it **private**. |
| A Cloudflare account | Free plan is enough. Hosts the relay. |
| A Mac | macOS 13 or newer. Xcode or the Command Line Tools (`xcode-select --install`). |
| An Android phone | Android 8 or newer. Android 13+ recommended (hides the notification row). Google Play services (for the QR scanner). |
| A USB cable | Once, to grant two permissions for auto mode. |

## Setup (about 30 minutes, once)

### 1. Put the code in your own GitHub repo
Create a **private** repository and push this code to its default branch. Workflows run on `master`; if your
default branch is `main`, change `branches: [master]` in `.github/workflows/*.yml` and `refs/heads/master` in
`relay.yml`.

### 2. Deploy the relay (Cloudflare)
1. Sign up at <https://dash.cloudflare.com/sign-up>. In the sidebar open **Compute → Workers & Pages**.
   If asked, choose a `workers.dev` subdomain (for example `alice`). Do **not** click Create application;
   the workflow creates the Worker.
2. **Account ID:** copy the 32-character string right after `dash.cloudflare.com/` in the address bar.
3. **API token:** profile icon → **My Profile → API Tokens → Create Token → Use template next to
   "Edit Cloudflare Workers"** → pick your account → **Continue to summary → Create Token**. Copy it now;
   it is shown once. Leave IP filtering and expiry empty.
4. In your GitHub repo: **Settings → Secrets and variables → Actions → New repository secret**:
   - `CLOUDFLARE_API_TOKEN` = the token
   - `CLOUDFLARE_ACCOUNT_ID` = the Account ID
5. **Actions → Relay → Run workflow.** When it finishes, the deploy step's log shows your relay address,
   `https://clipsync-relay.<your-subdomain>.workers.dev`. Write it down.

### 3. Build the Android app (GitHub Actions)
The app is signed with one fixed key so every build installs over the previous one.

1. Make a release keystore once (needs a JDK; any computer, or a GitHub Codespace):
   ```bash
   keytool -genkeypair -keystore clipsync-release.jks -storetype PKCS12 -alias clipsync \
     -keyalg RSA -keysize 4096 -validity 36500
   base64 -w0 clipsync-release.jks > keystore.b64      # on macOS: base64 -i clipsync-release.jks | tr -d '\n' > keystore.b64
   ```
   Keep `clipsync-release.jks` and its password safe. **Never commit them** (`*.jks` is git-ignored).
2. Add four more Actions secrets:
   - `KEYSTORE_B64` = contents of `keystore.b64`
   - `KEYSTORE_PASSWORD` = the keystore password
   - `KEY_PASSWORD` = the key password (same as above if you pressed Enter at the prompt)
   - `KEY_ALIAS` = `clipsync`
3. **Actions → Android APK → Run workflow** (it also runs on every push to `android/**`).
4. Download the APK from the **Releases → android-latest** page (you must be signed in to GitHub), or from
   the run's artifacts, onto the phone and install it. Allow "install unknown apps" for the browser or
   Files app when prompted.

Without the keystore secrets the workflow still builds, but with the debug key (it warns). Such a build will
not install over a properly signed one. Add the secrets first.

### 4. Build the Mac app
```bash
git clone <your repo> && cd <repo>/mac
./build-app.sh          # needs Xcode or the Command Line Tools; takes a minute or two
open ClipSync.app
```
A clipboard icon appears in the menu bar (no Dock icon). If macOS blocks it, right-click `ClipSync.app` in
Finder → Open. The app is signed ad hoc, so macOS may ask for Keychain access again after each rebuild; allow it.

No Xcode? Run **Actions → Mac helper (manual) → Run workflow** and download the zip artifact.

### 5. Pair
1. Menu bar icon → **Relay address…** → paste your relay address → Save.
   (If pasting fails on an old build: `defaults write app.clipsync.mac relay "https://…workers.dev"`, then
   quit and reopen the app.)
2. Menu bar icon → **Pair phone…**. A QR code appears for two minutes.
3. On the phone: open ClipSync → **Scan QR code** → scan it. The Clips tab shows **Paired**, the Mac menu
   shows **Connected**.

Pairing again at any time rotates all keys and replaces the phone.

### 6. Turn on auto mode on the phone (one time)
Without this step ClipSync still works, but you must tap **Sync now** or the Quick Settings tile to send a
phone copy. Android only lets the focused app read the clipboard; auto mode gets around that with a
1-pixel overlay and a log watcher, which need two permissions that only `adb` can grant.

1. **On the Mac** install Google's platform-tools (about 17 MB, no Android Studio): `brew install android-platform-tools`
2. **On the phone** open Settings → About phone → tap **Build number** 7 times. Then Settings → System →
   Developer options → turn on **USB debugging** (on Xiaomi/Oppo/Vivo also **USB debugging (Security settings)**).
3. Connect the phone by USB, set the USB mode to **File transfer**, run `adb devices`, and tap **Allow** on the
   phone's prompt (tick "Always allow"). The device must show as `device`, not `unauthorized`.
4. Grant the permissions:
   ```bash
   adb shell pm grant app.clipsync android.permission.READ_LOGS
   adb shell appops set app.clipsync SYSTEM_ALERT_WINDOW allow
   ```
5. **Force-stop** ClipSync (Settings → Apps → ClipSync → Force stop) and reopen it.
6. In the app, **Setup** tab: all three checks should be green. Tap **Battery** and allow the battery
   optimization exemption. On Xiaomi, Oppo, Vivo, Samsung and similar, also allow **autostart** for ClipSync.
7. **Settings** tab → turn on **Auto mode**. Android 13+ asks "Allow access to logs?"; tap **Allow one-time access**.
   This is essential: auto mode learns about copies from the system log, so if the prompt is dismissed or times out,
   nothing is detected. The Clips tab then shows **Needs log access** with a **Fix** button that asks again.
8. Optional: add the **Clip sync** tile (swipe down twice → pencil → drag it in). One tap sends the clipboard and
   fetches anything waiting.

You can unplug the phone. The permissions stay until you uninstall the app.

---

## Using it

| You do | What happens |
| --- | --- |
| Copy text on the phone (auto mode on) | It appears on the Mac clipboard within a second or two. Paste it, or find it in your clipboard-history app. |
| Copy text on the Mac | With **Send Mac copies automatically** on, it reaches the phone clipboard within a second or two. Otherwise choose **Send clipboard to phone** in the menu. |
| Phone, auto mode off | Tap the Quick Settings tile, or open the app (it reads the clipboard when it comes to the front), or tap **Sync now**. |
| Mac or phone offline | The clip waits on the relay (max 3 days) and arrives on reconnect. |

Menu bar items: connection status, last five clips, Pair phone, Send clipboard to phone, **Send Mac copies
automatically** (off by default), **Launch at login** (off by default), Relay address, Unpair, **Quit**
(really quits; nothing relaunches it).

Android 13+ shows ClipSync under **Active apps** in Quick Settings with a Stop button. Stopping it ends auto
mode until you reopen the app (or up to 15 minutes later, when a watchdog restarts it).

Things that are deliberately not synced: clips marked sensitive (password managers) on the phone, concealed
pasteboard items on the Mac, anything over 64 KB, anything that is not text. Clips copied by ClipSync itself
are marked and never sent back.

### After a phone reboot
Unlock the phone. Android 13+ requires a new approval for log access each time the watcher starts, and only shows that prompt
for an app that is on screen. So a few seconds after the unlock ClipSync brings up Android's prompt by itself: tap
**Allow one-time access**. The same happens if Android ever stops the watcher. If you dismiss it, ClipSync does not ask again
by itself for six hours; open the app or tap **Fix** to do it sooner. The `adb` permissions, pairing and Auto mode setting
all survive reboots.

### Updating
Push to the default branch; the Android workflow builds a new signed APK. Install it over the old one (settings
and pairing are kept). For the Mac app, pull and run `./build-app.sh` again, then quit and reopen the app.

---

## Troubleshooting

| Problem | Fix |
| --- | --- |
| **Mac: "Set the relay address first"** | Save the relay address (menu → Relay address…) before Pair phone. |
| **Phone: "relay refused this code"** | The code expired (2 minutes) or the relay address differs. Make a new code. |
| **Scan QR code closes the app** | Use a build from the current repo (older builds had a code-shrinking bug). |
| **`adb: device unauthorized`** | Unlock the phone, tap Allow on the USB-debugging prompt. Still nothing: `adb kill-server`, Developer options → *Revoke USB debugging authorizations*, replug. Try File transfer mode and another cable. |
| **Setup checks stay red** | Re-run both `adb` commands, then force-stop and reopen the app. On Xiaomi etc. enable *USB debugging (Security settings)*. |
| **Phone copies don't reach the Mac, but Sync now works** | Most often Android's log-access prompt was missed. If the Clips tab shows **Needs log access**, tap **Fix** and choose *Allow one-time access*. Otherwise see the log check below. |
| **Mac copies don't reach the phone until I open the app** | Auto mode (the live connection) is off or the watcher was stopped. Open the app; check **Active apps**. |
| **Works for a while, then stops** | Battery optimization or autostart is limiting the app. Redo the battery exemption and allow autostart for ClipSync. |
| **Mac asks to allow pasting (macOS 15.4+)** | Only for *Send Mac copies automatically*: System Settings → Privacy & Security → Paste from Other Apps → ClipSync → Allow. |
| **Relay workflow fails at deploy** | Check the two Cloudflare secrets and that the token used the "Edit Cloudflare Workers" template. |

**Watcher log check** (phone connected by USB):
```bash
adb logcat -c
adb logcat -s ClipSync
```
Copy some text on the phone and wait 3 seconds. A healthy run prints:
```
watcher started; READ_LOGS=true overlay=true
relay socket open
log reader started
log reader is receiving system lines
clipboard event, will try to read
clip read, N chars
queued -> true
```
No `log reader is receiving system lines` (and `log reader check: working=false`) means Android has not approved
log access (use **Fix** in the app). `READ_LOGS=false` or `overlay=false` means the `adb` grants are missing. `overlay never got focus` means the
phone's Android skin blocks the overlay trick (open an issue with the phone model and Android version).
For crashes: `adb logcat -d | grep -B2 -A25 "FATAL EXCEPTION"`.

---

## Security notes
* Clips are encrypted on the sending device and decrypted only on the receiving one. The relay stores
  ciphertext, device-token hashes and timing, never text or keys. Keys live in Android Keystore and the macOS Keychain.
* The phone keeps a local history of the last 50 clips in plain text in the app's private storage (shown on the Clips tab). Unpair wipes it.
* Anyone who scans a pairing QR code within its 2-minute window can pair as your phone. Show it only to yourself.
* Treat the release keystore and the Cloudflare token as secrets. If either leaks, rotate it (new token; for the
  keystore, make a new one, which means uninstalling and reinstalling the app once).
* Auto mode uses a protected log permission and a draw-over-apps overlay. That is why the app is sideloaded and
  not suitable for the Play Store.

## Development
* `cd relay && npm ci && npm test` (integration tests against a local Worker)
* `cd android && ./gradlew testDebugUnitTest` (crypto against `protocol/vectors.json`); build with `./gradlew assembleRelease`
  (needs the Android SDK; the Gradle wrapper and AGP download the rest)
* `cd mac && swift test`
* Protocol and crypto format: `protocol/PROTOCOL.md`. Change it and the vectors together (`node protocol/gen-vectors.mjs`).

Inter font: SIL Open Font License (`android/INTER_LICENSE.txt`).
