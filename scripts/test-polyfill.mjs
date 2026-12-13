// Exercises app/src/main/assets/webserial-polyfill.js against a mock AndroidSerial
// bridge, replaying the call sequence hackrf.app's SerialProvider uses.
//
//   node scripts/test-polyfill.mjs
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import vm from "node:vm";
import assert from "node:assert/strict";

const src = readFileSync(
  fileURLToPath(new URL("../app/src/main/assets/webserial-polyfill.js", import.meta.url)),
  "utf8"
);

function makeEnv({ present = true, permitted = true, serial = true } = {}) {
  const log = { writes: [], opens: [], closes: 0, reloads: 0 };
  const device = { present, permitted, serial, vendorId: 0x1d50, productId: 0x6018 };
  let ctx;
  const AndroidSerial = {
    getDeviceInfo: () => JSON.stringify(device),
    requestPermission: (id) => queueMicrotask(() => {
      device.permitted = true;
      ctx.__mayhemSerial.resolve(id, true);
    }),
    open: (id, baud) => {
      log.opens.push(baud);
      setTimeout(() => ctx.__mayhemSerial.resolve(id, device.present, device.present ? null : "gone"), 1);
    },
    close: (id) => {
      log.closes++;
      queueMicrotask(() => ctx.__mayhemSerial.resolve(id, true));
    },
    write: (b64) => {
      log.writes.push(Buffer.from(b64, "base64").toString("latin1"));
      return device.present;
    },
  };
  const navigator = {};
  ctx = vm.createContext({
    AndroidSerial, navigator, console,
    EventTarget, Event, DOMException, ReadableStream, WritableStream,
    TextEncoder, TextDecoder, atob, btoa, Uint8Array, ArrayBuffer, Promise, JSON, Map,
    queueMicrotask, setTimeout,
    location: { reload: () => log.reloads++ },
  });
  ctx.window = ctx;
  vm.runInContext(src, ctx);
  vm.runInContext(src, ctx); // double injection must be harmless
  const send = (s) => ctx.__mayhemSerial.data(Buffer.from(s, "latin1").toString("base64"));
  return { ctx, nav: navigator, log, device, send };
}

const tests = [];
const test = (name, fn) => tests.push([name, fn]);

test("navigator.serial exists before page scripts run", () => {
  const { nav } = makeEnv();
  assert.ok("serial" in nav);
});

test("getPorts -> sync getInfo -> open -> read loop -> write -> close -> reopen", async () => {
  const { nav, log, send } = makeEnv();
  const ports = await nav.serial.getPorts();
  assert.equal(ports.length, 1);
  const port = ports[0];
  const info = port.getInfo(); // hackrf.app does NOT await this
  assert.equal(info.usbVendorId, 0x1d50);
  assert.equal(info.usbProductId, 0x6018);

  await port.open({ baudRate: 115200, bufferSize: 30 });
  assert.deepEqual(log.opens, [115200]);
  assert.ok(port.readable && port.writable);

  const sig = await port.getSignals();
  assert.equal(sig.clearToSend, true);
  await port.setSignals({ dataTerminalReady: false });

  const reader = port.readable.getReader();
  send("screenframe 0\r\n");
  send("ch> ");
  const dec = new TextDecoder();
  let text = "";
  while (!text.endsWith("ch> ")) {
    const { value } = await reader.read();
    text += dec.decode(value);
  }
  assert.equal(text, "screenframe 0\r\nch> ");
  reader.releaseLock();

  const writer = port.writable.getWriter();
  await writer.write(new TextEncoder().encode("info\r"));
  await writer.write(new Uint8Array([0, 255, 128]).buffer);
  writer.releaseLock();
  assert.deepEqual(log.writes, ["info\r", "\x00\xff\x80"]);

  assert.equal(port.readable.locked, false);
  await port.close();
  assert.equal(port.readable, null);
  assert.equal(log.closes, 1);

  await port.open({ baudRate: 115200 }); // upstream checks port.readable to decide
  assert.ok(port.readable);
});

test("large binary write survives base64 round trip", async () => {
  const { nav, log } = makeEnv();
  const [port] = await nav.serial.getPorts();
  await port.open({ baudRate: 115200 });
  const big = new Uint8Array(200_000).map((_, i) => (i * 31) & 0xff);
  const w = port.writable.getWriter();
  await w.write(big);
  assert.deepEqual(Buffer.from(log.writes[0], "latin1"), Buffer.from(big));
});

test("device loss rejects pending read and fires disconnect", async () => {
  const { nav, ctx } = makeEnv();
  let disconnects = 0;
  nav.serial.addEventListener("disconnect", () => disconnects++);
  const [port] = await nav.serial.getPorts();
  await port.open({ baudRate: 115200 });
  const reader = port.readable.getReader();
  const pendingRead = reader.read();
  ctx.__mayhemSerial.lost("unplugged");
  await assert.rejects(pendingRead, (e) => e.name === "NetworkError");
  assert.equal(disconnects, 1);
  assert.equal(port.readable, null);
});

test("close while a reader is locked errors the read instead of looping on done", async () => {
  const { nav } = makeEnv();
  const [port] = await nav.serial.getPorts();
  await port.open({ baudRate: 115200 });
  const reader = port.readable.getReader();
  const r = reader.read();
  await port.close();
  await assert.rejects(r);
});

test("requestPort asks native for permission; getPorts empty until granted", async () => {
  const { nav } = makeEnv({ permitted: false });
  assert.equal((await nav.serial.getPorts()).length, 0);
  const port = await nav.serial.requestPort({ filters: [{ usbVendorId: 0x1d50, usbProductId: 0x6018 }] });
  assert.equal(port.getInfo().usbProductId, 0x6018);
});

test("requestPort explains HackRF mode", async () => {
  const { nav } = makeEnv({ serial: false });
  await assert.rejects(nav.serial.requestPort(), /HackRF mode/);
});

test("requestPort with no device rejects NotFoundError", async () => {
  const { nav } = makeEnv({ present: false });
  await assert.rejects(nav.serial.requestPort(), (e) => e.name === "NotFoundError");
});

test("native permissionGranted reloads (so the page auto-connects) unless already open", async () => {
  const a = makeEnv();
  const [port] = await a.nav.serial.getPorts();
  a.ctx.__mayhemSerial.permissionGranted();
  assert.equal(a.log.reloads, 1); // page's setup only runs once per load

  await port.open({ baudRate: 115200 });
  a.ctx.__mayhemSerial.permissionGranted();
  assert.equal(a.log.reloads, 1); // already connected: leave the page alone
});

test("after device loss the port can be reopened", async () => {
  const { nav, ctx } = makeEnv();
  const [port] = await nav.serial.getPorts();
  await port.open({ baudRate: 115200 });
  ctx.__mayhemSerial.lost("unplugged");
  assert.equal(port.readable, null);
  await port.open({ baudRate: 115200 });
  assert.ok(port.readable);
});

test("data before a reader exists is buffered, not dropped", async () => {
  const { nav, send } = makeEnv();
  const [port] = await nav.serial.getPorts();
  await port.open({ baudRate: 115200 });
  send("hello");
  const { value } = await port.readable.getReader().read();
  assert.equal(new TextDecoder().decode(value), "hello");
});

let failed = 0;
for (const [name, fn] of tests) {
  try {
    await fn();
    console.log(`ok   ${name}`);
  } catch (e) {
    failed++;
    console.log(`FAIL ${name}\n     ${e.stack || e}`);
  }
}
console.log(failed ? `\n${failed} failed` : `\nall ${tests.length} passed`);
process.exit(failed ? 1 : 0);
