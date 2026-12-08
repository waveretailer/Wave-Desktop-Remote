/**
 * WaveRetailer Remote – browser viewer.
 * Drop into any WaveRetailer page (no build step, no dependencies):
 *
 *   <div id="remote" style="height:80vh"></div>
 *   <script src="wave-remote-viewer.js"></script>
 *   <script>
 *     const viewer = new WaveRemoteViewer({
 *       container: document.getElementById('remote'),
 *       relayUrl: 'wss://remote.waveretailer.com',
 *       getToken: () => fetch('/api/remote-token').then(r => r.json()).then(j => j.token), // operator JWT
 *       deviceId: 'screen-0042',
 *       onStatus: (s) => console.log(s),
 *     });
 *     viewer.connect();
 *   </script>
 *
 * Mouse/touch on the video becomes taps, long-presses and swipes on the screen.
 * Mouse wheel scrolls. Typing goes into whichever field is focused on the screen.
 */
(function (global) {
  'use strict';

  const CSS = `
  .wrv{position:relative;display:flex;flex-direction:column;height:100%;background:#0b1b33;color:#fff;font:14px system-ui,sans-serif;border-radius:8px;overflow:hidden}
  .wrv-bar{display:flex;gap:6px;align-items:center;padding:8px;background:#0f2547;flex-wrap:wrap}
  .wrv-bar button{background:#0057b8;color:#fff;border:0;border-radius:6px;padding:6px 10px;cursor:pointer;font:inherit}
  .wrv-bar button:hover{background:#0a6fe0}.wrv-bar button.danger{background:#b3261e}
  .wrv-bar input{flex:1;min-width:140px;padding:6px 8px;border-radius:6px;border:1px solid #33507a;background:#081428;color:#fff}
  .wrv-status{margin-left:auto;opacity:.8;white-space:nowrap}
  .wrv-stage{flex:1;position:relative;display:flex;align-items:center;justify-content:center;min-height:0}
  .wrv-stage video{max-width:100%;max-height:100%;background:#000;touch-action:none;cursor:crosshair;outline:none}
  .wrv-ripple{position:absolute;width:24px;height:24px;margin:-12px 0 0 -12px;border-radius:50%;border:2px solid #00b4e6;pointer-events:none;animation:wrvr .4s ease-out forwards}
  @keyframes wrvr{to{transform:scale(2.2);opacity:0}}`;

  class WaveRemoteViewer {
    constructor(opts) {
      this.o = Object.assign({ onStatus: () => {} }, opts);
      this.ws = null; this.pc = null; this.dc = null; this.sessionId = null;
      this.screen = { width: 1920, height: 1080 };
      this.pendingIce = [];
      this._buildUi();
    }

    // ---------------------------------------------------------------- UI
    _buildUi() {
      if (!document.getElementById('wrv-css')) {
        const st = document.createElement('style'); st.id = 'wrv-css'; st.textContent = CSS; document.head.appendChild(st);
      }
      const root = document.createElement('div'); root.className = 'wrv';
      root.innerHTML = `
        <div class="wrv-bar">
          <button data-a="back" title="Back">◀ Back</button>
          <button data-a="home" title="Home">● Home</button>
          <button data-a="recents" title="Recent apps">▣ Recents</button>
          <button data-a="notifications" title="Notifications">▼ Notif.</button>
          <input class="wrv-text" placeholder="Type text, press Enter to send to the screen…" />
          <button data-k="backspace">⌫</button>
          <button data-fs>⛶</button>
          <button class="danger" data-end>Disconnect</button>
          <span class="wrv-status">Idle</span>
        </div>
        <div class="wrv-stage"><video autoplay playsinline muted tabindex="0"></video></div>`;
      this.o.container.innerHTML = ''; this.o.container.appendChild(root);
      this.root = root;
      this.video = root.querySelector('video');
      this.stage = root.querySelector('.wrv-stage');
      this.statusEl = root.querySelector('.wrv-status');

      root.querySelectorAll('[data-a]').forEach((b) => b.onclick = () => this.send({ t: 'global', a: b.dataset.a }));
      root.querySelector('[data-k]').onclick = () => this.send({ t: 'key', k: 'backspace' });
      root.querySelector('[data-end]').onclick = () => this.disconnect();
      root.querySelector('[data-fs]').onclick = () => root.requestFullscreen?.();
      const text = root.querySelector('.wrv-text');
      text.addEventListener('keydown', (e) => {
        if (e.key === 'Enter') {
          if (text.value) this.send({ t: 'text', v: text.value });
          else this.send({ t: 'key', k: 'enter' });
          text.value = ''; e.preventDefault();
        }
      });
      this._bindPointer();
    }

    _status(s, detail) { this.statusEl.textContent = s; this.o.onStatus({ state: s, detail }); }

    // ---------------------------------------------------------------- signalling
    async connect() {
      this._status('Connecting…');
      const token = await this.o.getToken();
      this.ws = new WebSocket(this.o.relayUrl.replace(/\/$/, '') + '/ws/operator');
      this.ws.onopen = () => this.ws.send(JSON.stringify({ type: 'auth', token }));
      this.ws.onclose = () => { if (this.sessionId) this._status('Relay disconnected'); };
      this.ws.onmessage = (e) => this._onSignal(JSON.parse(e.data));
    }

    _sig(msg) { if (this.ws?.readyState === 1) this.ws.send(JSON.stringify(msg)); }

    async _onSignal(m) {
      switch (m.type) {
        case 'auth-ok':
          this.iceServers = m.iceServers;
          this._sig({ type: 'connect', deviceId: this.o.deviceId });
          break;
        case 'session-created':
          this.sessionId = m.sessionId;
          this._status(`Waiting for ${m.screenName || m.deviceId}…`);
          break;
        case 'offer': await this._onOffer(m); break;
        case 'ice':
          if (this.pc?.remoteDescription) await this.pc.addIceCandidate(m.candidate).catch(() => {});
          else this.pendingIce.push(m.candidate);
          break;
        case 'session-warning':
          if (m.reason === 'input-disabled') this._status('View only – enable Accessibility on the screen');
          break;
        case 'session-error':
          if (m.reason === 'needs-consent') this._status('Screen is asking for capture permission – retry in a few seconds');
          else this._status('Error: ' + m.reason);
          break;
        case 'session-end': this._teardown(); this._status('Session ended' + (m.reason ? ` (${m.reason})` : '')); break;
        case 'error': this._status('Error: ' + m.error); break;
      }
    }

    async _onOffer(m) {
      this.pc = new RTCPeerConnection({ iceServers: this.iceServers });
      this.pc.ontrack = (e) => { this.video.srcObject = e.streams[0] || new MediaStream([e.track]); };
      this.pc.onicecandidate = (e) => e.candidate && this._sig({ type: 'ice', sessionId: this.sessionId, candidate: e.candidate.toJSON() });
      this.pc.onconnectionstatechange = () => {
        const s = this.pc?.connectionState;
        if (s === 'connected') { this._status('Connected'); this.video.focus(); this._reportRoute(); }
        if (s === 'failed') this._status('Connection failed (check TURN server)');
      };
      this.pc.ondatachannel = (e) => {
        this.dc = e.channel;
        this.dc.onmessage = (ev) => {
          const msg = JSON.parse(ev.data);
          if (msg.t === 'hello') this.screen = { width: msg.width, height: msg.height };
        };
      };
      await this.pc.setRemoteDescription({ type: 'offer', sdp: m.sdp });
      for (const c of this.pendingIce.splice(0)) await this.pc.addIceCandidate(c).catch(() => {});
      const answer = await this.pc.createAnswer();
      await this.pc.setLocalDescription(answer);
      this._sig({ type: 'answer', sessionId: this.sessionId, sdp: answer.sdp });
    }

    async _reportRoute() {
      // Shows whether we're direct (P2P) or relayed via TURN – useful when diagnosing slow stores.
      const stats = await this.pc.getStats();
      stats.forEach((r) => {
        if (r.type === 'candidate-pair' && r.state === 'succeeded' && r.nominated) {
          const local = stats.get(r.localCandidateId);
          this._status(`Connected (${local?.candidateType === 'relay' ? 'via TURN' : 'direct'})`);
        }
      });
    }

    send(cmd) { if (this.dc?.readyState === 'open') this.dc.send(JSON.stringify(cmd)); }

    disconnect() {
      if (this.sessionId) this._sig({ type: 'end', sessionId: this.sessionId });
      this._teardown();
      this.ws?.close();
      this._status('Disconnected');
    }

    _teardown() {
      this.dc?.close(); this.pc?.close();
      this.dc = this.pc = null; this.sessionId = null; this.video.srcObject = null;
    }

    // ---------------------------------------------------------------- input mapping
    /** Converts a client point to 0..1 panel coordinates, accounting for letterboxing. */
    _norm(clientX, clientY) {
      const r = this.video.getBoundingClientRect();
      const vw = this.video.videoWidth || this.screen.width, vh = this.video.videoHeight || this.screen.height;
      const scale = Math.min(r.width / vw, r.height / vh);
      const dw = vw * scale, dh = vh * scale;
      const ox = r.left + (r.width - dw) / 2, oy = r.top + (r.height - dh) / 2;
      const x = (clientX - ox) / dw, y = (clientY - oy) / dh;
      return (x < 0 || x > 1 || y < 0 || y > 1) ? null : { x, y };
    }

    _ripple(clientX, clientY) {
      const s = this.stage.getBoundingClientRect();
      const d = document.createElement('div'); d.className = 'wrv-ripple';
      d.style.left = (clientX - s.left) + 'px'; d.style.top = (clientY - s.top) + 'px';
      this.stage.appendChild(d); setTimeout(() => d.remove(), 450);
    }

    _bindPointer() {
      const v = this.video;
      let start = null;

      v.addEventListener('contextmenu', (e) => e.preventDefault());
      v.addEventListener('pointerdown', (e) => {
        const p = this._norm(e.clientX, e.clientY); if (!p) return;
        v.setPointerCapture(e.pointerId);
        start = { ...p, cx: e.clientX, cy: e.clientY, t: performance.now(), button: e.button };
        e.preventDefault();
      });
      v.addEventListener('pointerup', (e) => {
        if (!start) return;
        const p = this._norm(e.clientX, e.clientY) || start;
        const moved = Math.hypot(e.clientX - start.cx, e.clientY - start.cy);
        const ms = performance.now() - start.t;
        if (start.button === 2) this.send({ t: 'global', a: 'back' });              // right-click = Back
        else if (moved < 8) this.send({ t: ms > 500 ? 'longpress' : 'tap', x: p.x, y: p.y });
        else this.send({ t: 'swipe', x1: start.x, y1: start.y, x2: p.x, y2: p.y, ms: Math.max(80, Math.min(ms, 2000)) });
        this._ripple(e.clientX, e.clientY);
        start = null;
      });

      // Wheel → short swipe in the opposite direction (content follows finger)
      let wheelTimer = null, acc = 0, wheelPt = null;
      v.addEventListener('wheel', (e) => {
        e.preventDefault();
        const p = this._norm(e.clientX, e.clientY); if (!p) return;
        acc += e.deltaY; wheelPt = p;
        clearTimeout(wheelTimer);
        wheelTimer = setTimeout(() => {
          const dy = Math.max(-0.4, Math.min(0.4, acc / 1500));
          const y1 = Math.min(0.95, Math.max(0.05, wheelPt.y));
          const y2 = Math.min(0.95, Math.max(0.05, y1 - dy));
          this.send({ t: 'swipe', x1: wheelPt.x, y1, x2: wheelPt.x, y2, ms: 250 });
          acc = 0;
        }, 60);
      }, { passive: false });

      // Typing straight onto the focused video
      v.addEventListener('keydown', (e) => {
        if (e.ctrlKey || e.metaKey || e.altKey) return;
        if (e.key === 'Backspace') this.send({ t: 'key', k: 'backspace' });
        else if (e.key === 'Enter') this.send({ t: 'key', k: 'enter' });
        else if (e.key === 'Escape') this.send({ t: 'global', a: 'back' });
        else if (e.key.length === 1) this.send({ t: 'text', v: e.key });
        else return;
        e.preventDefault();
      });
    }
  }

  global.WaveRemoteViewer = WaveRemoteViewer;
})(window);
