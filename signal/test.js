#!/usr/bin/env node
"use strict";

const { spawn } = require("child_process");
const http = require("http");
const WebSocket = require("ws");

const PORT = 18788;

function wait(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function inbox(ws) {
  const queued = [];
  const waiters = [];
  ws.on("message", (raw) => {
    const msg = JSON.parse(raw.toString());
    const idx = waiters.findIndex((w) => !w.pred || w.pred(msg));
    if (idx >= 0) {
      const waiter = waiters.splice(idx, 1)[0];
      clearTimeout(waiter.timer);
      waiter.resolve(msg);
    } else {
      queued.push(msg);
    }
  });
  return {
    next(pred, timeout = 3000) {
      const idx = queued.findIndex((m) => !pred || pred(m));
      if (idx >= 0) return Promise.resolve(queued.splice(idx, 1)[0]);
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error("timeout")), timeout);
        waiters.push({ pred, resolve, timer });
      });
    },
  };
}

function open() {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`ws://127.0.0.1:${PORT}`);
    ws.on("open", () => resolve(ws));
    ws.on("error", reject);
  });
}

function health() {
  return new Promise((resolve, reject) => {
    http.get(`http://127.0.0.1:${PORT}/health`, (res) => {
      let body = "";
      res.on("data", (c) => (body += c));
      res.on("end", () => resolve(JSON.parse(body)));
    }).on("error", reject);
  });
}

async function main() {
  const child = spawn(process.execPath, ["server.js"], {
    cwd: __dirname,
    env: { ...process.env, PORT: String(PORT), HOST: "127.0.0.1" },
    stdio: ["ignore", "pipe", "pipe"],
  });
  await new Promise((resolve, reject) => {
    child.stdout.on("data", (d) => {
      if (String(d).includes("signaling")) resolve();
    });
    child.on("exit", (code) => reject(new Error("server exited " + code)));
    setTimeout(() => reject(new Error("server start timeout")), 4000);
  });

  try {
    const h = await health();
    if (!h.ok) throw new Error("health failed");

    const caster = await open();
    const casterIn = inbox(caster);
    caster.send(JSON.stringify({ t: "hello", role: "caster", code: "TEST" }));
    const casterHello = await casterIn.next((m) => m.t === "hello-ok");
    if (casterHello.code !== "TEST") throw new Error("caster code");

    const viewer = await open();
    const viewerIn = inbox(viewer);
    viewer.send(JSON.stringify({ t: "hello", role: "viewer" }));
    const pairedViewer = await viewerIn.next((m) => m.t === "paired");
    const pairedCaster = await casterIn.next((m) => m.t === "paired");
    if (pairedViewer.code !== "TEST" || pairedCaster.code !== "TEST") {
      throw new Error("auto-pair failed");
    }

    caster.send(JSON.stringify({ t: "offer", sdp: { type: "offer", sdp: "v=0" } }));
    const offer = await viewerIn.next((m) => m.t === "offer");
    if (!offer.sdp || offer.sdp.sdp !== "v=0") throw new Error("offer relay");

    viewer.send(JSON.stringify({ t: "answer", sdp: { type: "answer", sdp: "v=0" } }));
    const answer = await casterIn.next((m) => m.t === "answer");
    if (!answer.sdp) throw new Error("answer relay");

    const lonely = await open();
    const lonelyIn = inbox(lonely);
    lonely.send(JSON.stringify({ t: "hello", role: "viewer", code: "ZZZZ" }));
    const err = await lonelyIn.next((m) => m.t === "error");
    if (err.error !== "unknown-code") throw new Error("expected unknown-code");

    caster.close();
    viewer.close();
    lonely.close();
    console.log("signal tests passed");
  } finally {
    child.kill("SIGTERM");
    await wait(100);
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
