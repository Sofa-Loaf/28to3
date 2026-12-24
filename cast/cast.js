(function () {
  const proto = window.CabinCastProtocol;
  const cfg = window.CABIN_CAST_CONFIG || {};
  const statusEl = document.getElementById("status");
  const statusText = document.getElementById("status-text");
  const stage = document.getElementById("stage");
  const canvas = document.getElementById("screen");
  const hud = document.getElementById("hud-status");
  const tap = document.getElementById("tap");
  const muteBtn = document.getElementById("mute");
  const leaveBtn = document.getElementById("leave");
  const ctx = canvas.getContext("2d", { alpha: false });

  const state = {
    mode: "idle",
    ws: null,
    pc: null,
    dc: null,
    signal: null,
    code: "",
    wantSound: true,
    muted: false,
    audioCtx: null,
    audioDecoder: null,
    videoDecoder: null,
    videoReady: false,
    audioReady: false,
    nextAudioTime: 0,
    reconnectTimer: 0,
    stopped: false,
    hello: null,
  };

  function setStatus(text, kind) {
    statusText.textContent = text;
    statusEl.classList.toggle("is-live", kind === "live");
    statusEl.classList.toggle("is-error", kind === "error");
    if (hud) hud.textContent = text;
  }

  function isPrivateHost(host) {
    return (
      host === "localhost" ||
      host === "127.0.0.1" ||
      /^192\.168\.\d+\.\d+$/.test(host) ||
      /^10\.\d+\.\d+\.\d+$/.test(host) ||
      /^172\.(1[6-9]|2\d|3[0-1])\.\d+\.\d+$/.test(host)
    );
  }

  function pageIsLocalViewer() {
    const port = String(cfg.localPort || 8787);
    if (location.port === port) return true;
    const path = location.pathname.replace(/\/+$/, "") || "/";
    return location.protocol === "http:" && isPrivateHost(location.hostname) && (path === "/" || path === "/index.html");
  }

  function signalUrl() {
    if (cfg.signalUrl) return cfg.signalUrl;
    if (pageIsLocalViewer()) {
      const protoName = location.protocol === "https:" ? "wss:" : "ws:";
      return protoName + "//" + location.host + "/signal";
    }
    if (location.hostname === "localhost" || location.hostname === "127.0.0.1") {
      return "ws://" + location.hostname + ":" + (cfg.signalPort || 8788);
    }
    return "";
  }

  function localStreamUrl() {
    const protoName = location.protocol === "https:" ? "wss:" : "ws:";
    return protoName + "//" + location.host + "/stream";
  }

  function showStage(on) {
    const already = stage.classList.contains("is-on");
    stage.classList.toggle("is-on", on);
    stage.setAttribute("aria-hidden", on ? "false" : "true");
    document.body.style.overflow = on ? "hidden" : "";
    if (on && !already) {
      const root = document.documentElement;
      if (root.requestFullscreen) root.requestFullscreen().catch(function () {});
    } else if (!on && document.fullscreenElement && document.exitFullscreen) {
      document.exitFullscreen().catch(function () {});
    }
  }

  function resizeCanvas(w, h) {
    if (!w || !h) return;
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
  }

  function ensureAudio() {
    if (!state.audioCtx) {
      const Ctx = window.AudioContext || window.webkitAudioContext;
      if (!Ctx) return null;
      state.audioCtx = new Ctx();
    }
    if (state.audioCtx.state === "suspended") {
      tap.classList.add("is-on");
    }
    return state.audioCtx;
  }

  function unlockAudio() {
    const ctxAudio = ensureAudio();
    if (!ctxAudio) return;
    ctxAudio.resume().then(function () {
      tap.classList.remove("is-on");
    }).catch(function () {});
  }

  function closeDecoders() {
    try { if (state.videoDecoder) state.videoDecoder.close(); } catch (_) {}
    try { if (state.audioDecoder) state.audioDecoder.close(); } catch (_) {}
    state.videoDecoder = null;
    state.audioDecoder = null;
    state.videoReady = false;
    state.audioReady = false;
    state.nextAudioTime = 0;
  }

  function setupVideo(config) {
    closeVideoOnly();
    if (!window.VideoDecoder) {
      setStatus("This browser cannot decode the phone video.", "error");
      return;
    }
    const decoder = new VideoDecoder({
      output: function (frame) {
        resizeCanvas(frame.displayWidth, frame.displayHeight);
        ctx.drawImage(frame, 0, 0);
        frame.close();
        setStatus("Playing phone screen", "live");
        showStage(true);
      },
      error: function () {
        setStatus("Video decode failed. Reconnecting…", "error");
        scheduleReconnect();
      },
    });
    try {
      decoder.configure(config);
      state.videoDecoder = decoder;
      state.videoReady = true;
    } catch (err) {
      setStatus("This browser rejected the video format.", "error");
    }
  }

  function closeVideoOnly() {
    try { if (state.videoDecoder) state.videoDecoder.close(); } catch (_) {}
    state.videoDecoder = null;
    state.videoReady = false;
  }

  function setupAudio(config) {
    try { if (state.audioDecoder) state.audioDecoder.close(); } catch (_) {}
    state.audioDecoder = null;
    state.audioReady = false;
    if (!window.AudioDecoder) return;
    const decoder = new AudioDecoder({
      output: function (data) {
        playAudioData(data);
        data.close();
      },
      error: function () {},
    });
    try {
      decoder.configure(config);
      state.audioDecoder = decoder;
      state.audioReady = true;
    } catch (_) {}
  }

  function playAudioData(audioData) {
    if (state.muted) return;
    const ctxAudio = ensureAudio();
    if (!ctxAudio) return;
    const frames = audioData.numberOfFrames;
    const channels = audioData.numberOfChannels;
    const buffer = ctxAudio.createBuffer(channels, frames, audioData.sampleRate);
    for (let ch = 0; ch < channels; ch++) {
      const dest = buffer.getChannelData(ch);
      try {
        audioData.copyTo(dest, { planeIndex: ch, format: "f32-planar" });
      } catch (_) {
        const interleaved = new Float32Array(frames * channels);
        audioData.copyTo(interleaved, { planeIndex: 0, format: "f32" });
        for (let i = 0; i < frames; i++) dest[i] = interleaved[i * channels + ch];
      }
    }
    const src = ctxAudio.createBufferSource();
    src.buffer = buffer;
    src.connect(ctxAudio.destination);
    const now = ctxAudio.currentTime;
    if (state.nextAudioTime < now + 0.02) state.nextAudioTime = now + 0.04;
    src.start(state.nextAudioTime);
    state.nextAudioTime += buffer.duration;
  }

  function drawJpeg(payload) {
    const blob = new Blob([payload], { type: "image/jpeg" });
    const url = URL.createObjectURL(blob);
    const img = new Image();
    img.onload = function () {
      resizeCanvas(img.width, img.height);
      ctx.drawImage(img, 0, 0);
      URL.revokeObjectURL(url);
      setStatus("Playing phone screen", "live");
      showStage(true);
    };
    img.src = url;
  }

  function handleBinary(buffer) {
    const frame = proto.decode(buffer);
    if (!frame) return;
    if (frame.type === proto.TYPE.HELLO) {
      state.hello = proto.decodeJson(frame);
      if (state.hello && state.hello.video) {
        resizeCanvas(state.hello.video.w, state.hello.video.h);
      }
      return;
    }
    if (frame.type === proto.TYPE.VIDEO_CONFIG) {
      const info = proto.decodeJson(frame);
      const config = {
        codec: info.codec || "avc1.42E028",
        codedWidth: info.w,
        codedHeight: info.h,
        optimizeForLatency: true,
      };
      if (info.description) {
        const desc = Uint8Array.from(atob(info.description), function (c) { return c.charCodeAt(0); });
        const annexB = desc.length >= 4 && desc[0] === 0 && desc[1] === 0 && (desc[2] === 1 || (desc[2] === 0 && desc[3] === 1));
        if (!annexB) config.description = desc;
      }
      setupVideo(config);
      return;
    }
    if (frame.type === proto.TYPE.VIDEO) {
      if (!state.videoDecoder || !state.videoReady) return;
      try {
        state.videoDecoder.decode(new EncodedVideoChunk({
          type: frame.flags & 1 ? "key" : "delta",
          timestamp: frame.ptsUs,
          data: frame.payload,
        }));
      } catch (_) {}
      return;
    }
    if (frame.type === proto.TYPE.AUDIO_CONFIG) {
      const info = proto.decodeJson(frame);
      setupAudio({
        codec: info.codec || "opus",
        sampleRate: info.rate || 48000,
        numberOfChannels: info.ch || 2,
        description: info.description ? Uint8Array.from(atob(info.description), function (c) { return c.charCodeAt(0); }) : undefined,
      });
      return;
    }
    if (frame.type === proto.TYPE.AUDIO) {
      if (!state.audioDecoder || !state.audioReady) return;
      try {
        state.audioDecoder.decode(new EncodedAudioChunk({
          type: "key",
          timestamp: frame.ptsUs,
          data: frame.payload,
        }));
      } catch (_) {}
      return;
    }
    if (frame.type === proto.TYPE.JPEG) {
      drawJpeg(frame.payload);
    }
  }

  function closeMedia() {
    closeDecoders();
    if (state.dc) {
      try { state.dc.close(); } catch (_) {}
      state.dc = null;
    }
    if (state.pc) {
      try { state.pc.close(); } catch (_) {}
      state.pc = null;
    }
    if (state.ws) {
      try { state.ws.close(); } catch (_) {}
      state.ws = null;
    }
  }

  function scheduleReconnect() {
    if (state.stopped) return;
    clearTimeout(state.reconnectTimer);
    state.reconnectTimer = setTimeout(function () {
      start();
    }, 1200);
  }

  function connectLocalStream() {
    setStatus("Connecting to the phone on this network…");
    const ws = new WebSocket(localStreamUrl());
    ws.binaryType = "arraybuffer";
    state.ws = ws;
    state.mode = "local";
    ws.onopen = function () {
      setStatus("Connected to the phone. Waiting for picture…");
    };
    ws.onmessage = function (ev) {
      if (typeof ev.data === "string") return;
      handleBinary(ev.data);
    };
    ws.onclose = function () {
      if (state.stopped) return;
      setStatus("Phone connection lost. Reconnecting…", "error");
      showStage(false);
      scheduleReconnect();
    };
    ws.onerror = function () {
      setStatus("Could not reach the phone.", "error");
    };
  }

  function sendSignal(msg) {
    if (state.signal && state.signal.readyState === 1) {
      state.signal.send(JSON.stringify(msg));
    }
  }

  function makePeer() {
    if (state.pc) {
      try { state.pc.close(); } catch (_) {}
    }
    const pc = new RTCPeerConnection({
      iceServers: [{ urls: "stun:stun.l.google.com:19302" }],
    });
    state.pc = pc;
    pc.onicecandidate = function (ev) {
      if (ev.candidate) sendSignal({ t: "ice", candidate: ev.candidate });
    };
    pc.onconnectionstatechange = function () {
      if (pc.connectionState === "connected") {
        setStatus("Linked to the phone. Waiting for picture…");
      }
      if (pc.connectionState === "failed" || pc.connectionState === "disconnected") {
        setStatus("Link lost. Reconnecting…", "error");
        scheduleReconnect();
      }
    };
    pc.ondatachannel = function (ev) {
      bindChannel(ev.channel);
    };
    return pc;
  }

  function bindChannel(channel) {
    state.dc = channel;
    channel.binaryType = "arraybuffer";
    channel.onopen = function () {
      setStatus("Receiving from the phone…");
    };
    channel.onmessage = function (ev) {
      if (typeof ev.data === "string") return;
      handleBinary(ev.data);
    };
    channel.onclose = function () {
      if (!state.stopped) {
        setStatus("Stream closed. Reconnecting…", "error");
        scheduleReconnect();
      }
    };
  }

  function connectSignaling(code) {
    const url = signalUrl();
    if (!url) {
      setStatus("Waiting for a phone. If none appears, use the code or local address below.", "error");
      return;
    }
    if (!window.RTCPeerConnection) {
      setStatus("This browser cannot open a live link. Use the local address from the app.", "error");
      return;
    }
    setStatus(code ? "Joining with code " + code + "…" : "Looking for a phone on this network…");
    const ws = new WebSocket(url);
    state.signal = ws;
    state.mode = "signal";
    ws.onopen = function () {
      const hello = { t: "hello", role: "viewer" };
      if (code) hello.code = code;
      ws.send(JSON.stringify(hello));
    };
    ws.onmessage = async function (ev) {
      let msg;
      try { msg = JSON.parse(ev.data); } catch (_) { return; }
      if (msg.t === "need-code") {
        setStatus("No phone found yet. Start Casting on the phone, or enter the short code.");
        scheduleReconnect();
        return;
      }
      if (msg.t === "error") {
        setStatus(msg.error === "unknown-code" ? "That code is not casting." : "Could not join the phone.", "error");
        return;
      }
      if (msg.t === "hello-ok") {
        state.code = msg.code || "";
        setStatus("Found a casting phone. Linking…");
        return;
      }
      if (msg.t === "paired") {
        state.code = msg.code || state.code;
        makePeer();
        setStatus("Phone found. Linking…");
        return;
      }
      if (msg.t === "offer" && msg.sdp) {
        const pc = state.pc || makePeer();
        await pc.setRemoteDescription(msg.sdp);
        const answer = await pc.createAnswer();
        await pc.setLocalDescription(answer);
        sendSignal({ t: "answer", sdp: pc.localDescription });
        return;
      }
      if (msg.t === "ice" && msg.candidate && state.pc) {
        try { await state.pc.addIceCandidate(msg.candidate); } catch (_) {}
        return;
      }
      if (msg.t === "peer-left" || msg.t === "expired") {
        setStatus("The phone stopped casting.", "error");
        showStage(false);
        closeMedia();
        scheduleReconnect();
      }
    };
    ws.onclose = function () {
      if (state.stopped) return;
      if (state.signal !== ws) return;
      setStatus("Looking for a phone on this network…");
      scheduleReconnect();
    };
  }

  function start() {
    state.stopped = false;
    clearTimeout(state.reconnectTimer);
    closeMedia();
    if (state.signal) {
      const previous = state.signal;
      state.signal = null;
      try { previous.close(); } catch (_) {}
    }
    const params = new URLSearchParams(location.search);
    const code = (params.get("code") || state.code || "").toUpperCase();
    if (pageIsLocalViewer()) {
      connectLocalStream();
      return;
    }
    connectSignaling(code);
  }

  document.getElementById("code-form").addEventListener("submit", function (ev) {
    ev.preventDefault();
    const code = document.getElementById("code").value.trim().toUpperCase();
    if (!code) return;
    state.code = code;
    start();
  });

  document.getElementById("lan-form").addEventListener("submit", function (ev) {
    ev.preventDefault();
    let value = document.getElementById("lan").value.trim();
    if (!value) return;
    if (!/^https?:\/\//i.test(value)) value = "http://" + value;
    location.href = value;
  });

  muteBtn.addEventListener("click", function () {
    state.muted = !state.muted;
    muteBtn.textContent = state.muted ? "Unmute" : "Mute";
  });

  leaveBtn.addEventListener("click", function () {
    state.stopped = true;
    closeMedia();
    if (state.signal) try { state.signal.close(); } catch (_) {}
    showStage(false);
    setStatus("Left the stream. Reload to look for the phone again.");
  });

  tap.addEventListener("click", unlockAudio);
  stage.addEventListener("click", function (ev) {
    if (ev.target === canvas || ev.target === stage) unlockAudio();
  });

  start();
})();
