// Injected into the reference page before any page script runs (Playwright addInitScript).
// Measures only: it does not change what the page sends or plays.
//
// - Virtual microphone: getUserMedia returns a WebAudio stream that is silent until
//   window.__ref.play(url) streams a WAV through it in real time. The exact wall time of the last
//   voiced sample (first sample of the trailing run below VOICED_DBFS) is recorded.
// - Wire: every WebSocket's URL and every inbound frame kind (0x00 handshake, 0x01 audio,
//   0x02 text, 0x07 JSON event) is timestamped; text tokens and JSON events are kept.
// - Decoded audio: messages from the Opus decoder worker (Float32Array frames) are timestamped
//   with their RMS and kept (the reply audio as produced, before the playback buffer).
// - Rendered audio: the "moshi-processor" playback worklet's output is tapped by a passive
//   AudioWorklet in the same context; every rendered frame is kept with its context frame index.
// All times are wall ms (performance.timeOrigin + performance.now()).
(() => {
  const VOICED_DBFS = -40;
  const now = () => performance.timeOrigin + performance.now();
  const R = (window.__ref = {
    events: [], wsUrls: [], text: [], json: [], decoded: [], rendered: [], renderedSr: null,
    mic: { started: null, lastVoiced: null, ended: null, url: null, sr: null },
    mark(kind, extra = {}) { R.events.push({ t: now(), kind, ...extra }); },
  });

  // Export: frames as base64 little-endian int16, metadata as plain objects.
  R.b64 = (frames) => {
    let n = 0; for (const f of frames) n += f.length;
    const out = new Int16Array(n); let o = 0;
    for (const f of frames) for (let i = 0; i < f.length; i++) out[o++] = Math.max(-32768, Math.min(32767, Math.round(f[i] * 32767)));
    const u = new Uint8Array(out.buffer); let s = "";
    for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode.apply(null, u.subarray(i, i + 0x8000));
    return btoa(s);
  };
  R.dump = () => ({
    events: R.events, wsUrls: R.wsUrls, text: R.text, json: R.json, mic: R.mic, renderedSr: R.renderedSr,
    decodedMeta: R.decoded.map(({ t, n, rms }) => ({ t, n, rms })),
    renderedMeta: R.rendered.map(({ t, f, rms, d }) => ({ t, f, n: d.length, rms })),
    decodedPcm: R.b64(R.decoded.map((x) => x.pcm)), renderedPcm: R.b64(R.rendered.map((x) => x.d)),
  });

  // ---------------- virtual microphone ----------------
  let micCtx = null, micDest = null;
  function ensureMic() {
    if (!micCtx) {
      micCtx = new AudioContext({ sampleRate: 48000 });
      micDest = micCtx.createMediaStreamDestination();
      micDest.channelCount = 1;
    }
    return micCtx;
  }
  const origGUM = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
  navigator.mediaDevices.getUserMedia = async (c) => {
    if (c && c.audio) {
      ensureMic(); await micCtx.resume();
      R.mark("gum", { constraints: JSON.stringify(c) });
      return new MediaStream([micDest.stream.getAudioTracks()[0].clone()]);
    }
    return origGUM(c);
  };
  R.armInterrupt = (url, n24, after) => { R._arm = { url, n24, after, startF: null, fired: false }; R.mark("interrupt_armed", { n24 }); };
  R.play = async (url, wait = true) => {
    ensureMic(); await micCtx.resume();
    const buf = await micCtx.decodeAudioData(await (await fetch(url)).arrayBuffer());
    const d = buf.getChannelData(0);
    const thr = Math.pow(10, VOICED_DBFS / 20);
    let last = d.length - 1; while (last > 0 && Math.abs(d[last]) < thr) last--;
    let first = 0; while (first < d.length && Math.abs(d[first]) < thr) first++;
    const src = micCtx.createBufferSource(); src.buffer = buf; src.connect(micDest);
    const startAt = micCtx.currentTime + 0.05;
    const ts = micCtx.getOutputTimestamp();
    // context time -> wall: anchor on the output timestamp pair
    const wallAt = (ct) => performance.timeOrigin + ts.performanceTime + (ct - ts.contextTime) * 1000;
    src.start(startAt);
    R.mic = { url, sr: buf.sampleRate, samples: d.length, firstVoicedIdx: first, lastVoicedIdx: last,
              started: wallAt(startAt), firstVoiced: wallAt(startAt + first / buf.sampleRate),
              lastVoiced: wallAt(startAt + (last + 1) / buf.sampleRate), ended: wallAt(startAt + d.length / buf.sampleRate) };
    R.mark("mic_play", { ...R.mic });
    const done = new Promise((ok) => { src.onended = () => { R.mark("mic_ended"); ok(R.mic); }; });
    if (!wait) { const m = R.mic; return new Promise((ok) => setTimeout(() => ok(m), Math.max(0, m.lastVoiced - (performance.timeOrigin + performance.now())) + 50)); }
    return done;
  };

  // ---------------- wire ----------------
  const WIRE_QUERY_FIELDS = [
    "text_temperature", "text_topk", "audio_temperature", "audio_topk", "pad_mult",
    "text_seed", "audio_seed", "repetition_penalty_context", "repetition_penalty",
    "voice_prompt", "hf_turn", "hf_device", "hf_epoch",
  ];
  const WIRE_SCHEMES = new Map([["http:", "ws:"], ["https:", "wss:"], ["ws:", "ws:"], ["wss:", "wss:"]]);

  function referenceQuery(params) {
    const kept = new URLSearchParams();
    for (const name of WIRE_QUERY_FIELDS) {
      const value = params.get(name) ?? "";
      if (/^[\w.-]{1,128}$/.test(value)) kept.set(name, value);
    }
    return kept.size ? `?${kept}` : "";
  }

  function referenceSocketUrl(raw) {
    try {
      const url = new URL(raw, window.location.href);
      const scheme = WIRE_SCHEMES.get(url.protocol);
      if (!scheme) return "";
      url.protocol = scheme;
      const path = url.pathname.length <= 1024 ? url.pathname : "/";
      return `${url.origin}${path}${referenceQuery(url.searchParams)}`;
    } catch {
      return "";
    }
  }

  function oncePerSocketFailure(id) {
    const seen = new Set();
    return (reason) => {
      if (seen.has(reason)) return;
      seen.add(reason);
      R.mark("ws_frame_error", { id, reason });
    };
  }

  function firstAudioPacket(t, id) {
    if (R._firstAudioPkt) return;
    R._firstAudioPkt = t;
    R.mark("first_audio_pkt", { id });
  }

  function captureStatus(status, t, reportFailure) {
    try {
      R.json.push({ t, d: JSON.parse(status) });
    } catch {
      reportFailure("invalid_json");
    }
  }

  function captureFrame(buffer, id, reportFailure) {
    const u = new Uint8Array(buffer), k = u[0], t = now();
    switch (k) {
      case 0: R.mark("handshake", { id }); break;
      case 1: firstAudioPacket(t, id); break;
      case 2: R.text.push({ t, s: new TextDecoder().decode(u.subarray(1)) }); break;
      case 7: captureStatus(new TextDecoder().decode(u.subarray(1)), t, reportFailure); break;
      default: R.mark("frame_kind", { k });
    }
  }

  function observeSocket(id, socket) {
    const reportFailure = oncePerSocketFailure(id);
    const capture = (buffer) => captureFrame(buffer, id, reportFailure);
    socket.addEventListener("message", ({ data }) => {
      if (data instanceof ArrayBuffer) capture(data);
      else if (data instanceof Blob) data.arrayBuffer().then(capture).catch(() => reportFailure("read_failed"));
    });
  }

  const OrigWS = window.WebSocket;
  window.WebSocket = class extends OrigWS {
    constructor(url, p) {
      super(url, p);
      const id = R.wsUrls.length;
      R.wsUrls.push({ id, url: referenceSocketUrl(url), t: now() });
      R.mark("ws_open_req", { id });
      this.addEventListener("open", () => R.mark("ws_open", { id }));
      this.addEventListener("close", (e) => R.mark("ws_close", { id, code: e.code }));
      observeSocket(id, this);
    }
  };

  // ---------------- decoded audio (decoder worker output) ----------------
  const OrigWorker = window.Worker;
  window.Worker = class extends OrigWorker {
    constructor(u, o) {
      super(u, o);
      this.addEventListener("message", (e) => {
        const f = e.data && e.data[0];
        if (f instanceof Float32Array && f.length > 0) {
          let s = 0; for (let i = 0; i < f.length; i++) s += f[i] * f[i];
          R.decoded.push({ t: now(), n: f.length, rms: Math.sqrt(s / f.length), pcm: f.slice(0) });
        }
      });
    }
  };

  // ---------------- rendered audio (tap on the playback worklet) ----------------
  const TAP_SRC = `class RefTap extends AudioWorkletProcessor {
    process(inputs) { const i = inputs[0] && inputs[0][0]; if (i) this.port.postMessage({ f: currentFrame, d: i.slice(0) }); return true; }
  } registerProcessor("ref-tap", RefTap);`;
  const OrigAWN = window.AudioWorkletNode;
  window.AudioWorkletNode = class extends OrigAWN {
    constructor(ctx, name, opts) {
      super(ctx, name, opts);
      if (name === "moshi-processor") {
        R.renderedSr = ctx.sampleRate; R.mark("playback_worklet", { sr: ctx.sampleRate });
        const self = this;
        ctx.audioWorklet.addModule(URL.createObjectURL(new Blob([TAP_SRC], { type: "application/javascript" }))).then(() => {
          const tap = new OrigAWN(ctx, "ref-tap", { numberOfOutputs: 0 });
          tap.port.onmessage = (m) => {
            const d = m.data.d; let s = 0; for (let i = 0; i < d.length; i++) s += d[i] * d[i];
            const ts = ctx.getOutputTimestamp();
            // wall time this frame reaches the output: anchor context time on the output timestamp
            const ct = m.data.f / ctx.sampleRate;
            const t = performance.timeOrigin + ts.performanceTime + (ct - ts.contextTime) * 1000;
            const rms = Math.sqrt(s / d.length);
            R.rendered.push({ t, f: m.data.f, rms, d });
            // interruption trigger: counted in 24 kHz samples of rendered reply audio from the
            // first loud rendered frame after arming; fires the barge-in WAV at that exact frame
            const A = R._arm;
            if (A && !A.fired) {
              if (A.startF === null && rms > 0.02 && t > A.after) { A.startF = m.data.f; A.startT = t; }
              if (A.startF !== null) {
                const n24 = Math.round((m.data.f + d.length - A.startF) * 24000 / ctx.sampleRate);
                if (n24 >= A.n24) { A.fired = true; A.firedAt = { t, f: m.data.f + d.length, n24 }; R.mark("interrupt_fire", { ...A.firedAt, startF: A.startF });
                  R.play(A.url).then((mic) => { A.mic = mic; }); }
              }
            }
          };
          self.connect(tap);
          R.mark("tap_ready");
        });
      }
    }
  };
})();
