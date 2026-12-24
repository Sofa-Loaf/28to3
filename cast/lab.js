(function () {
  const proto = window.CabinCastProtocol;
  const cfg = window.CABIN_CAST_CONFIG || {};
  const canvas = document.getElementById("preview");
  const ctx = canvas.getContext("2d");
  const statusText = document.getElementById("lab-status-text");
  const codeEl = document.getElementById("code");
  const startBtn = document.getElementById("start");

  const CODE = "LAB1";
  let signal = null;
  let pc = null;
  let dc = null;
  let videoEncoder = null;
  let audioEncoder = null;
  let audioCtx = null;
  let frame = 0;
  let running = false;
  let pts = 0;

  function setStatus(text) {
    statusText.textContent = text;
  }

  function signalUrl() {
    if (cfg.signalUrl) return cfg.signalUrl;
    return "ws://" + (location.hostname || "127.0.0.1") + ":" + (cfg.signalPort || 8788);
  }

  function draw() {
    frame += 1;
    ctx.fillStyle = "#1c1915";
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    ctx.fillStyle = "#c45c26";
    const x = 80 + Math.round(Math.sin(frame / 18) * 220);
    ctx.fillRect(x, 180, 180, 180);
    ctx.fillStyle = "#f6efe4";
    ctx.font = "48px serif";
    ctx.fillText("Cabin Cast lab", 48, 80);
    ctx.font = "28px sans-serif";
    ctx.fillText("frame " + frame, 48, 130);
  }

  function sendBinary(bytes) {
    if (dc && dc.readyState === "open") dc.send(bytes);
  }

  async function setupEncoders() {
    if (!window.VideoEncoder) throw new Error("WebCodecs VideoEncoder missing");
    videoEncoder = new VideoEncoder({
      output: function (chunk, meta) {
        if (meta && meta.decoderConfig) {
          const desc = meta.decoderConfig.description;
          let b64 = "";
          if (desc) {
            const bytes = desc instanceof ArrayBuffer ? new Uint8Array(desc) : new Uint8Array(desc.buffer || desc);
            let s = "";
            bytes.forEach(function (b) { s += String.fromCharCode(b); });
            b64 = btoa(s);
          }
          sendBinary(proto.encodeJson(proto.TYPE.VIDEO_CONFIG, {
            codec: meta.decoderConfig.codec,
            w: canvas.width,
            h: canvas.height,
            description: b64,
          }));
        }
        const payload = new Uint8Array(chunk.byteLength);
        chunk.copyTo(payload);
        sendBinary(proto.encode(proto.TYPE.VIDEO, payload, chunk.timestamp, chunk.type === "key" ? 1 : 0));
      },
      error: function (err) { setStatus("Video encoder error: " + err.message); },
    });
    videoEncoder.configure({
      codec: "avc1.42E01F",
      width: canvas.width,
      height: canvas.height,
      bitrate: 2_000_000,
      framerate: 30,
      avc: { format: "annexb" },
    });

    sendBinary(proto.encodeJson(proto.TYPE.HELLO, {
      v: 1,
      video: { codec: "avc1.42E01F", w: canvas.width, h: canvas.height },
      audio: { codec: "opus", rate: 48000, ch: 1 },
    }));

    if (window.AudioEncoder && window.AudioData) {
      audioEncoder = new AudioEncoder({
        output: function (chunk, meta) {
          if (meta && meta.decoderConfig) {
            sendBinary(proto.encodeJson(proto.TYPE.AUDIO_CONFIG, {
              codec: meta.decoderConfig.codec,
              rate: meta.decoderConfig.sampleRate,
              ch: meta.decoderConfig.numberOfChannels,
            }));
          }
          const payload = new Uint8Array(chunk.byteLength);
          chunk.copyTo(payload);
          sendBinary(proto.encode(proto.TYPE.AUDIO, payload, chunk.timestamp, 1));
        },
        error: function () {},
      });
      try {
        audioEncoder.configure({ codec: "opus", sampleRate: 48000, numberOfChannels: 1, bitrate: 64000 });
      } catch (_) {
        audioEncoder = null;
      }
    }
  }

  function pumpAudio() {
    if (!audioEncoder || !audioCtx) return;
    const frames = 960;
    const data = new Float32Array(frames);
    for (let i = 0; i < frames; i++) {
      data[i] = Math.sin((pts + i) * 2 * Math.PI * 440 / 48000) * 0.08;
    }
    const audio = new AudioData({
      format: "f32",
      sampleRate: 48000,
      numberOfFrames: frames,
      numberOfChannels: 1,
      timestamp: Math.round(pts * 1e6 / 48000),
      data: data,
    });
    try { audioEncoder.encode(audio); } catch (_) {}
    audio.close();
    pts += frames;
  }

  async function pump() {
    if (!running) return;
    draw();
    if (videoEncoder && videoEncoder.state === "configured") {
      const bitmap = await createImageBitmap(canvas);
      const videoFrame = new VideoFrame(bitmap, { timestamp: frame * 33333 });
      try {
        videoEncoder.encode(videoFrame, { keyFrame: frame % 30 === 1 });
      } catch (_) {}
      videoFrame.close();
      bitmap.close();
    }
    pumpAudio();
    setTimeout(pump, 33);
  }

  function sendSignal(msg) {
    if (signal && signal.readyState === 1) signal.send(JSON.stringify(msg));
  }

  async function makeOffer() {
    pc = new RTCPeerConnection({ iceServers: [{ urls: "stun:stun.l.google.com:19302" }] });
    dc = pc.createDataChannel("cast", { ordered: true });
    dc.binaryType = "arraybuffer";
    dc.onopen = async function () {
      setStatus("Viewer linked. Streaming lab picture.");
      await setupEncoders();
      running = true;
      pump();
    };
    pc.onicecandidate = function (ev) {
      if (ev.candidate) sendSignal({ t: "ice", candidate: ev.candidate });
    };
    const offer = await pc.createOffer();
    await pc.setLocalDescription(offer);
    sendSignal({ t: "offer", sdp: pc.localDescription });
  }

  function start() {
    codeEl.textContent = CODE;
    setStatus("Registering simulated phone…");
    signal = new WebSocket(signalUrl());
    signal.onopen = function () {
      signal.send(JSON.stringify({ t: "hello", role: "caster", code: CODE }));
    };
    signal.onmessage = async function (ev) {
      const msg = JSON.parse(ev.data);
      if (msg.t === "hello-ok") setStatus("Waiting for the car viewer…");
      if (msg.t === "paired") {
        setStatus("Viewer found. Creating link…");
        await makeOffer();
      }
      if (msg.t === "answer" && pc) await pc.setRemoteDescription(msg.sdp);
      if (msg.t === "ice" && pc && msg.candidate) {
        try { await pc.addIceCandidate(msg.candidate); } catch (_) {}
      }
      if (msg.t === "peer-left") setStatus("Viewer left.");
    };
    signal.onerror = function () { setStatus("Could not reach signaling."); };
  }

  startBtn.addEventListener("click", start);
  draw();
})();
