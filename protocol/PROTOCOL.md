# ClipSync protocol v1

Text-only clipboard sync between one Android phone and one Mac. The relay is a
Cloudflare Worker with one Durable Object per user. It only ever sees ciphertext.

## Identities

* `user` – random 128-bit id (hex, 32 chars) made by the Mac at first pairing. Names the Durable Object.
* `device` – random 128-bit hex id per device. Exactly two roles exist: `mac` and `phone`.
* `token` – random 256-bit secret per device (base64url). Sent as `Authorization: Bearer <token>`.
  The relay stores only `SHA-256(token)` (hex).

Every request carries `X-User: <user>`; the WebSocket also accepts `?u=<user>`.

## Keys

The Mac makes a random 32-byte `master` key. Both sides derive, then discard it:

```
encKey = HKDF-SHA256(ikm=master, salt="clipsync-v1", info="enc", L=32)   // AES-256-GCM
fpKey  = HKDF-SHA256(ikm=master, salt="clipsync-v1", info="fp",  L=32)   // HMAC-SHA256
```

Android keeps both in Android Keystore; macOS keeps them in the Keychain
(this device only, after first unlock).

## Fingerprint

`fp = hex( HMAC-SHA256(fpKey, utf8(text))[0..16] )` (32 hex chars). Used by the relay to drop
duplicates and by each side to skip echoes. It does not reveal the text.

## Blob (encrypted clip)

```
base64url_nopad( 0x01 | nonce(12) | ciphertext | tag(16) )
```

AES-256-GCM, fresh random 12-byte nonce per clip, 128-bit tag.
Associated data (UTF-8): `clipsync1|<id>|<from>|<ts>` where `id` is the clip id, `from` the sender
device id and `ts` the sender timestamp in milliseconds (decimal).

Plaintext is the clip text in UTF-8, at most 65 536 bytes.

`protocol/vectors.json` has fixed inputs and outputs that the Android, Mac and relay tests all check.

## Pairing

1. Mac: makes `user`, `macDevice`, `macToken`, `master`, `pairToken` (random, 128-bit hex).
   Calls `POST /v1/pair/start` (below) and shows a QR code for 2 minutes:

   `clipsync://pair?u=<user>&m=<macDevice>&k=<base64url master>&t=<pairToken>&r=<relay base URL>`

2. Phone: scans, makes `phone` device id and token, derives and stores keys, calls
   `POST /v1/pair/complete`.
3. Pairing again rotates everything: new master, new phone device, pending clips deleted.

## HTTP API (JSON)

| Call | Auth | Body | Result |
| --- | --- | --- | --- |
| `POST /v1/pair/start` | none for a new user, else the Mac's token | `{device, tokenHash, pairTokenHash}` | `200 {ok:true}` |
| `POST /v1/pair/complete` | none (pair token) | `{pairToken, device, tokenHash}` | `200 {mac: <macDevice>}` or `403` |
| `POST /v1/clips` | device token | `{id, ts, fp, blob}` | `202 {dup:boolean}` |
| `GET /v1/pending` | device token | – | `200 {clips:[{id,from,ts,fp,blob}]}` oldest first |
| `POST /v1/ack` | device token | `{ids:[...]}` | `200 {deleted:n}` |
| `GET /v1/connect` | device token (Mac) | WebSocket upgrade | see below |

A clip goes to the other device only (never echoed to the sender). The relay keeps it until the
receiver acknowledges it, and deletes anything older than 3 days.

`POST /v1/clips` drops a clip with the same `fp` from the same device within 10 s (`dup:true`).
A repeated `id` is ignored.

## WebSocket (Mac)

Server to client: `{"type":"clip","id","from","ts","fp","blob"}` for each pending clip on connect
(oldest first) and for every new clip.
Client to server: `{"type":"ack","ids":[...]}`. The relay auto-answers the text `ping` with `pong`
without waking the Durable Object.

## Echo rules

* A device writes received clips to its clipboard with a marker (Android: clip description extra
  `com.clipsync.remote`; Mac: pasteboard type `com.clipsync.remote`) and ignores marked clips.
* A device also ignores a local copy whose fingerprint equals the last clip it received in the last 5 s.
* Clips marked sensitive (Android `EXTRA_IS_SENSITIVE`) are never sent.
