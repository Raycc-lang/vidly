# Vidly — P2P Video Call

A polished 1‑to‑4 person WebRTC mesh video call app. Single Node process, no
database, no accounts. Camera/audio/chat go peer‑to‑peer; the server only
relays signaling messages.

## Stack

- **Server**: Node.js 18+, [`ws`](https://www.npmjs.com/package/ws) only
- **Frontend**: vanilla JS + CSS (single `public/index.html`)
- **Transport**: WebRTC mesh, perfect-negotiation pattern, DataChannel chat

## Install & run

```bash
npm install
PORT=3000 node server.js
```

Then open `http://localhost:3000`.

## Environment variables

| Var                           | Default                               | Notes |
|-------------------------------|---------------------------------------|-------|
| `PORT`                        | `3000`                                | HTTP + WebSocket port |
| `TURN_KEY_ID`                 | (none)                                | Cloudflare Realtime TURN key ID (minted via `/turn-credentials`) |
| `TURN_KEY_SECRET`             | (none)                                | Cloudflare Realtime TURN API token |
| `TURN_CREDENTIAL_TTL_SECONDS` | `86400`                               | Lifetime of minted TURN credentials |
| `WS_REJOIN_GRACE_MS`          | `180000`                              | Rejoin grace period keyed by `clientId` |
| `WS_PING_INTERVAL_MS`         | `25000`                               | Server WebSocket ping interval |
| `GIPHY_API_KEY`               | (none)                                | Server-side key for `/giphy` proxy. **No default**: unset returns 503 and clients show "No results". Free key from https://developers.giphy.com/dashboard/ |
| `CALL_SESSION_RETENTION_DAYS` | `30`                                  | Retention for `call-reports/sessions/*.jsonl` (`0` = keep forever) |
| `ANDROID_VERSION_CODE`        | `1`                                   | Advertised by `/version` for Android self-update |
| `ANDROID_VERSION_NAME`        | `1.0`                                 | Advertised by `/version` |
| `ANDROID_APK_URL`             | `https://voice.raycc.org/vidly-native.apk` | APK download URL advertised by `/version` |

Example:

```bash
TURN_KEY_ID='your-cf-key-id' \
TURN_KEY_SECRET='your-cf-secret' \
PORT=3000 node server.js
```

## Behind nginx

The app listens on plain HTTP and serves both the static SPA and the WebSocket
signaling endpoint on the same port. Terminate TLS at nginx and proxy HTTP +
the `/ws` WebSocket upgrade to it:

```nginx
server {
    listen 443 ssl http2;
    server_name vidly.example.com;

    # ... ssl_certificate / ssl_certificate_key ...

    location /ws {
        proxy_pass http://127.0.0.1:3000;
        proxy_http_version 1.1;
        proxy_set_header Host              $host;
        proxy_set_header X-Real-IP         $remote_addr;
        proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header Upgrade           $http_upgrade;
        proxy_set_header Connection        "upgrade";
        proxy_read_timeout 3600s;
    }

    location / {
        proxy_pass http://127.0.0.1:3000;
        proxy_http_version 1.1;
        proxy_set_header Host              $host;
        proxy_set_header X-Real-IP         $remote_addr;
        proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

## Routes

- `GET /` — landing page (create / join a room)
- `GET /room/<id>` — call page, auto-joins the room
- `GET /turn-credentials` — Cloudflare Realtime TURN ICE config passthrough: `{ iceServers: [...] }` (503 when unconfigured)
- `GET /version` — Android app version metadata (`{ versionCode, versionName, apkUrl }`)
- `GET /giphy` — GIPHY trending / search proxy (`?q=...`)
- `POST /crash` — Android crash report upload (`crash-logs/`)
- `POST /call-report` — web call telemetry snapshot / periodic session chunk (`call-reports/`)
- `GET /<file>` — static asset from `public/`
- `WS /ws` — WebSocket signaling

## Signaling protocol

Server → client:

- `{ type: "welcome", peerId }`
- `{ type: "joined", roomId, peerId, peers: [{ peerId, username }, ...], resumed }`
- `{ type: "peer-joined", peerId, username }`
- `{ type: "peer-resumed", peerId, username }`
- `{ type: "peer-left", peerId, username }`
- `{ type: "signal", from, payload }` — payload contains `description` or `candidate`
- `{ type: "signal-undeliverable", to }` — nack when target seat is gone or in grace period
- `{ type: "room-full" }`
- `{ type: "username-taken", username }`
- `{ type: "watching", roomId }` — ack for background room watcher (Android incoming-call listener)
- `{ type: "pong", ts }`

Client → server:

- `{ type: "set-username", username }`
- `{ type: "join", roomId, username, clientId, pageSessionId }`
- `{ type: "watch", roomId }` — observe `peer-joined`/`peer-left` without occupying a room seat
- `{ type: "signal", to, payload }`
- `{ type: "ping" }`
- `{ type: "leave" }`

The **joining peer** creates offers to existing peers (impolite side of perfect
negotiation); existing peers wait for the offer (polite side). This avoids
glare when several people join nearly simultaneously.

## Features

- 1‑to‑4 participant mesh video + audio
- Built-in text chat over WebRTC DataChannel (no server relay)
- Screen share with one-click revert
- Mic / camera / screen / chat / leave toolbar
- Invite link copy button
- Toast notifications for join/leave, room-full, errors
- Auto WebSocket reconnect with 1→2→4→8s exponential backoff (cap 10s)
- ICE failure recovery via `restartIce()`
- STUN servers (Google, Cloudflare, Twilio) plus optional TURN/TURNS
- Mobile-responsive layout, full-screen chat overlay on small screens
- Dark themed UI with gradients, soft shadows, fade animations

## Browser support

Chrome, Firefox, Safari (desktop and mobile). Requires HTTPS in production for
`getUserMedia`/`getDisplayMedia` (handled by your nginx TLS).
