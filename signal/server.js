#!/usr/bin/env node
/**
 * Cabin Cast signaling.
 *
 * Relays JSON only: session presence, SDP offers/answers, and ICE candidates.
 * Screen video and device audio stay on the phone-to-car WebRTC path.
 *
 * Auto-pair: a caster and a viewer that share a public IP (typical when the
 * car is on the phone hotspot) are joined without a code. If that match is
 * missing or ambiguous, the viewer uses the short code shown in the app.
 */
"use strict";

const http = require("http");
const crypto = require("crypto");
const { WebSocketServer } = require("ws");

const PORT = Number(process.env.PORT || process.env.CABIN_CAST_SIGNAL_PORT || 8788);
const HOST = process.env.HOST || "0.0.0.0";
const MAX_MESSAGE = 64 * 1024;
const SESSION_TTL_MS = 30 * 60 * 1000;

/** @type {Map<string, Session>} */
const sessions = new Map();
/** @type {Map<string, Set<string>>} */
const byIp = new Map();

/**
 * @typedef {object} Peer
 * @property {import('ws').WebSocket} ws
 * @property {'caster'|'viewer'} role
 * @property {string} ip
 *
 * @typedef {object} Session
 * @property {string} code
 * @property {string} ip
 * @property {Peer|null} caster
 * @property {Peer|null} viewer
 * @property {number} updated
 */

function clientIp(req) {
  const forwarded = req.headers["x-forwarded-for"];
  if (typeof forwarded === "string" && forwarded.trim()) {
    return forwarded.split(",")[0].trim();
  }
  return req.socket.remoteAddress || "unknown";
}

function send(ws, payload) {
  if (ws && ws.readyState === 1) {
    ws.send(JSON.stringify(payload));
  }
}

function touch(session) {
  session.updated = Date.now();
}

function indexIp(ip, code) {
  if (!byIp.has(ip)) byIp.set(ip, new Set());
  byIp.get(ip).add(code);
}

function unindexIp(ip, code) {
  const set = byIp.get(ip);
  if (!set) return;
  set.delete(code);
  if (set.size === 0) byIp.delete(ip);
}

function dropSession(code) {
  const session = sessions.get(code);
  if (!session) return;
  sessions.delete(code);
  unindexIp(session.ip, code);
}

function makeCode() {
  const alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  for (let attempt = 0; attempt < 20; attempt++) {
    let code = "";
    const bytes = crypto.randomBytes(4);
    for (let i = 0; i < 4; i++) code += alphabet[bytes[i] % alphabet.length];
    if (!sessions.has(code)) return code;
  }
  return crypto.randomBytes(3).toString("hex").toUpperCase();
}

function findCasterByIp(ip) {
  const codes = byIp.get(ip);
  if (!codes) return [];
  const matches = [];
  for (const code of codes) {
    const session = sessions.get(code);
    if (session && session.caster && !session.viewer) matches.push(session);
  }
  return matches;
}

function pair(session) {
  if (!session.caster || !session.viewer) return;
  touch(session);
  send(session.caster.ws, { t: "paired", role: "caster", code: session.code });
  send(session.viewer.ws, { t: "paired", role: "viewer", code: session.code });
}

function attach(session, peer) {
  if (peer.role === "caster") {
    if (session.caster && session.caster.ws !== peer.ws) {
      send(session.caster.ws, { t: "replaced" });
      try { session.caster.ws.close(); } catch (_) {}
    }
    session.caster = peer;
  } else {
    if (session.viewer && session.viewer.ws !== peer.ws) {
      send(session.viewer.ws, { t: "replaced" });
      try { session.viewer.ws.close(); } catch (_) {}
    }
    session.viewer = peer;
  }
  peer.session = session;
  touch(session);
  send(peer.ws, {
    t: "hello-ok",
    role: peer.role,
    code: session.code,
    waiting: !(session.caster && session.viewer),
  });
  pair(session);
}

function detach(peer) {
  const session = peer.session;
  if (!session) return;
  if (peer.role === "caster" && session.caster === peer) session.caster = null;
  if (peer.role === "viewer" && session.viewer === peer) session.viewer = null;
  const other = peer.role === "caster" ? session.viewer : session.caster;
  if (other) send(other.ws, { t: "peer-left", role: peer.role });
  if (!session.caster && !session.viewer) dropSession(session.code);
  else touch(session);
}

function relay(peer, msg) {
  const session = peer.session;
  if (!session) {
    send(peer.ws, { t: "error", error: "not-paired" });
    return;
  }
  const other = peer.role === "caster" ? session.viewer : session.caster;
  if (!other) {
    send(peer.ws, { t: "error", error: "peer-missing" });
    return;
  }
  send(other.ws, msg);
  touch(session);
}

function handleHello(peer, msg) {
  const role = msg.role === "caster" || msg.role === "viewer" ? msg.role : null;
  if (!role) {
    send(peer.ws, { t: "error", error: "bad-role" });
    return;
  }
  peer.role = role;

  if (role === "caster") {
    let code = typeof msg.code === "string" ? msg.code.trim().toUpperCase() : "";
    if (!/^[A-Z0-9]{4,8}$/.test(code)) code = makeCode();
    let session = sessions.get(code);
    if (!session) {
      session = { code, ip: peer.ip, caster: null, viewer: null, updated: Date.now() };
      sessions.set(code, session);
      indexIp(peer.ip, code);
    }
    attach(session, peer);
    return;
  }

  const requested = typeof msg.code === "string" ? msg.code.trim().toUpperCase() : "";
  if (requested) {
    const session = sessions.get(requested);
    if (!session || !session.caster) {
      send(peer.ws, { t: "error", error: "unknown-code" });
      return;
    }
    attach(session, peer);
    return;
  }

  const matches = findCasterByIp(peer.ip);
  if (matches.length === 1) {
    attach(matches[0], peer);
    return;
  }
  send(peer.ws, {
    t: "need-code",
    reason: matches.length > 1 ? "ambiguous" : "no-caster",
  });
}

function onMessage(peer, raw) {
  if (typeof raw !== "string" || raw.length > MAX_MESSAGE) {
    send(peer.ws, { t: "error", error: "bad-message" });
    return;
  }
  let msg;
  try {
    msg = JSON.parse(raw);
  } catch (_) {
    send(peer.ws, { t: "error", error: "bad-json" });
    return;
  }
  if (!msg || typeof msg.t !== "string") {
    send(peer.ws, { t: "error", error: "bad-type" });
    return;
  }
  switch (msg.t) {
    case "hello":
      handleHello(peer, msg);
      break;
    case "offer":
    case "answer":
    case "ice":
    case "bye":
      relay(peer, msg);
      break;
    case "ping":
      send(peer.ws, { t: "pong", at: Date.now() });
      break;
    default:
      send(peer.ws, { t: "error", error: "unknown-type" });
  }
}

function sweep() {
  const now = Date.now();
  for (const [code, session] of sessions) {
    if (now - session.updated > SESSION_TTL_MS) {
      if (session.caster) send(session.caster.ws, { t: "expired" });
      if (session.viewer) send(session.viewer.ws, { t: "expired" });
      dropSession(code);
    }
  }
}

const server = http.createServer((req, res) => {
  if (req.url === "/health") {
    res.writeHead(200, { "content-type": "application/json", "cache-control": "no-store" });
    res.end(JSON.stringify({ ok: true, sessions: sessions.size }));
    return;
  }
  res.writeHead(404, { "content-type": "text/plain" });
  res.end("Cabin Cast signaling\n");
});

const wss = new WebSocketServer({ server, maxPayload: MAX_MESSAGE });

wss.on("connection", (ws, req) => {
  const peer = { ws, role: null, ip: clientIp(req), session: null };
  ws.on("message", (data, isBinary) => {
    if (isBinary) {
      send(ws, { t: "error", error: "text-only" });
      return;
    }
    onMessage(peer, data.toString());
  });
  ws.on("close", () => detach(peer));
  ws.on("error", () => detach(peer));
});

setInterval(sweep, 60 * 1000).unref();

server.listen(PORT, HOST, () => {
  process.stdout.write(`cabin-cast signaling on ${HOST}:${PORT}\n`);
});
