// Signaling server for the P2P video call app.
// Serves static files from public/ and provides WebSocket signaling for WebRTC.

const http = require('http');
const https = require('https');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const zlib = require('zlib');
const { pipeline } = require('stream');
const { WebSocketServer } = require('ws');

const PORT = parseInt(process.env.PORT || '3000', 10);
// Cloudflare TURN (Calls/Realtime). Long-term key secret stays server-side;
// /turn-credentials mints short-lived creds via the rtc.live API on each request.
const TURN_KEY_ID = process.env.TURN_KEY_ID || '';
const TURN_KEY_SECRET = process.env.TURN_KEY_SECRET || '';
const TURN_CREDENTIAL_TTL_SECONDS = parseInt(process.env.TURN_CREDENTIAL_TTL_SECONDS || '86400', 10);
const TURN_API_TIMEOUT_MS = parseInt(process.env.TURN_API_TIMEOUT_MS || '8000', 10);
const ANDROID_VERSION_CODE = parseInt(process.env.ANDROID_VERSION_CODE || '1', 10);
const ANDROID_VERSION_NAME = process.env.ANDROID_VERSION_NAME || '1.0';
const ANDROID_APK_URL = process.env.ANDROID_APK_URL || 'https://voice.raycc.org/vidly-native.apk';
// GIPHY proxy — api.giphy.com is blocked on some client networks (e.g. CN),
// while the signaling server (this) can reach it. Clients fetch GIF metadata
// via /giphy instead of hitting GIPHY directly.
//
// The key comes ONLY from the systemd unit (Environment=GIPHY_API_KEY=...).
// Never put a literal here: this repo is public, and a key committed to it is
// permanently readable in the git history. Unset => /giphy returns 503 and
// both clients degrade to "No results" (the rest of the app is unaffected).
const GIPHY_API_KEY = process.env.GIPHY_API_KEY || '';
const GIPHY_LIMIT = parseInt(process.env.GIPHY_LIMIT || '20', 10);
const GIPHY_TIMEOUT_MS = parseInt(process.env.GIPHY_TIMEOUT_MS || '8000', 10);
const PUBLIC_DIR = path.join(__dirname, 'public');
const CRASH_LOGS_DIR = path.join(__dirname, 'crash-logs');
const CRASH_MAX_BYTES = 512 * 1024; // cap per report — keep the 1GB VPS safe
// Web client call-quality reports (getStats samples + lifecycle events), POST /call-report.
const CALL_REPORTS_DIR = path.join(__dirname, 'call-reports');
// While a call runs the web client also uploads what is new every minute
// (reason "periodic"). Those chunks are appended, one JSON object per line, to
// one file per page session under call-reports/sessions/, so both sides of a
// call are on record for its whole length, not just the last 10 minutes of
// whoever left or pressed "report problem". Bounded per file and by age.
const CALL_SESSIONS_DIR = path.join(CALL_REPORTS_DIR, 'sessions');
const CALL_SESSION_MAX_BYTES = 8 * 1024 * 1024; // ~10 h of one side at ~10 KB/min
const CALL_SESSION_RETENTION_DAYS = parseInt(process.env.CALL_SESSION_RETENTION_DAYS || '30', 10);
const WS_REJOIN_GRACE_MS = parseInt(process.env.WS_REJOIN_GRACE_MS || '180000', 10);
const WS_PING_INTERVAL_MS = parseInt(process.env.WS_PING_INTERVAL_MS || '25000', 10);
const WS_MAX_PAYLOAD_BYTES = 256 * 1024;
const TURN_MAX_RESPONSE_BYTES = 64 * 1024;
const GIPHY_MAX_RESPONSE_BYTES = 2 * 1024 * 1024;

// Simple in-memory per-IP fixed-window rate limiter for unauthenticated endpoints.
// Loopback requests without nginx proxy headers (local dev / test harness) bypass it.
const RATE_LIMIT_MAX_KEYS = 4096;
const rateBuckets = new Map(); // bucket -> Map<ip, { count, resetAt }>

function isLoopbackAddress(addr) {
    return addr === '127.0.0.1' || addr === '::1' || addr === '::ffff:127.0.0.1';
}

function getClientIp(req) {
    const remote = req.socket?.remoteAddress || '';
    if (isLoopbackAddress(remote)) {
        const realIp = req.headers['x-real-ip'];
        if (typeof realIp === 'string' && realIp.trim()) return realIp.trim();
        const forwarded = req.headers['x-forwarded-for'];
        if (typeof forwarded === 'string' && forwarded.trim()) {
            return forwarded.split(',')[0].trim();
        }
        return null; // Direct loopback (dev/tests) — exempt from rate limit.
    }
    return remote || 'unknown';
}

function checkRateLimit(req, res, bucket, maxRequests, windowMs) {
    const ip = getClientIp(req);
    if (!ip) return true;
    const now = Date.now();
    let map = rateBuckets.get(bucket);
    if (!map) {
        map = new Map();
        rateBuckets.set(bucket, map);
    }
    if (map.size >= RATE_LIMIT_MAX_KEYS && !map.has(ip)) {
        for (const [k, v] of map.entries()) {
            if (v.resetAt <= now) map.delete(k);
        }
        // Still full: evict oldest entry so memory stays bounded.
        if (map.size >= RATE_LIMIT_MAX_KEYS) {
            const oldestKey = map.keys().next().value;
            if (oldestKey !== undefined) map.delete(oldestKey);
        }
    }
    let entry = map.get(ip);
    if (!entry || entry.resetAt <= now) {
        entry = { count: 0, resetAt: now + windowMs };
        map.set(ip, entry);
    }
    entry.count += 1;
    if (entry.count > maxRequests) {
        const retryAfter = Math.max(1, Math.ceil((entry.resetAt - now) / 1000));
        res.writeHead(429, {
            'Content-Type': 'application/json; charset=utf-8',
            'Retry-After': String(retryAfter),
        });
        res.end(JSON.stringify({ error: 'rate_limited', retryAfter }));
        return false;
    }
    return true;
}

setInterval(() => {
    const now = Date.now();
    for (const map of rateBuckets.values()) {
        for (const [k, v] of map.entries()) {
            if (v.resetAt <= now) map.delete(k);
        }
    }
}, 5 * 60 * 1000).unref();

const MIME = {
    '.html': 'text/html; charset=utf-8',
    '.js':   'application/javascript; charset=utf-8',
    '.css':  'text/css; charset=utf-8',
    '.json': 'application/json; charset=utf-8',
    '.png':  'image/png',
    '.jpg':  'image/jpeg',
    '.jpeg': 'image/jpeg',
    '.gif':  'image/gif',
    '.svg':  'image/svg+xml',
    '.ico':  'image/x-icon',
    '.webp': 'image/webp',
    '.woff': 'font/woff',
    '.woff2':'font/woff2',
    '.ttf':  'font/ttf',
    '.map':  'application/json; charset=utf-8',
};

// MIME types worth compressing (text-based formats)
const COMPRESSIBLE = new Set(['.html', '.js', '.css', '.json', '.svg', '.map']);

function sendFile(req, res, filePath, statusCode = 200) {
    fs.stat(filePath, (err, stat) => {
        if (err || !stat.isFile()) {
            if (!res.headersSent) {
                res.writeHead(404, { 'Content-Type': 'text/plain' });
                res.end('Not found');
            }
            return;
        }
        const ext = path.extname(filePath).toLowerCase();
        const contentType = MIME[ext] || 'application/octet-stream';
        const cacheControl = ext === '.html' ? 'no-cache' : 'public, max-age=300';
        const acceptEncoding = req.headers['accept-encoding'] || '';
        const canGzip = COMPRESSIBLE.has(ext) && acceptEncoding.includes('gzip') && stat.size > 1024;

        const headers = {
            'Content-Type': contentType,
            'Cache-Control': cacheControl,
        };

        if (canGzip) {
            headers['Content-Encoding'] = 'gzip';
            headers['Vary'] = 'Accept-Encoding';
            res.writeHead(statusCode, headers);
            if (req.method === 'HEAD') { res.end(); return; }
            pipeline(fs.createReadStream(filePath), zlib.createGzip({ level: 6 }), res, () => {});
        } else {
            headers['Content-Length'] = stat.size;
            res.writeHead(statusCode, headers);
            if (req.method === 'HEAD') { res.end(); return; }
            pipeline(fs.createReadStream(filePath), res, () => {});
        }
    });
}

// Ask Cloudflare for short-lived TURN credentials and pass the full
// { iceServers: [...] } payload straight through to clients (web + Android).
// Failures return 503 so clients fall back to STUN-only.
function sendTurnCredentials(req, res) {
    if (!TURN_KEY_ID || !TURN_KEY_SECRET) {
        res.writeHead(503, { 'Content-Type': 'application/json; charset=utf-8' });
        res.end(JSON.stringify({ error: 'turn_not_configured' }));
        return;
    }
    const ttl = Number.isFinite(TURN_CREDENTIAL_TTL_SECONDS) && TURN_CREDENTIAL_TTL_SECONDS > 0
        ? TURN_CREDENTIAL_TTL_SECONDS
        : 86400;
    const body = JSON.stringify({ ttl });
    const upReq = https.request({
        hostname: 'rtc.live.cloudflare.com',
        path: `/v1/turn/keys/${TURN_KEY_ID}/credentials/generate-ice-servers`,
        method: 'POST',
        headers: {
            'Authorization': `Bearer ${TURN_KEY_SECRET}`,
            'Content-Type': 'application/json',
            'Content-Length': Buffer.byteLength(body),
        },
        timeout: TURN_API_TIMEOUT_MS,
    }, (upRes) => {
        const chunks = [];
        let bytes = 0;
        upRes.on('data', (c) => {
            bytes += c.length;
            if (bytes > TURN_MAX_RESPONSE_BYTES) {
                upReq.destroy(new Error('TURN response too large'));
                return;
            }
            chunks.push(c);
        });
        upRes.on('end', () => {
            if (res.writableEnded || res.headersSent) return;
            const respBody = Buffer.concat(chunks);
            if (upRes.statusCode < 200 || upRes.statusCode >= 300) {
                console.error(`TURN credential mint failed: ${upRes.statusCode} ${respBody.toString('utf8').slice(0, 200)}`);
                res.writeHead(502, { 'Content-Type': 'application/json; charset=utf-8' });
                res.end(JSON.stringify({ error: 'turn_upstream_error' }));
                return;
            }
            res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
            res.end(respBody);
        });
    });
    res.on('close', () => {
        if (!res.writableEnded) upReq.destroy();
    });
    upReq.on('timeout', () => upReq.destroy(new Error('TURN API timeout')));
    upReq.on('error', (err) => {
        if (res.writableEnded || res.headersSent) return;
        console.error('TURN API error:', err.message);
        res.writeHead(502, { 'Content-Type': 'application/json; charset=utf-8' });
        res.end(JSON.stringify({ error: 'turn_unreachable' }));
    });
    upReq.end(body);
}

// Proxy GIPHY trending/search. Clients behind networks that block api.giphy.com
// hit /giphy here instead. `q` empty -> trending, otherwise -> search.
function proxyGiphy(req, res) {
    if (!GIPHY_API_KEY) {
        res.writeHead(503, { 'Content-Type': 'application/json; charset=utf-8' });
        res.end(JSON.stringify({ error: 'giphy_not_configured' }));
        return;
    }
    let params;
    try {
        params = new URL(req.url, 'http://localhost').searchParams;
    } catch {
        res.writeHead(400, { 'Content-Type': 'text/plain' });
        res.end('Bad request');
        return;
    }
    const query = (params.get('q') || '').trim().slice(0, 100);
    const isSearch = query.length > 0;
    const giphyUrl = 'https://api.giphy.com/v1/gifs/' + (isSearch ? 'search' : 'trending')
        + '?api_key=' + encodeURIComponent(GIPHY_API_KEY)
        + '&limit=' + GIPHY_LIMIT
        + (isSearch ? '&q=' + encodeURIComponent(query) : '');

    const upstream = https.get(giphyUrl, { timeout: GIPHY_TIMEOUT_MS }, (upRes) => {
        // Pass GIPHY's status through; buffer with an upper cap.
        const chunks = [];
        let bytes = 0;
        upRes.on('data', (c) => {
            bytes += c.length;
            if (bytes > GIPHY_MAX_RESPONSE_BYTES) {
                upstream.destroy(new Error('GIPHY response too large'));
                return;
            }
            chunks.push(c);
        });
        upRes.on('end', () => {
            if (res.writableEnded || res.headersSent) return;
            const body = Buffer.concat(chunks);
            res.writeHead(upRes.statusCode || 502, {
                'Content-Type': upRes.headers['content-type'] || 'application/json; charset=utf-8',
                'Cache-Control': 'no-store',
            });
            res.end(body);
        });
    });
    res.on('close', () => {
        if (!res.writableEnded) upstream.destroy();
    });
    upstream.on('timeout', () => upstream.destroy(new Error('GIPHY upstream timeout')));
    upstream.on('error', (err) => {
        if (res.writableEnded || res.headersSent) return;
        console.error('GIPHY proxy error:', err.message);
        res.writeHead(502, { 'Content-Type': 'application/json; charset=utf-8' });
        res.end(JSON.stringify({ error: 'giphy_unreachable' }));
    });
}

const crashReportName = (report) => {
    const model = String(report.deviceModel || 'unknown').replace(/[^A-Za-z0-9._-]/g, '_').slice(0, 64);
    return model;
};
const callReportName = (report) => {
    const room = String(report.roomId || 'noroom').replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 32);
    const reason = String(report.reason || 'report').replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 24);
    return `${room}_${reason}`;
};

// File a periodic chunk is appended to, or null if the report is not one.
// Every part comes from the client, so each is reduced to [A-Za-z0-9_-].
const callSessionLogName = (report) => {
    if (report.reason !== 'periodic' || !report.pageSessionId) return null;
    const clean = (v, n) => String(v || '').replace(/[^A-Za-z0-9_-]/g, '_').slice(0, n);
    const start = clean(String(report.sessionStart || '').replace(/[:.]/g, '-'), 24) || 'nostart';
    return `${start}_${clean(report.roomId, 32) || 'noroom'}_${clean(report.username, 24) || 'anon'}_${clean(report.pageSessionId, 36)}.jsonl`;
};

function appendSessionChunk(res, fileName, report) {
    const file = path.join(CALL_SESSIONS_DIR, fileName);
    const fail = () => {
        res.writeHead(500, { 'Content-Type': 'text/plain' });
        res.end('Could not store report');
    };
    fs.mkdir(CALL_SESSIONS_DIR, { recursive: true }, (mkErr) => {
        if (mkErr) return fail();
        fs.stat(file, (statErr, st) => {
            if (!statErr && st.size > CALL_SESSION_MAX_BYTES) {
                res.writeHead(413, { 'Content-Type': 'text/plain' });
                res.end('Session log full');
                return;
            }
            fs.appendFile(file, JSON.stringify(report) + '\n', (writeErr) => {
                if (writeErr) return fail();
                if (statErr) console.log(`Session log started: call-reports/sessions/${fileName}`);
                res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
                res.end(JSON.stringify({ ok: true }));
            });
        });
    });
}

// Session logs older than the retention window are deleted (only files under
// call-reports/sessions/; one-off reports and crash logs are never pruned).
function pruneCallSessions() {
    if (!(CALL_SESSION_RETENTION_DAYS > 0)) return;
    const cutoff = Date.now() - CALL_SESSION_RETENTION_DAYS * 24 * 3600 * 1000;
    fs.readdir(CALL_SESSIONS_DIR, (err, names) => {
        if (err) return; // directory not created yet
        for (const name of names) {
            if (!name.endsWith('.jsonl')) continue;
            const file = path.join(CALL_SESSIONS_DIR, name);
            fs.stat(file, (statErr, st) => {
                if (statErr || st.mtimeMs >= cutoff) return;
                fs.unlink(file, (rmErr) => { if (!rmErr) console.log(`Session log expired: ${name}`); });
            });
        }
    });
}
pruneCallSessions();
setInterval(pruneCallSessions, 24 * 3600 * 1000).unref();

// Shared by /crash (Android) and /call-report (web): size-capped JSON body →
// <dir>/<timestamp>_<label>_<rand>.json, or, when appendNameOf returns a name
// for the report, one more line in call-reports/sessions/<name>.
function saveJsonReport(req, res, dir, labelOf, appendNameOf) {
    let size = 0;
    const chunks = [];
    let aborted = false;
    req.on('data', (chunk) => {
        if (aborted) return;
        size += chunk.length;
        if (size > CRASH_MAX_BYTES) {
            aborted = true;
            if (!res.headersSent) {
                res.writeHead(413, { 'Content-Type': 'text/plain' });
                res.end('Report too large');
            }
            req.destroy();
            return;
        }
        chunks.push(chunk);
    });
    req.on('aborted', () => { aborted = true; });
    req.on('end', () => {
        if (aborted) return;
        const body = Buffer.concat(chunks).toString('utf8');
        let report;
        try { report = JSON.parse(body); } catch {
            res.writeHead(400, { 'Content-Type': 'text/plain' });
            res.end('Invalid JSON');
            return;
        }
        if (!report || typeof report !== 'object' || Array.isArray(report)) {
            res.writeHead(400, { 'Content-Type': 'text/plain' });
            res.end('Invalid JSON');
            return;
        }
        const appendName = appendNameOf && appendNameOf(report);
        if (appendName) {
            appendSessionChunk(res, appendName, report);
            return;
        }
        const ts = String(report.timestamp || new Date().toISOString()).replace(/[^0-9A-Za-z-]/g, '-').slice(0, 40);
        const rand = crypto.randomBytes(3).toString('hex');
        const fileName = `${ts}_${labelOf(report)}_${rand}.json`;
        fs.mkdir(dir, { recursive: true }, (mkErr) => {
            if (mkErr) {
                if (!res.headersSent) {
                    res.writeHead(500, { 'Content-Type': 'text/plain' });
                    res.end('Could not store report');
                }
                return;
            }
            fs.writeFile(path.join(dir, fileName), JSON.stringify(report, null, 2), (writeErr) => {
                if (writeErr) {
                    if (!res.headersSent) {
                        res.writeHead(500, { 'Content-Type': 'text/plain' });
                        res.end('Could not store report');
                    }
                    return;
                }
                console.log(`Report saved: ${path.basename(dir)}/${fileName}`);
                if (!res.headersSent) {
                    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
                    res.end(JSON.stringify({ ok: true }));
                }
            });
        });
    });
    req.on('error', () => {
        aborted = true;
        if (!res.headersSent) {
            res.writeHead(400, { 'Content-Type': 'text/plain' });
            res.end('Bad request');
        }
    });
}

const server = http.createServer((req, res) => {
    try {
        // Strip query string for routing
        const urlPath = (req.url || '/').split('?')[0];

        if (urlPath === '/turn-credentials' && req.method === 'GET') {
            if (!checkRateLimit(req, res, 'turn', 30, 10 * 60 * 1000)) return;
            sendTurnCredentials(req, res);
            return;
        }

        if (urlPath === '/crash' && req.method === 'POST') {
            if (!checkRateLimit(req, res, 'crash', 20, 10 * 60 * 1000)) return;
            saveJsonReport(req, res, CRASH_LOGS_DIR, crashReportName);
            return;
        }

        if (urlPath === '/call-report' && req.method === 'POST') {
            if (!checkRateLimit(req, res, 'call-report', 60, 10 * 60 * 1000)) return;
            saveJsonReport(req, res, CALL_REPORTS_DIR, callReportName, callSessionLogName);
            return;
        }

        if (urlPath === '/version' && (req.method === 'GET' || req.method === 'HEAD')) {
            const payload = JSON.stringify({
                versionCode: ANDROID_VERSION_CODE,
                versionName: ANDROID_VERSION_NAME,
                apkUrl: ANDROID_APK_URL,
            });
            res.writeHead(200, {
                'Content-Type': 'application/json; charset=utf-8',
                'Cache-Control': 'no-cache',
                'Content-Length': Buffer.byteLength(payload),
            });
            res.end(req.method === 'HEAD' ? undefined : payload);
            return;
        }

        if (urlPath === '/giphy' && req.method === 'GET') {
            if (!checkRateLimit(req, res, 'giphy', 60, 60 * 1000)) return;
            proxyGiphy(req, res);
            return;
        }

        if (req.method !== 'GET' && req.method !== 'HEAD') {
            res.writeHead(405, { 'Content-Type': 'text/plain', 'Allow': 'GET, HEAD' });
            res.end('Method not allowed');
            return;
        }

        // SPA routes — serve index.html for / and /room/<id>
        if (urlPath === '/' || urlPath.startsWith('/room/')) {
            sendFile(req, res, path.join(PUBLIC_DIR, 'index.html'));
            return;
        }

        // Static files from public/, with malformed-URI and traversal protection
        let decoded;
        try {
            decoded = decodeURIComponent(urlPath);
        } catch {
            res.writeHead(400, { 'Content-Type': 'text/plain' });
            res.end('Bad request');
            return;
        }
        if (decoded.includes('\0') || decoded.includes('..') || decoded.includes('\\')) {
            res.writeHead(400, { 'Content-Type': 'text/plain' });
            res.end('Bad request');
            return;
        }
        const filePath = path.resolve(PUBLIC_DIR, '.' + (decoded.startsWith('/') ? decoded : '/' + decoded));
        if (!filePath.startsWith(PUBLIC_DIR + path.sep)) {
            res.writeHead(400, { 'Content-Type': 'text/plain' });
            res.end('Bad request');
            return;
        }
        sendFile(req, res, filePath);
    } catch (err) {
        console.error('HTTP handler error:', err);
        if (!res.headersSent) {
            res.writeHead(500, { 'Content-Type': 'text/plain' });
            res.end('Internal server error');
        } else if (!res.writableEnded) {
            res.end();
        }
    }
});

server.on('clientError', (err, socket) => {
    if (err.code === 'ECONNRESET' || !socket.writable) return;
    socket.end('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
});

// ─── WebSocket signaling ────────────────────────────────────────────────────
const wss = new WebSocketServer({ server, maxPayload: WS_MAX_PAYLOAD_BYTES });
const rooms = new Map(); // roomId -> Map<peerId, ws>
const watchers = new Map(); // roomId -> Set<ws>

function send(ws, msg) {
    if (ws.readyState === ws.OPEN) ws.send(JSON.stringify(msg));
}

// A seat is "live" while its occupant's departure has not been announced.
// Seats in the rejoin grace period (socket closed, peer-left already sent,
// leaveTimer pending) are kept only so the same clientId can resume them —
// they must never be offered to joiners, counted toward the cap, block a
// username, or receive relayed signals.
function isLiveSeat(ws) {
    return !!ws && !ws.leftAnnounced;
}

function leaveRoom(ws) {
    const { roomId, peerId } = ws;
    if (ws.leaveTimer) {
        clearTimeout(ws.leaveTimer);
        ws.leaveTimer = null;
    }
    if (roomId) {
        const room = rooms.get(roomId);
        if (room) {
            if (room.get(peerId) === ws) {
                room.delete(peerId);
                if (!ws.leftAnnounced) {
                    for (const peer of room.values()) send(peer, { type: 'peer-left', peerId, username: ws.username || null });
                    const roomWatchers = watchers.get(roomId);
                    if (roomWatchers) {
                        for (const watcher of roomWatchers) send(watcher, { type: 'peer-left', peerId, username: ws.username || null });
                    }
                }
            }
            if (room.size === 0) rooms.delete(roomId);
        }
        ws.roomId = null;
    }
    unwatchRoom(ws);
}

// Announce the peer as gone immediately, but keep it in the room map during
// the grace period so the join handler can still match by clientId.
function announcePeerLeft(ws) {
    const { roomId, peerId } = ws;
    if (!roomId || ws.leftAnnounced) return;
    const room = rooms.get(roomId);
    if (room) {
        for (const peer of room.values()) {
            if (peer !== ws) send(peer, { type: 'peer-left', peerId, username: ws.username || null });
        }
        const roomWatchers = watchers.get(roomId);
        if (roomWatchers) {
            for (const watcher of roomWatchers) send(watcher, { type: 'peer-left', peerId, username: ws.username || null });
        }
    }
    ws.leftAnnounced = true;
    ws.leftAt = Date.now();
    unwatchRoom(ws);
}

function scheduleLeaveRoom(ws) {
    if (!ws.roomId || !ws.clientId) {
        leaveRoom(ws);
        return;
    }
    announcePeerLeft(ws);
    if (ws.leaveTimer) clearTimeout(ws.leaveTimer);
    ws.leaveTimer = setTimeout(() => leaveRoom(ws), WS_REJOIN_GRACE_MS);
}

function unwatchRoom(ws) {
    const { watchingRoom } = ws;
    if (!watchingRoom) return;
    const roomWatchers = watchers.get(watchingRoom);
    if (roomWatchers) {
        roomWatchers.delete(ws);
        if (roomWatchers.size === 0) watchers.delete(watchingRoom);
    }
    ws.watchingRoom = null;
}

wss.on('connection', (ws) => {
    ws.peerId = crypto.randomUUID();
    ws.roomId = null;
    ws.watchingRoom = null;
    ws.clientId = null;
    ws.pageSessionId = null;
    ws.leftAnnounced = false;
    ws.leaveTimer = null;
    ws.isAlive = true;
    send(ws, { type: 'welcome', peerId: ws.peerId });

    ws.on('pong', () => { ws.isAlive = true; });

    ws.on('message', (raw) => {
        let msg;
        try { msg = JSON.parse(raw.toString()); } catch { return; }
        if (!msg || typeof msg !== 'object') return;
        try {
            if (msg.type === 'set-username' && typeof msg.username === 'string') {
                ws.username = msg.username.trim().slice(0, 32);
                return;
            }

            if (msg.type === 'join' && typeof msg.roomId === 'string') {
                const roomId = msg.roomId.trim().slice(0, 64);
                if (!roomId) return;
                // Leave old room if any
                leaveRoom(ws);

                const username = typeof msg.username === 'string' ? msg.username.trim().slice(0, 32) : '';
                const clientId = typeof msg.clientId === 'string' ? msg.clientId.trim().slice(0, 64) : '';
                const pageSessionId = typeof msg.pageSessionId === 'string' ? msg.pageSessionId.trim().slice(0, 64) : '';
                let room = rooms.get(roomId);
                if (!room) { room = new Map(); rooms.set(roomId, room); }

                let resumed = false;
                let hardRefresh = false;
                let peerLeftAnnounced = false;
                if (clientId) {
                    for (const peerWs of room.values()) {
                        if (peerWs.clientId === clientId) {
                            hardRefresh = !!(pageSessionId && peerWs.pageSessionId !== pageSessionId);
                            peerLeftAnnounced = !!peerWs.leftAnnounced;
                            if (peerWs.leaveTimer) {
                                clearTimeout(peerWs.leaveTimer);
                                peerWs.leaveTimer = null;
                            }
                            ws.peerId = peerWs.peerId;
                            peerWs.roomId = null;
                            peerWs.watchingRoom = null;
                            try { peerWs.close(1000, 'replaced by reconnect'); } catch {}
                            room.set(ws.peerId, ws);
                            resumed = true;
                            break;
                        }
                    }
                }

                if (!resumed) {
                    // Cap on live seats only; grace-period ghosts don't occupy one.
                    let liveCount = 0;
                    for (const [id, peerWs] of room.entries()) {
                        if (id !== ws.peerId && isLiveSeat(peerWs)) liveCount++;
                    }
                    if (liveCount >= 4) {
                        send(ws, { type: 'room-full' });
                        return;
                    }
                }

                // Capture live peers with their usernames before adding ourselves.
                // Ghost seats are excluded: the joiner would offer into a closed
                // socket and, since their peer-left was already sent, never learn
                // they are gone; they also must not hold a username.
                const existingPeers = [];
                for (const [id, peerWs] of room.entries()) {
                    if (id === ws.peerId || !isLiveSeat(peerWs)) continue;
                    existingPeers.push({ peerId: id, username: peerWs.username || null });
                }

                // Reject if username already taken in this room
                if (username && existingPeers.some(p => p.username === username)) {
                    send(ws, { type: 'username-taken', username });
                    return;
                }
                if (!resumed) {
                    // Fits by live count but grace-period ghosts fill the map:
                    // evict the oldest ghost(s) so room.size never exceeds 4.
                    // Their peer-left was already announced, so leaveRoom() sends
                    // nothing new; an evicted client that comes back simply joins
                    // fresh (peer-joined -> rebuild, decisions/001).
                    while (room.size >= 4) {
                        let oldest = null;
                        for (const peerWs of room.values()) {
                            if (isLiveSeat(peerWs)) continue;
                            if (!oldest || (peerWs.leftAt || 0) < (oldest.leftAt || 0)) oldest = peerWs;
                        }
                        if (!oldest) break;
                        leaveRoom(oldest);
                    }
                    if (!rooms.has(roomId)) rooms.set(roomId, room);
                    room.set(ws.peerId, ws);
                }
                ws.roomId = roomId;
                ws.clientId = clientId || null;
                ws.pageSessionId = pageSessionId || null;
                // Store username from join message as well (backup for set-username)
                if (username) ws.username = username;

                if (resumed) {
                    for (const { peerId } of existingPeers) {
                        const peerWs = room.get(peerId);
                        if (!peerWs) continue;
                        if (hardRefresh || peerLeftAnnounced) {
                            if (!peerLeftAnnounced) send(peerWs, { type: 'peer-left', peerId: ws.peerId, username: ws.username || null });
                            send(peerWs, { type: 'peer-joined', peerId: ws.peerId, username: ws.username || null });
                        } else {
                            send(peerWs, { type: 'peer-resumed', peerId: ws.peerId, username: ws.username || null });
                        }
                    }
                }
                send(ws, { type: 'joined', roomId, peerId: ws.peerId, peers: existingPeers, resumed });
                if (!resumed) {
                    for (const { peerId } of existingPeers) {
                        const peerWs = room.get(peerId);
                        if (peerWs) send(peerWs, { type: 'peer-joined', peerId: ws.peerId, username: ws.username || null });
                    }
                }
                const roomWatchers = watchers.get(roomId);
                if (roomWatchers) {
                    for (const watcher of roomWatchers) send(watcher, {
                        type: resumed && !hardRefresh && !peerLeftAnnounced ? 'peer-resumed' : 'peer-joined',
                        peerId: ws.peerId,
                        username: ws.username || null
                    });
                }
                return;
            }

            if (msg.type === 'watch' && typeof msg.roomId === 'string') {
                const roomId = msg.roomId.trim().slice(0, 64);
                if (!roomId) return;
                leaveRoom(ws);
                unwatchRoom(ws);

                let roomWatchers = watchers.get(roomId);
                if (!roomWatchers) { roomWatchers = new Set(); watchers.set(roomId, roomWatchers); }
                roomWatchers.add(ws);
                ws.watchingRoom = roomId;

                send(ws, { type: 'watching', roomId });
                const room = rooms.get(roomId);
                if (room) {
                    for (const [peerId, peerWs] of room.entries()) {
                        if (!isLiveSeat(peerWs)) continue;
                        send(ws, { type: 'peer-joined', peerId, username: peerWs.username || null });
                    }
                }
                return;
            }

            if (msg.type === 'signal' && typeof msg.to === 'string') {
                const room = ws.roomId ? rooms.get(ws.roomId) : null;
                const target = room ? room.get(msg.to) : null;
                if (!isLiveSeat(target) || target.readyState !== target.OPEN) {
                    // Tell the sender instead of dropping silently, so it can drop
                    // the peer rather than re-offer into the void. Never buffer or
                    // queue (decisions/001): a seat that comes back is announced
                    // with peer-joined/peer-resumed and both sides rebuild.
                    send(ws, { type: 'signal-undeliverable', to: msg.to });
                    return;
                }
                send(target, { type: 'signal', from: ws.peerId, payload: msg.payload });
                return;
            }

            if (msg.type === 'ping') {
                send(ws, { type: 'pong', ts: Date.now() });
                return;
            }

            if (msg.type === 'leave') {
                leaveRoom(ws);
                return;
            }
        } catch (err) {
            console.error('WS message handler error:', err);
        }
    });

    ws.on('close', () => scheduleLeaveRoom(ws));
    ws.on('error', () => {});
});

const heartbeatTimer = setInterval(() => {
    for (const ws of wss.clients) {
        if (ws.isAlive === false) {
            try { ws.terminate(); } catch {}
            continue;
        }
        ws.isAlive = false;
        try { ws.ping(); } catch {}
    }
}, WS_PING_INTERVAL_MS);
heartbeatTimer.unref?.();

process.on('uncaughtException', (err) => {
    console.error('Uncaught exception (keeping server alive):', err);
});
process.on('unhandledRejection', (err) => {
    console.error('Unhandled rejection:', err);
});

server.on('error', (err) => {
    console.error('Server error:', err);
    if (err.code === 'EADDRINUSE' || err.code === 'EACCES') process.exit(1);
});

server.listen(PORT, () => {
    console.log(`Server listening on http://localhost:${PORT}`);
    if (TURN_KEY_ID && TURN_KEY_SECRET) console.log('TURN configured (Cloudflare)');
});
