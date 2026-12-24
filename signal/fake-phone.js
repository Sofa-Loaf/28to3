#!/usr/bin/env node
/**
 * Local stand-in for the Android phone server.
 * Serves the viewer and pushes JPEG frames over /stream so the local
 * fallback path can be tested without a handset.
 */
"use strict";

const http = require("http");
const fs = require("fs");
const path = require("path");
const { spawnSync } = require("child_process");
const { WebSocketServer } = require("ws");

const PORT = Number(process.env.PORT || 8787);
const ROOT = path.join(__dirname, "..");
const CAST = path.join(ROOT, "cast");
const JPEG_PATH = path.join(__dirname, ".fake-phone.jpg");

const TYPES = {
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".svg": "image/svg+xml",
};

function encodeFrame(type, payload, ptsUs, flags) {
  const body = Buffer.isBuffer(payload) ? payload : Buffer.from(payload);
  const out = Buffer.alloc(16 + body.length);
  out[0] = 0xc5;
  out[1] = 1;
  out[2] = type;
  out[3] = flags || 0;
  out.writeUInt32BE(Math.floor(ptsUs / 0x100000000), 4);
  out.writeUInt32BE(ptsUs >>> 0, 8);
  out.writeUInt32BE(body.length, 12);
  body.copy(out, 16);
  return out;
}

function loadJpeg() {
  if (!fs.existsSync(JPEG_PATH)) {
    const made = spawnSync("ffmpeg", [
      "-y", "-f", "lavfi", "-i", "color=c=0xC45C26:s=640x360:d=0.1",
      "-frames:v", "1", JPEG_PATH,
    ], { stdio: "ignore" });
    if (made.status !== 0 || !fs.existsSync(JPEG_PATH)) {
      throw new Error("ffmpeg is required to build the fake-phone JPEG");
    }
  }
  return fs.readFileSync(JPEG_PATH);
}

function serveFile(res, filePath) {
  if (!fs.existsSync(filePath)) {
    res.writeHead(404);
    res.end("Not found");
    return;
  }
  const ext = path.extname(filePath);
  let body = fs.readFileSync(filePath);
  if (path.basename(filePath) === "index.html") {
    body = Buffer.from(
      body.toString("utf8")
        .replaceAll("../styles.css", "styles.css")
        .replaceAll("../favicon.svg", "favicon.svg")
        .replaceAll("../index.html", "index.html")
        .replaceAll("../privacy.html", "https://28to3.me/privacy.html"),
    );
  }
  res.writeHead(200, { "content-type": TYPES[ext] || "application/octet-stream", "cache-control": "no-store" });
  res.end(body);
}

const jpeg = loadJpeg();

const server = http.createServer((req, res) => {
  const url = new URL(req.url, "http://127.0.0.1");
  if (url.pathname === "/" || url.pathname === "/index.html") {
    serveFile(res, path.join(CAST, "index.html"));
    return;
  }
  const name = url.pathname.replace(/^\//, "");
  if (["cast.css", "cast.js", "protocol.js", "config.js"].includes(name)) {
    serveFile(res, path.join(CAST, name));
    return;
  }
  if (name === "styles.css" || name === "favicon.svg") {
    serveFile(res, path.join(ROOT, name));
    return;
  }
  res.writeHead(404);
  res.end("Not found");
});

const wss = new WebSocketServer({ server, path: "/stream" });
let n = 0;
wss.on("connection", (ws) => {
  ws.send(encodeFrame(1, Buffer.from(JSON.stringify({ v: 1, video: { codec: "jpeg", w: 640, h: 360 } })), 0, 0));
  const timer = setInterval(() => {
    if (ws.readyState !== 1) return;
    n += 1;
    ws.send(encodeFrame(6, jpeg, n * 33333, 1));
  }, 80);
  ws.on("close", () => clearInterval(timer));
});

server.listen(PORT, "0.0.0.0", () => {
  process.stdout.write(`cabin-cast fake phone on ${PORT}\n`);
});
