// Minimal persistence: devices in a JSON file, audit log as JSON lines.
// Replace with WaveRetailer's own database (screens table) in production – the interface is small.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const DATA_DIR = process.env.DATA_DIR || path.join(__dirname, '..', 'data');
fs.mkdirSync(DATA_DIR, { recursive: true });
const DEVICES_FILE = path.join(DATA_DIR, 'devices.json');
const AUDIT_FILE = path.join(DATA_DIR, 'audit.log');

let devices = {};
try { devices = JSON.parse(fs.readFileSync(DEVICES_FILE, 'utf8')); } catch { devices = {}; }

const pairingCodes = new Map(); // code -> { screenId, screenName, tenantId, expires }

function save() {
  fs.writeFileSync(DEVICES_FILE + '.tmp', JSON.stringify(devices, null, 2));
  fs.renameSync(DEVICES_FILE + '.tmp', DEVICES_FILE);
}

const sha256 = (s) => crypto.createHash('sha256').update(s).digest('hex');

module.exports = {
  /** Operator creates a code in WaveRetailer → shown on their screen → typed on the device. */
  createPairingCode({ screenId, screenName, tenantId }) {
    let code;
    do { code = crypto.randomInt(0, 1e6).toString().padStart(6, '0'); } while (pairingCodes.has(code));
    pairingCodes.set(code, { screenId, screenName, tenantId, expires: Date.now() + 15 * 60_000 });
    return code;
  },

  /** Single-use: returns the device identity + a fresh secret token (only its hash is stored). */
  redeemPairingCode(code, deviceInfo) {
    const entry = pairingCodes.get(code);
    pairingCodes.delete(code);
    if (!entry || entry.expires < Date.now()) return null;
    const deviceToken = crypto.randomBytes(32).toString('base64url');
    const deviceId = entry.screenId;
    devices[deviceId] = {
      deviceId,
      screenName: entry.screenName,
      tenantId: entry.tenantId,
      tokenHash: sha256(deviceToken),
      deviceInfo,
      enrolledAt: new Date().toISOString(),
    };
    save();
    return { deviceId, deviceToken, screenName: entry.screenName };
  },

  deviceByToken(token) {
    if (!token) return null;
    const h = sha256(token);
    return Object.values(devices).find(
      (d) => d.tokenHash.length === h.length && crypto.timingSafeEqual(Buffer.from(d.tokenHash), Buffer.from(h))
    ) || null;
  },

  getDevice: (id) => devices[id] || null,
  listDevices: (tenantId) => Object.values(devices).filter((d) => !tenantId || d.tenantId === tenantId),

  revokeDevice(id) {
    const existed = !!devices[id];
    delete devices[id];
    save();
    return existed;
  },

  audit(event) {
    fs.appendFile(AUDIT_FILE, JSON.stringify({ at: new Date().toISOString(), ...event }) + '\n', () => {});
  },
};
