/*
 * MayhemHub native look.
 *
 * Strips hackrf.app's website chrome (site header, footer, welcome hero) and the
 * "this is a web page" behaviours (zoom, tap flashes, long-press callouts, text
 * selection highlights, rubber-band overscroll) so the UI reads as part of the
 * native app. The links that lived in the site header are in the app's menu.
 *
 * Injected at document start, idempotent.
 */
(function () {
  "use strict";
  if (window.__mayhemNativeUi) return;
  window.__mayhemNativeUi = true;

  var css = [
    // Website chrome
    "body > div > header, header:has(> .nav) { display: none !important; }",
    "footer.footer { display: none !important; }",
    // Welcome hero card and the 'What is the Mayhem Hub?' blurb on the start screen
    "main > div > div:first-child:has(> h1) { display: none !important; }",
    "main > div > .collapse { display: none !important; }",

    // App-like touch behaviour
    "html, body { overscroll-behavior: none; -webkit-tap-highlight-color: transparent;",
    "  -webkit-touch-callout: none; -webkit-user-select: none; user-select: none; }",
    "input, textarea, select, [contenteditable], pre, code {",
    "  -webkit-user-select: text; user-select: text; -webkit-touch-callout: default; }",
    "img, svg, a { -webkit-user-drag: none; }",
    "button, a, label, [role=button] { touch-action: manipulation; }",
    // Thin, unobtrusive scrollbars like native lists
    "::-webkit-scrollbar { width: 3px; height: 3px; }",
    "::-webkit-scrollbar-thumb { background: rgba(255,255,255,.18); border-radius: 3px; }",
    "::-webkit-scrollbar-track { background: transparent; }",
    // The hero is gone, so give the first card a little breathing room instead
    "main { padding-top: 8px !important; }"
  ].join("\n");

  function install() {
    if (document.getElementById("mayhemhub-native-ui")) return true;
    var root = document.head || document.documentElement;
    if (!root) return false;
    var style = document.createElement("style");
    style.id = "mayhemhub-native-ui";
    style.textContent = css;
    root.appendChild(style);
    return true;
  }

  function lockZoom() {
    var meta = document.querySelector('meta[name="viewport"]');
    if (!meta) return;
    var want = "width=device-width, initial-scale=1, minimum-scale=1, maximum-scale=1, user-scalable=no, viewport-fit=cover";
    if (meta.getAttribute("content") !== want) meta.setAttribute("content", want);
  }

  if (!install()) {
    document.addEventListener("readystatechange", install, { once: true });
  }
  document.addEventListener("DOMContentLoaded", function () {
    install(); // React may have replaced <head> children during hydration
    lockZoom();
  });
})();
