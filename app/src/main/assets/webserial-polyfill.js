/*
 * MayhemHub Web Serial polyfill.
 *
 * Implements the subset of the Web Serial API (navigator.serial / SerialPort)
 * that hackrf.app uses, on top of the native `AndroidSerial` JavascriptInterface.
 *
 * Injected at document start (before any page script) so the page's
 * `"serial" in navigator` check succeeds on first render. Safe to inject more
 * than once: later injections are no-ops.
 *
 * Native -> JS calls go through `window.__mayhemSerial`:
 *   resolve(id, ok, message)   completes a pending async bridge call
 *   data(base64)               bytes received from the device
 *   lost(reason)               device unplugged / port closed natively
 *   permissionGranted()        user authorised the device from the native UI
 */
(function () {
  "use strict";

  if (window.__mayhemSerial) return;
  var bridge = window.AndroidSerial;
  if (!bridge) return;
  if ("serial" in navigator) return; // a real implementation exists; leave it alone

  // ---------------------------------------------------------------- helpers

  var pending = new Map();
  var nextCallId = 1;

  function callAsync(method /*, ...args */) {
    var args = Array.prototype.slice.call(arguments, 1);
    return new Promise(function (resolve, reject) {
      var id = nextCallId++;
      pending.set(id, { resolve: resolve, reject: reject });
      try {
        bridge[method].apply(bridge, [id].concat(args));
      } catch (e) {
        pending.delete(id);
        reject(e);
      }
    });
  }

  function domError(name, message) {
    try {
      return new DOMException(message, name);
    } catch (e) {
      var err = new Error(message);
      err.name = name;
      return err;
    }
  }

  function readDeviceInfo() {
    try {
      return JSON.parse(bridge.getDeviceInfo()) || {};
    } catch (e) {
      return {};
    }
  }

  var hasFromBase64 = typeof Uint8Array.fromBase64 === "function";
  var hasToBase64 = typeof Uint8Array.prototype.toBase64 === "function";

  function base64ToBytes(b64) {
    if (hasFromBase64) return Uint8Array.fromBase64(b64);
    var bin = atob(b64);
    var len = bin.length;
    var out = new Uint8Array(len);
    for (var i = 0; i < len; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  function bytesToBase64(bytes) {
    if (hasToBase64) return bytes.toBase64();
    var CHUNK = 0x8000;
    var parts = [];
    for (var i = 0; i < bytes.length; i += CHUNK) {
      parts.push(String.fromCharCode.apply(null, bytes.subarray(i, i + CHUNK)));
    }
    return btoa(parts.join(""));
  }

  function toBytes(chunk) {
    if (chunk instanceof Uint8Array) return chunk;
    if (ArrayBuffer.isView(chunk)) {
      return new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength);
    }
    if (chunk instanceof ArrayBuffer) return new Uint8Array(chunk);
    if (typeof chunk === "string") return new TextEncoder().encode(chunk);
    throw new TypeError("SerialPort.writable only accepts BufferSource chunks");
  }

  function matchesFilters(info, filters) {
    if (!filters || !filters.length) return true;
    return filters.some(function (f) {
      if (f.usbVendorId !== undefined && f.usbVendorId !== info.vendorId) return false;
      if (f.usbProductId !== undefined && f.usbProductId !== info.productId) return false;
      return true;
    });
  }

  // ---------------------------------------------------------------- SerialPort

  function SerialPort() {
    var target = new EventTarget();
    this._target = target;
    this.readable = null;
    this.writable = null;
    this.onconnect = null;
    this.ondisconnect = null;
    this._controller = null;
    this._info = { vendorId: 0, productId: 0 };
    this._opening = null;
  }

  SerialPort.prototype.addEventListener = function (t, l, o) { this._target.addEventListener(t, l, o); };
  SerialPort.prototype.removeEventListener = function (t, l, o) { this._target.removeEventListener(t, l, o); };
  SerialPort.prototype.dispatchEvent = function (ev) {
    var handler = this["on" + ev.type];
    if (typeof handler === "function") {
      try { handler.call(this, ev); } catch (e) { console.error(e); }
    }
    return this._target.dispatchEvent(ev);
  };

  Object.defineProperty(SerialPort.prototype, "connected", {
    get: function () { return !!readDeviceInfo().present; }
  });

  // Synchronous, as in the spec (hackrf.app reads the result without awaiting).
  SerialPort.prototype.getInfo = function () {
    if (!this._info.vendorId) {
      var info = readDeviceInfo();
      if (info.present) this._info = { vendorId: info.vendorId, productId: info.productId };
    }
    var out = {};
    if (this._info.vendorId) {
      out.usbVendorId = this._info.vendorId;
      out.usbProductId = this._info.productId;
    }
    return out;
  };

  SerialPort.prototype.open = function (options) {
    var self = this;
    if (self.readable) return Promise.reject(domError("InvalidStateError", "The port is already open."));
    if (self._opening) return self._opening;
    var baudRate = (options && options.baudRate) || 115200;
    self._opening = callAsync("open", baudRate)
      .then(function () {
        self._attachStreams();
      })
      .finally(function () {
        self._opening = null;
      });
    return self._opening;
  };

  SerialPort.prototype._attachStreams = function () {
    var self = this;
    self.readable = new ReadableStream(
      {
        start: function (controller) { self._controller = controller; },
        cancel: function () { self._controller = null; }
      },
      { highWaterMark: 64 }
    );
    self.writable = new WritableStream({
      write: function (chunk) {
        var bytes = toBytes(chunk);
        if (!bytes.byteLength) return;
        // Fire-and-forget: native queues the write on a dedicated USB thread and
        // preserves ordering, so we never block the page on the transfer itself.
        if (!bridge.write(bytesToBase64(bytes))) {
          throw domError("NetworkError", "The device has been lost.");
        }
      }
    });
  };

  SerialPort.prototype._detachStreams = function (error) {
    var controller = this._controller;
    this._controller = null;
    this.readable = null;
    this.writable = null;
    if (controller) {
      try {
        // error() (not close()) so a page looping on reader.read() stops instead of
        // spinning on {done: true} forever.
        if (error) controller.error(error);
        else controller.close();
      } catch (e) { /* stream already closed */ }
    }
  };

  SerialPort.prototype.close = function () {
    // A reader that is still locked would otherwise see {done: true} on every read.
    var locked = this.readable && this.readable.locked;
    this._detachStreams(locked ? domError("AbortError", "The port was closed.") : null);
    return callAsync("close").catch(function () {});
  };

  SerialPort.prototype.forget = function () { return this.close(); };

  SerialPort.prototype.getSignals = function () {
    // hackrf.app polls this every 100 ms; answer locally without touching native.
    return Promise.resolve({
      dataCarrierDetect: true,
      clearToSend: true,
      ringIndicator: false,
      dataSetReady: true
    });
  };

  // DTR/RTS are asserted natively on open. Forwarding the page's defaults
  // (DTR=false) could stop some firmwares from talking, so this is a no-op.
  SerialPort.prototype.setSignals = function () { return Promise.resolve(); };

  SerialPort.prototype._pushData = function (b64) {
    if (!this._controller) return; // nobody reading yet / port closed
    try {
      this._controller.enqueue(base64ToBytes(b64));
    } catch (e) {
      console.error("MayhemHub: failed to deliver serial data", e);
    }
  };

  var port = new SerialPort();
  var portHandedOut = false; // whether the page has been given the port object

  // ---------------------------------------------------------------- navigator.serial

  var serialTarget = new EventTarget();
  var serial = {
    onconnect: null,
    ondisconnect: null,
    addEventListener: function (t, l, o) { serialTarget.addEventListener(t, l, o); },
    removeEventListener: function (t, l, o) { serialTarget.removeEventListener(t, l, o); },
    dispatchEvent: function (ev) {
      var handler = this["on" + ev.type];
      if (typeof handler === "function") {
        try { handler.call(this, ev); } catch (e) { console.error(e); }
      }
      return serialTarget.dispatchEvent(ev);
    },
    getPorts: function () {
      var info = readDeviceInfo();
      if (info.present && info.permitted && info.serial) {
        port._info = { vendorId: info.vendorId, productId: info.productId };
        portHandedOut = true;
        return Promise.resolve([port]);
      }
      return Promise.resolve([]);
    },
    requestPort: function (options) {
      var info = readDeviceInfo();
      if (!info.present) {
        return Promise.reject(domError("NotFoundError", "No PortaPack connected. Plug it in via USB OTG."));
      }
      if (!info.serial) {
        return Promise.reject(domError("NotFoundError",
          "Device is in HackRF mode. On the PortaPack, exit HackRF mode so it shows up as a serial device."));
      }
      if (!matchesFilters(info, options && options.filters)) {
        return Promise.reject(domError("NotFoundError", "No port matching the requested filters."));
      }
      return callAsync("requestPermission").then(function () {
        port._info = { vendorId: info.vendorId, productId: info.productId };
        portHandedOut = true;
        return port;
      });
    }
  };

  function fire(type) {
    var evPort = new Event(type);
    var evSerial = new Event(type);
    try { evPort.port = port; evSerial.port = port; } catch (e) { /* non-extensible */ }
    port.dispatchEvent(evPort);
    serial.dispatchEvent(evSerial);
  }

  Object.defineProperty(navigator, "serial", {
    value: serial,
    configurable: true,
    enumerable: true,
    writable: false
  });

  // ---------------------------------------------------------------- native -> JS

  window.__mayhemSerial = {
    resolve: function (id, ok, message) {
      var p = pending.get(id);
      if (!p) return;
      pending.delete(id);
      if (ok) p.resolve();
      else p.reject(domError("NetworkError", message || "Serial operation failed"));
    },
    data: function (b64) {
      port._pushData(b64);
    },
    lost: function (reason) {
      var wasOpen = !!port.readable;
      port._detachStreams(domError("NetworkError", reason || "The device has been lost."));
      if (wasOpen || portHandedOut) fire("disconnect");
    },
    permissionGranted: function () {
      if (port.readable) return;
      // hackrf.app only runs its device setup (startReading, info, ls, screen stream)
      // once per page load, guarded by a ref that never resets. Its startup
      // getPorts() auto-connect is the one path that reliably works, so reload.
      location.reload();
    }
  };

  console.log("MayhemHub: Web Serial bridge ready");
})();
