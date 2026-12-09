"use strict";

/*
 * Nova Media Controller - content script (runs at document_start, all frames).
 *
 * 1. Background / multi-tab playback protection:
 *    When media is actively playing in this frame (or the site is in Nova's
 *    "Allow background playback" list), masks page-visibility transitions so
 *    sites like YouTube keep playing when switching tabs or backgrounding.
 *
 * 2. Video-only Picture-in-Picture isolation:
 *    Isolates the active <video> element in-place (without reparenting it in the
 *    DOM, so playback never resets) to fill 100vw x 100vh on black while hiding
 *    site headers, comments, sidebars and controls.
 */

(function () {
  if (window.__novaMediaInstalled) return;
  window.__novaMediaInstalled = true;

  const IS_TOP = (() => {
    try {
      return window.top === window;
    } catch (e) {
      return false;
    }
  })();

  /* ------------------------------------------------------------------ */
  /* 1. Visibility masking for playing media / background-enabled hosts */
  /* ------------------------------------------------------------------ */

  let hostKeepAlive = false;
  let pipActive = false;
  let playingMedia = new Set();

  function normalizeHost(h) {
    h = String(h || "").toLowerCase();
    return h.startsWith("www.") ? h.slice(4) : h;
  }

  function refreshHostKeepAlive(hosts) {
    if (!Array.isArray(hosts)) return;
    const myHost = normalizeHost(location.hostname);
    hostKeepAlive = !!myHost && hosts.some((h) => {
      const n = normalizeHost(h);
      return myHost === n || myHost.endsWith("." + n);
    });
  }

  try {
    browser.runtime
      .sendMessage({ type: "novaMedia:getHosts" })
      .then((res) => {
        if (res && res.hosts) refreshHostKeepAlive(res.hosts);
      })
      .catch(() => {});
  } catch (e) {
    /* ignore */
  }

  function hasActiveMedia() {
    for (const el of playingMedia) {
      if (el && el.isConnected && !el.paused && !el.ended) return true;
      playingMedia.delete(el);
    }
    try {
      for (const el of document.querySelectorAll("video,audio")) {
        if (!el.paused && !el.ended) {
          playingMedia.add(el);
          return true;
        }
      }
    } catch (e) {
      /* ignore */
    }
    return false;
  }

  function shouldKeepVisible() {
    return pipActive || hostKeepAlive || hasActiveMedia();
  }

  const hiddenDesc = Object.getOwnPropertyDescriptor(Document.prototype, "hidden");
  const visDesc = Object.getOwnPropertyDescriptor(Document.prototype, "visibilityState");
  const wkHiddenDesc = Object.getOwnPropertyDescriptor(Document.prototype, "webkitHidden");
  const wkVisDesc = Object.getOwnPropertyDescriptor(Document.prototype, "webkitVisibilityState");

  function nativeHidden() {
    try {
      return hiddenDesc && hiddenDesc.get ? !!hiddenDesc.get.call(document) : false;
    } catch (e) {
      return false;
    }
  }

  try {
    if (hiddenDesc && hiddenDesc.configurable) {
      Object.defineProperty(Document.prototype, "hidden", {
        configurable: true,
        enumerable: hiddenDesc.enumerable,
        get: function () {
          if (shouldKeepVisible()) return false;
          return hiddenDesc.get ? hiddenDesc.get.call(this) : false;
        },
      });
    }
    if (visDesc && visDesc.configurable) {
      Object.defineProperty(Document.prototype, "visibilityState", {
        configurable: true,
        enumerable: visDesc.enumerable,
        get: function () {
          if (shouldKeepVisible()) return "visible";
          return visDesc.get ? visDesc.get.call(this) : "visible";
        },
      });
    }
    if (wkHiddenDesc && wkHiddenDesc.configurable) {
      Object.defineProperty(Document.prototype, "webkitHidden", {
        configurable: true,
        enumerable: wkHiddenDesc.enumerable,
        get: function () {
          if (shouldKeepVisible()) return false;
          return wkHiddenDesc.get ? wkHiddenDesc.get.call(this) : false;
        },
      });
    }
    if (wkVisDesc && wkVisDesc.configurable) {
      Object.defineProperty(Document.prototype, "webkitVisibilityState", {
        configurable: true,
        enumerable: wkVisDesc.enumerable,
        get: function () {
          if (shouldKeepVisible()) return "visible";
          return wkVisDesc.get ? wkVisDesc.get.call(this) : "visible";
        },
      });
    }
  } catch (e) {
    /* ignore */
  }

  function onMediaEvent(e) {
    const t = e.target;
    if (!t || (t.tagName !== "VIDEO" && t.tagName !== "AUDIO")) return;
    if (e.type === "play" || e.type === "playing") {
      playingMedia.add(t);
    } else if (e.type === "pause" || e.type === "ended" || e.type === "emptied") {
      playingMedia.delete(t);
    }
  }

  document.addEventListener("play", onMediaEvent, true);
  document.addEventListener("playing", onMediaEvent, true);
  document.addEventListener("pause", onMediaEvent, true);
  document.addEventListener("ended", onMediaEvent, true);
  document.addEventListener("emptied", onMediaEvent, true);

  function blockHiddenEvent(e) {
    if (shouldKeepVisible() && nativeHidden()) {
      e.stopImmediatePropagation();
    }
  }

  document.addEventListener("visibilitychange", blockHiddenEvent, true);
  document.addEventListener("webkitvisibilitychange", blockHiddenEvent, true);
  window.addEventListener("visibilitychange", blockHiddenEvent, true);
  window.addEventListener("webkitvisibilitychange", blockHiddenEvent, true);

  /* ------------------------------------------------------------------ */
  /* 2. Video-only PiP isolation                                        */
  /* ------------------------------------------------------------------ */

  const STYLE_ID = "nova-pip-style";
  const PIP_CSS = `
    html, body {
      overflow: hidden !important;
      background: #000 !important;
      margin: 0 !important;
      padding: 0 !important;
      width: 100vw !important;
      height: 100vh !important;
    }
    [data-nova-pip-hide="1"] {
      visibility: hidden !important;
      opacity: 0 !important;
      pointer-events: none !important;
    }
    [data-nova-pip-ancestor="1"] {
      position: fixed !important;
      inset: 0 !important;
      top: 0 !important;
      left: 0 !important;
      right: 0 !important;
      bottom: 0 !important;
      width: 100vw !important;
      height: 100vh !important;
      min-width: 100vw !important;
      min-height: 100vh !important;
      max-width: none !important;
      max-height: none !important;
      margin: 0 !important;
      padding: 0 !important;
      border: 0 !important;
      transform: none !important;
      background: #000 !important;
      visibility: visible !important;
      opacity: 1 !important;
      z-index: 2147483646 !important;
    }
    [data-nova-pip-video="1"] {
      position: fixed !important;
      inset: 0 !important;
      top: 0 !important;
      left: 0 !important;
      right: 0 !important;
      bottom: 0 !important;
      width: 100vw !important;
      height: 100vh !important;
      min-width: 100vw !important;
      min-height: 100vh !important;
      max-width: none !important;
      max-height: none !important;
      margin: 0 !important;
      padding: 0 !important;
      object-fit: contain !important;
      transform: none !important;
      background: #000 !important;
      visibility: visible !important;
      opacity: 1 !important;
      z-index: 2147483647 !important;
    }
  `;

  let pipVideo = null;
  let savedControls = null;
  let savedScroll = null;
  let injectedRoots = [];

  function allVideos() {
    const out = [];
    const seen = new Set();
    function collect(root) {
      if (!root) return;
      try {
        for (const v of root.querySelectorAll("video")) {
          if (!seen.has(v)) {
            seen.add(v);
            out.push(v);
          }
        }
        const nodes = root.querySelectorAll("*");
        const limit = Math.min(nodes.length, 4000);
        for (let i = 0; i < limit; i++) {
          if (nodes[i].shadowRoot) collect(nodes[i].shadowRoot);
        }
      } catch (e) {
        /* ignore */
      }
    }
    collect(document);
    return out;
  }

  function scoreVideo(v) {
    const rect = v.getBoundingClientRect();
    const area = Math.max(0, rect.width) * Math.max(0, rect.height);
    const nativeArea = (v.videoWidth || 0) * (v.videoHeight || 0);
    const playing = !v.paused && !v.ended && v.readyState >= 2;
    if (area <= 0 && nativeArea <= 0) return -1;
    return (playing ? 1e12 : 0) + area + nativeArea * 0.01;
  }

  function pickBestVideo() {
    const list = allVideos();
    let best = null;
    let bestScore = -1;
    for (const v of list) {
      const s = scoreVideo(v);
      if (s > bestScore) {
        bestScore = s;
        best = v;
      }
    }
    return best;
  }

  function injectStyleInto(parentNode) {
    if (!parentNode) return;
    try {
      if (parentNode.querySelector("#" + STYLE_ID)) return;
      const style = document.createElement("style");
      style.id = STYLE_ID;
      style.textContent = PIP_CSS;
      parentNode.appendChild(style);
      injectedRoots.push(style);
    } catch (e) {
      /* ignore */
    }
  }

  function isolateTarget(target, isVideo) {
    restorePip();
    pipActive = true;
    if (isVideo) {
      pipVideo = target;
      savedControls = target.controls;
      try {
        target.controls = false;
      } catch (e) {
        /* ignore */
      }
      target.setAttribute("data-nova-pip-video", "1");
    } else {
      target.setAttribute("data-nova-pip-ancestor", "1");
    }
    savedScroll = { x: window.scrollX || 0, y: window.scrollY || 0 };

    injectStyleInto(document.head || document.documentElement);

    let cur = target;
    while (cur && cur !== document.documentElement) {
      const root = cur.getRootNode && cur.getRootNode();
      const parent = cur.parentElement || (root && root.host) || null;
      if (!parent) break;

      if (root && root.host && root instanceof ShadowRoot) {
        injectStyleInto(root);
      }

      if (parent !== document.documentElement && parent !== document.body) {
        parent.setAttribute("data-nova-pip-ancestor", "1");
      }

      const container = cur.parentElement ? cur.parentElement.children : null;
      if (container) {
        for (const sib of container) {
          if (
            sib !== cur &&
            sib.id !== STYLE_ID &&
            sib.tagName !== "STYLE" &&
            sib.tagName !== "LINK" &&
            !sib.hasAttribute("data-nova-pip-video") &&
            !sib.hasAttribute("data-nova-pip-ancestor")
          ) {
            sib.setAttribute("data-nova-pip-hide", "1");
          }
        }
      }
      cur = parent;
    }
  }

  function restorePip() {
    if (!pipActive && !injectedRoots.length) return;
    pipActive = false;
    for (const style of injectedRoots) {
      try {
        if (style && style.parentNode) style.parentNode.removeChild(style);
      } catch (e) {
        /* ignore */
      }
    }
    injectedRoots = [];

    function clearAttrs(root) {
      try {
        for (const el of root.querySelectorAll(
          "[data-nova-pip-video],[data-nova-pip-ancestor],[data-nova-pip-hide]"
        )) {
          el.removeAttribute("data-nova-pip-video");
          el.removeAttribute("data-nova-pip-ancestor");
          el.removeAttribute("data-nova-pip-hide");
        }
      } catch (e) {
        /* ignore */
      }
    }
    clearAttrs(document);
    try {
      for (const node of document.querySelectorAll("*")) {
        if (node.shadowRoot) clearAttrs(node.shadowRoot);
      }
    } catch (e) {
      /* ignore */
    }

    if (pipVideo && savedControls !== null) {
      try {
        pipVideo.controls = savedControls;
      } catch (e) {
        /* ignore */
      }
    }
    pipVideo = null;
    savedControls = null;

    if (savedScroll) {
      try {
        window.scrollTo(savedScroll.x, savedScroll.y);
      } catch (e) {
        /* ignore */
      }
      savedScroll = null;
    }
  }

  function findIframeForUrl(frameUrl) {
    const frames = document.querySelectorAll("iframe");
    if (!frames.length) return null;
    if (frameUrl) {
      for (const f of frames) {
        if (f.src && (f.src === frameUrl || frameUrl.startsWith(f.src))) return f;
      }
    }
    let best = null;
    let bestArea = 0;
    for (const f of frames) {
      const r = f.getBoundingClientRect();
      const area = Math.max(0, r.width) * Math.max(0, r.height);
      if (area > bestArea) {
        bestArea = area;
        best = f;
      }
    }
    return best;
  }

  function enterPipInFrame() {
    const best = pickBestVideo();
    if (!best) return false;
    if (pipActive && pipVideo === best && best.isConnected) {
      if (best.paused && !best.ended) {
        try { best.play().catch(() => {}); } catch (e) {}
      }
      return true;
    }
    const wasPlaying = !best.paused && !best.ended;
    isolateTarget(best, true);
    if (wasPlaying) {
      setTimeout(() => {
        if (pipActive && pipVideo === best && best.paused && !best.ended) {
          try { best.play().catch(() => {}); } catch (e) {}
        }
      }, 150);
      setTimeout(() => {
        if (pipActive && pipVideo === best && best.paused && !best.ended) {
          try { best.play().catch(() => {}); } catch (e) {}
        }
      }, 400);
    }
    const w = best.videoWidth || Math.round(best.getBoundingClientRect().width) || 16;
    const h = best.videoHeight || Math.round(best.getBoundingClientRect().height) || 9;
    try {
      browser.runtime
        .sendMessage({
          type: "novaMedia:pipMeta",
          width: w,
          height: h,
          playing: !best.paused && !best.ended,
        })
        .catch(() => {});
      if (!IS_TOP) {
        browser.runtime.sendMessage({ type: "novaMedia:childPipEnter" }).catch(() => {});
      }
    } catch (e) {
      /* ignore */
    }
    return true;
  }

  function probeBestVideo() {
    const best = pickBestVideo();
    if (!best) return;
    const w = best.videoWidth || Math.round(best.getBoundingClientRect().width) || 0;
    const h = best.videoHeight || Math.round(best.getBoundingClientRect().height) || 0;
    if (w > 0 && h > 0) {
      browser.runtime
        .sendMessage({
          type: "novaMedia:pipMeta",
          width: w,
          height: h,
          playing: !best.paused && !best.ended,
        })
        .catch(() => {});
    }
  }

  browser.runtime.onMessage.addListener((msg) => {
    if (!msg || !msg.type) return;
    if (msg.type === "novaMedia:hostsUpdated") {
      refreshHostKeepAlive(msg.hosts);
    } else if (msg.type === "novaMedia:enterPip") {
      enterPipInFrame();
    } else if (msg.type === "novaMedia:resumePip") {
      const v = pipVideo || pickBestVideo();
      if (v && v.paused && !v.ended) {
        try { v.play().catch(() => {}); } catch (e) {}
      }
    } else if (msg.type === "novaMedia:exitPip") {
      restorePip();
    } else if (msg.type === "novaMedia:probeVideo") {
      probeBestVideo();
    } else if (msg.type === "novaMedia:expandIframeForPip" && IS_TOP && !pipVideo) {
      const iframe = findIframeForUrl(msg.frameUrl);
      if (iframe) isolateTarget(iframe, false);
    }
  });
})();
