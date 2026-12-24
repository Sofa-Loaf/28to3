/* Cabin Cast frame protocol. Shared by the viewer, lab sender, and docs. */
(function (root) {
  const MAGIC = 0xc5;
  const VERSION = 1;
  const HEADER = 16;
  const TYPE = {
    HELLO: 1,
    VIDEO_CONFIG: 2,
    VIDEO: 3,
    AUDIO_CONFIG: 4,
    AUDIO: 5,
    JPEG: 6,
    PING: 7,
  };

  function encode(type, payload, ptsUs, flags) {
    const body = payload instanceof Uint8Array ? payload : new Uint8Array(payload || []);
    const out = new Uint8Array(HEADER + body.length);
    const view = new DataView(out.buffer);
    out[0] = MAGIC;
    out[1] = VERSION;
    out[2] = type;
    out[3] = flags || 0;
    view.setUint32(4, Math.floor((ptsUs || 0) / 0x100000000), false);
    view.setUint32(8, (ptsUs || 0) >>> 0, false);
    view.setUint32(12, body.length, false);
    out.set(body, HEADER);
    return out;
  }

  function decode(buffer) {
    const bytes = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer);
    if (bytes.length < HEADER || bytes[0] !== MAGIC || bytes[1] !== VERSION) return null;
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const length = view.getUint32(12, false);
    if (bytes.length < HEADER + length) return null;
    const ptsHi = view.getUint32(4, false);
    const ptsLo = view.getUint32(8, false);
    return {
      type: bytes[2],
      flags: bytes[3],
      ptsUs: ptsHi * 0x100000000 + ptsLo,
      payload: bytes.subarray(HEADER, HEADER + length),
    };
  }

  function encodeJson(type, obj, ptsUs) {
    return encode(type, new TextEncoder().encode(JSON.stringify(obj)), ptsUs || 0, 0);
  }

  function decodeJson(frame) {
    return JSON.parse(new TextDecoder().decode(frame.payload));
  }

  root.CabinCastProtocol = { MAGIC, VERSION, HEADER, TYPE, encode, decode, encodeJson, decodeJson };
})(typeof window !== "undefined" ? window : globalThis);
