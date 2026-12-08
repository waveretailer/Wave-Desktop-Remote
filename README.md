# WaveRetailer Remote

Remote view and control of every Android signage screen from inside WaveRetailer. It works like
TeamViewer, but it's Wave's own, is white-label, and needs no port-forwarding at the store.

## Download

Latest Android app (always the newest build):

**https://github.com/waveretailer/Wave-Desktop-Remote/releases/latest/download/WaveRetailer-Remote.apk**

Every push to `android/` builds a new APK automatically (`.github/workflows/build-apk.yml`) and publishes it
as a GitHub release tagged `remote-v1.0.<build>`. Add the repository secrets `KEYSTORE_BASE64`,
`KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` (the same ones used by Kiosk-Player) so every
build is signed with the same key and installs over the previous version.

```
 ┌──────────────── Store network (NAT / firewall) ───────────────┐
 │  Android screen                                               │
 │  ┌──────────────────────────────┐                             │
 │  │ WaveRetailer Kiosk Player    │  ← what's on the panel      │
 │  │ WaveRetailer Remote (this)   │                             │
 │  │  • RemoteAgentService        │──wss (outbound only)──┐     │
 │  │  • ScreenStreamer (WebRTC)   │══ video (SRTP) ══╗    │     │
 │  │  • RemoteInputService (a11y) │◀═ input (DTLS) ══╣    │     │
 │  └──────────────────────────────┘                  ║    │     │
 └────────────────────────────────────────────────────║────│─────┘
                                                      ║    ▼
                          coturn (only if P2P fails)  ║  Relay server (Node)
                                                      ║   • enrolment / pairing codes
                                                      ║   • signalling (SDP/ICE)
                                                      ║   • TURN credentials, audit log
                                                      ║    ▲
                                          ┌───────────╨────┴────────────┐
                                          │ WaveRetailer web app         │
                                          │  wave-remote-viewer.js       │
                                          └──────────────────────────────┘
```

## Contents

| Folder | What it is |
|---|---|
| `android/` | Kotlin app (min Android 8, target 14). Built automatically by GitHub Actions → `WaveRetailer-Remote.apk`. |
| `server/` | Node 18+ relay: REST + WebSocket signalling, TURN credential issuer, audit log. |
| `server/turnserver.conf` | coturn config for stores whose networks block direct UDP. |
| `viewer/` | Dependency-free JS viewer to embed in WaveRetailer → Screens, plus a test page. |

## How a session works

1. The screen holds one outbound `wss://…/ws/device` connection, authenticated with its device token.
2. An operator clicks **Remote** on a screen in WaveRetailer. The viewer opens `/ws/operator` and authenticates with a short-lived JWT from the WaveRetailer backend.
3. The relay checks the tenant and sends `session-start` to the screen. The screen creates a WebRTC **offer** with its screen track plus an `input` data channel.
4. The browser answers and ICE connects, directly when possible and through TURN otherwise. Video and input then flow peer-to-peer, encrypted with DTLS-SRTP. The relay only passes signalling.
5. Clicks become normalised `tap`, `longpress` and `swipe` commands. The screen injects them through its AccessibilityService.
6. Every pairing, connection, session start/end (with operator and duration) and revocation goes to `audit.log`.

## Input protocol (data channel, JSON)

```
{"t":"tap","x":0.5,"y":0.5}                         x,y = 0..1 of the physical panel
{"t":"longpress","x":0.5,"y":0.5}
{"t":"swipe","x1":.5,"y1":.8,"x2":.5,"y2":.2,"ms":300}
{"t":"global","a":"back|home|recents|notifications|quicksettings|power"}
{"t":"text","v":"hello"}     {"t":"key","k":"enter|backspace|clear"}
screen → viewer: {"t":"hello","width":1920,"height":1080,"model":"…"}
```

## Android: the two platform limits and how this design handles them

**1. Screen capture needs consent (MediaProjection).** Android shows a "Start now" dialog, and on
Android 14+ each consent token works only once. The agent takes consent **once per boot** and
keeps the capture for the service's whole lifetime. When nobody is watching it idles at 320 px and 1 fps,
and it goes to full quality when an operator connects. Nobody is at the screen after a reboot, so:
- **Preferred:** at provisioning run `adb shell appops set com.wavemedia.remote PROJECT_MEDIA allow`. On most builds the dialog then approves itself.
- **Fallback:** `ConsentAutoAccept` presses "Start now" (and "Entire screen" on Android 14). It only runs for 15 seconds after the app's own request and only inside SystemUI. Add the label translations used on your fleet's locales.

**2. Input injection.** A normal app can only tap other apps through an **AccessibilityService**.
That works on any Android 8+ device without root. If Wave ships its own players **rooted or
system-signed** with the OEM platform key, `ShellInputFallback` adds hardware keys such as volume,
power and D-pad for Android TV boxes.

## Provisioning a screen (once, ~2 min, adb or MDM)

```bash
adb install WaveRetailer-Remote.apk
adb shell appops set com.wavemedia.remote PROJECT_MEDIA allow
adb shell appops set com.wavemedia.remote SYSTEM_ALERT_WINDOW allow        # auto-start after reboot
adb shell settings put secure enabled_accessibility_services com.wavemedia.remote/.input.RemoteInputService
adb shell settings put secure accessibility_enabled 1
adb shell dumpsys deviceidle whitelist +com.wavemedia.remote
adb shell am start -n com.wavemedia.remote/.ui.SetupActivity               # enter pairing code
```
If `enabled_accessibility_services` already lists other services (e.g. the Kiosk Player), append
to that list with a `:` separator instead of overwriting it.

## Running the relay

```bash
cd server && npm install
cp .env.example .env     # set OPERATOR_JWT_SECRET, TURN_SECRET, TURN_HOST
export $(cat .env | xargs) && npm start
OPERATOR_JWT_SECRET=… node src/make-operator-token.js "Ben" wave-ie   # dev token for viewer/index.html
```
Put it behind TLS (nginx or an AWS ALB, with WebSocket idle timeout ≥ 120 s). Run coturn on a
separate small EC2 instance with a public IP. Devices refuse plain `ws://` in release builds.

## WaveRetailer integration (backend work needed)

1. `GET /api/remote-token` returns an HS256 JWT `{sub, name, tenantId, scope:["remote"]}` that expires in about 10 minutes, and only for users with a "Remote access" role. This keeps it white-label safe: agencies only see their own tenant's screens.
2. Add a **Pair remote access** button on each screen that calls `POST /api/pairing-codes {screenId, screenName}` and shows the 6-digit code.
3. Add a **Remote** button that opens `WaveRemoteViewer` with that screen's `deviceId`.
4. Optional: show online status and capture/input health from `GET /api/devices`.
5. Swap `server/src/store.js` (JSON file) for the WaveRetailer database.

## Security and GDPR notes

- Streams only what's on the panel. It has no access to the Wave AI Camera or the microphone.
- Device tokens are 256-bit, stored encrypted on the device (Android Keystore) and only as SHA-256 hashes on the server. Revoking a screen in WaveRetailer disconnects it immediately (close code 4001), and the device then wipes its credentials.
- Pairing codes are single-use, expire after 15 minutes and are rate-limited per IP.
- Tenant isolation is enforced on every connect, list and revoke.
- A persistent notification on the screen names the operator during a session.
- The audit log records who connected to which screen, when, and for how long.

## Next steps
- Merge into the `waveretailer/Kiosk-Player` repo as a module so stores install one APK.
- Add a production database, metrics, and horizontal scaling (sticky sessions or Redis pub/sub between relay instances).
- Optional extras: file push (APK/media) over the data channel, remote logcat, screenshot capture, reboot command.
