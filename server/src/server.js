// WaveRetailer Remote – relay server
//
//   Android screen ──wss /ws/device──┐                ┌──wss /ws/operator── WaveRetailer browser
//                                     └── this relay ──┘
//   (signalling only: SDP offers/answers + ICE candidates. Video/input flow peer-to-peer,
//    or through coturn when the store network blocks direct UDP.)
//
// Operators authenticate with a short-lived JWT minted by the WaveRetailer backend:
//   { sub: "user-123", name: "Ben", tenantId: "wave-ie", scope: ["remote"] }  (HS256, OPERATOR_JWT_SECRET)
// Devices authenticate with the per-screen token issued at enrolment.

const http = require('http');
const crypto = require('crypto');
const express = require('express');
const jwt = require('jsonwebtoken');
const { WebSocketServer } = require('ws');
const store = require('./store');

const PORT = Number(process.env.PORT || 8080);
const JWT_SECRET = process.env.OPERATOR_JWT_SECRET;
const TURN_SECRET = process.env.TURN_SECRET;
const TURN_HOST = process.env.TURN_HOST;
if (!JWT_SECRET) { console.error('OPERATOR_JWT_SECRET is required'); process.exit(1); }

// ---------------------------------------------------------------------------------------------
// Live connection registry
// ---------------------------------------------------------------------------------------------
const deviceSockets = new Map();   // deviceId -> ws
const deviceStatus = new Map();    // deviceId -> last status payload
const sessions = new Map();        // sessionId -> { deviceId, operatorWs, operator, startedAt }

const send = (ws, msg) => { if (ws && ws.readyState === 1) ws.send(JSON.stringify(msg)); };

function verifyOperator(token) {
  try {
    const claims = jwt.verify(token, JWT_SECRET, { algorithms: ['HS256'] });
    if (!Array.isArray(claims.scope) || !claims.scope.includes('remote')) return null;
    return claims;
  } catch { return null; }
}

function bearer(req) {
  const h = req.headers.authorization || '';
  return h.startsWith('Bearer ') ? h.slice(7) : null;
}

// coturn REST-API style ephemeral credentials (use-auth-secret / static-auth-secret)
function iceServers(identity) {
  const servers = [{ urls: ['stun:stun.l.google.com:19302'] }];
  if (TURN_SECRET && TURN_HOST) {
    const username = `${Math.floor(Date.now() / 1000) + 3600}:${identity}`;
    const credential = crypto.createHmac('sha1', TURN_SECRET).update(username).digest('base64');
    servers.push({
      urls: [`turn:${TURN_HOST}:3478?transport=udp`, `turn:${TURN_HOST}:3478?transport=tcp`, `turns:${TURN_HOST}:5349?transport=tcp`],
      username,
      credential,
    });
  }
  return servers;
}

// ---------------------------------------------------------------------------------------------
// REST API
// ---------------------------------------------------------------------------------------------
const app = express();
// Behind the local HTTPS proxy (Caddy), read the real store IP so rate limits are per store
app.set('trust proxy', 'loopback');
app.use(express.json({ limit: '32kb' }));

const requireOperator = (req, res, next) => {
  const claims = verifyOperator(bearer(req));
  if (!claims) return res.status(401).json({ error: 'unauthorised' });
  req.operator = claims;
  next();
};

app.get('/healthz', (_req, res) => res.json({ ok: true, devicesOnline: deviceSockets.size, sessions: sessions.size }));

// WaveRetailer → Screens → "Pair remote access": returns a 6-digit code to type on the screen
app.post('/api/pairing-codes', requireOperator, (req, res) => {
  const { screenId, screenName } = req.body || {};
  if (!screenId) return res.status(400).json({ error: 'screenId required' });
  const code = store.createPairingCode({ screenId: String(screenId), screenName, tenantId: req.operator.tenantId });
  store.audit({ event: 'pairing-code-created', screenId, by: req.operator.sub });
  res.json({ code: `${code.slice(0, 3)}-${code.slice(3)}`, expiresInSeconds: 900 });
});

// Called by the Android app
const enrolAttempts = new Map(); // naive per-IP rate limit against code guessing
app.post('/api/devices/enrol', (req, res) => {
  const ip = req.ip;
  const n = (enrolAttempts.get(ip) || 0) + 1;
  enrolAttempts.set(ip, n);
  setTimeout(() => enrolAttempts.set(ip, Math.max(0, (enrolAttempts.get(ip) || 1) - 1)), 10 * 60_000);
  if (n > 10) return res.status(429).json({ error: 'too many attempts' });

  const code = String(req.body?.pairingCode || '').replace(/\D/g, '');
  const result = store.redeemPairingCode(code, req.body?.device || {});
  if (!result) return res.status(400).json({ error: 'invalid or expired pairing code' });
  store.audit({ event: 'device-enrolled', deviceId: result.deviceId, ip, device: req.body?.device });
  res.json(result);
});

app.get('/api/ice-servers', (req, res) => {
  const token = bearer(req);
  const device = store.deviceByToken(token);
  const operator = device ? null : verifyOperator(token);
  if (!device && !operator) return res.status(401).json({ error: 'unauthorised' });
  res.json({ iceServers: iceServers(device ? `dev-${device.deviceId}` : `op-${operator.sub}`) });
});

// Screen list with live status, for the WaveRetailer "Screens & media" page
app.get('/api/devices', requireOperator, (req, res) => {
  res.json(store.listDevices(req.operator.tenantId).map((d) => ({
    deviceId: d.deviceId,
    screenName: d.screenName,
    online: deviceSockets.has(d.deviceId),
    status: deviceStatus.get(d.deviceId) || null,
    deviceInfo: d.deviceInfo,
    enrolledAt: d.enrolledAt,
  })));
});

app.delete('/api/devices/:id', requireOperator, (req, res) => {
  const d = store.getDevice(req.params.id);
  if (!d || d.tenantId !== req.operator.tenantId) return res.status(404).end();
  store.revokeDevice(d.deviceId);
  deviceSockets.get(d.deviceId)?.close(4001, 'revoked');
  store.audit({ event: 'device-revoked', deviceId: d.deviceId, by: req.operator.sub });
  res.status(204).end();
});

// ---------------------------------------------------------------------------------------------
// WebSockets
// ---------------------------------------------------------------------------------------------
const server = http.createServer(app);
const wssDevice = new WebSocketServer({ noServer: true, maxPayload: 256 * 1024 });
const wssOperator = new WebSocketServer({ noServer: true, maxPayload: 256 * 1024 });

server.on('upgrade', (req, socket, head) => {
  const { pathname } = new URL(req.url, 'http://x');
  if (pathname === '/ws/device') {
    const device = store.deviceByToken(bearer(req));
    if (!device) { socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n'); return socket.destroy(); }
    wssDevice.handleUpgrade(req, socket, head, (ws) => onDevice(ws, device));
  } else if (pathname === '/ws/operator') {
    // Browsers can't set headers on WebSocket – operator authenticates with its first message.
    wssOperator.handleUpgrade(req, socket, head, (ws) => onOperator(ws));
  } else {
    socket.destroy();
  }
});

function endSession(sessionId, reason) {
  const s = sessions.get(sessionId);
  if (!s) return;
  sessions.delete(sessionId);
  send(deviceSockets.get(s.deviceId), { type: 'session-end', sessionId });
  send(s.operatorWs, { type: 'session-end', sessionId, reason });
  store.audit({
    event: 'session-end', sessionId, deviceId: s.deviceId, operator: s.operator.sub,
    reason, durationSec: Math.round((Date.now() - s.startedAt) / 1000),
  });
}

function onDevice(ws, device) {
  const id = device.deviceId;
  deviceSockets.get(id)?.close(4000, 'replaced');   // a newer connection wins
  deviceSockets.set(id, ws);
  store.audit({ event: 'device-online', deviceId: id });

  ws.on('message', (raw) => {
    let msg; try { msg = JSON.parse(raw); } catch { return; }
    if (msg.type === 'status') { deviceStatus.set(id, { ...msg, at: Date.now() }); return; }
    if (msg.type === 'pong') return;
    const s = sessions.get(msg.sessionId);
    if (!s || s.deviceId !== id) return;              // devices can only talk into their own sessions
    if (['offer', 'ice', 'session-error', 'session-warning'].includes(msg.type)) send(s.operatorWs, msg);
    if (msg.type === 'session-ended' || msg.type === 'session-error') endSession(msg.sessionId, msg.reason || 'device-ended');
  });

  ws.on('close', () => {
    if (deviceSockets.get(id) === ws) deviceSockets.delete(id);
    store.audit({ event: 'device-offline', deviceId: id });
  });
}

function onOperator(ws) {
  let operator = null;
  const mySessions = new Set();
  const authTimer = setTimeout(() => ws.close(4001, 'auth timeout'), 5000);

  ws.on('message', (raw) => {
    let msg; try { msg = JSON.parse(raw); } catch { return; }

    if (!operator) {
      if (msg.type !== 'auth') return ws.close(4001, 'auth required');
      operator = verifyOperator(msg.token);
      clearTimeout(authTimer);
      if (!operator) return ws.close(4001, 'invalid token');
      return send(ws, { type: 'auth-ok', iceServers: iceServers(`op-${operator.sub}`) });
    }

    switch (msg.type) {
      case 'connect': {
        const device = store.getDevice(String(msg.deviceId));
        if (!device || device.tenantId !== operator.tenantId) return send(ws, { type: 'error', error: 'unknown screen' });
        const dws = deviceSockets.get(device.deviceId);
        if (!dws) return send(ws, { type: 'error', error: 'screen offline' });
        const sessionId = crypto.randomUUID();
        sessions.set(sessionId, { deviceId: device.deviceId, operatorWs: ws, operator, startedAt: Date.now() });
        mySessions.add(sessionId);
        send(ws, { type: 'session-created', sessionId, deviceId: device.deviceId, screenName: device.screenName });
        send(dws, { type: 'session-start', sessionId, operatorName: operator.name || operator.sub });
        store.audit({ event: 'session-start', sessionId, deviceId: device.deviceId, operator: operator.sub, operatorName: operator.name });
        break;
      }
      case 'answer':
      case 'ice': {
        const s = sessions.get(msg.sessionId);
        if (s && s.operatorWs === ws) send(deviceSockets.get(s.deviceId), msg);
        break;
      }
      case 'request-consent': {
        const d = store.getDevice(String(msg.deviceId));
        if (d && d.tenantId === operator.tenantId) send(deviceSockets.get(d.deviceId), { type: 'request-consent' });
        break;
      }
      case 'end':
        if (mySessions.has(msg.sessionId)) { mySessions.delete(msg.sessionId); endSession(msg.sessionId, 'operator-ended'); }
        break;
    }
  });

  ws.on('close', () => { clearTimeout(authTimer); mySessions.forEach((id) => endSession(id, 'operator-disconnected')); });
}

// Keep device sockets honest (detect half-open TCP through store routers)
setInterval(() => deviceSockets.forEach((ws) => send(ws, { type: 'ping' })), 30_000);

server.listen(PORT, () => console.log(`WaveRetailer Remote relay listening on :${PORT}`));
