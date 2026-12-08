// Dev helper: mint an operator JWT the way the WaveRetailer backend should.
//   OPERATOR_JWT_SECRET=... node src/make-operator-token.js "Ben" wave-ie
// In WaveRetailer, expose an authenticated endpoint (e.g. GET /api/remote-token) that does exactly
// this for the logged-in user, with a short expiry, and only for users allowed remote access.
const jwt = require('jsonwebtoken');
const [name = 'Dev operator', tenantId = 'wave-ie'] = process.argv.slice(2);
console.log(jwt.sign(
  { sub: `user-${name.toLowerCase().replace(/\W+/g, '-')}`, name, tenantId, scope: ['remote'] },
  process.env.OPERATOR_JWT_SECRET,
  { algorithm: 'HS256', expiresIn: '10m' }
));
