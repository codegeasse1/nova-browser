"use strict";

/*
 * Nova Video Player & Downloader - content script (runs in all frames).
 *
 * - Detects <video> elements (including open Shadow DOM & iframes) plus page-level
 *   meta/embed/network streams, even before the user presses Play.
 * - Shows a small video-play icon directly on the corner of each eligible video
 *   (or a fallback corner icon when a page has extracted streams before <video> mounts).
 * - Tapping the corner icon extracts & opens the video in Nova's built-in full-featured
 *   video player; long-pressing opens the quick download picker.
 * - Controlled by the "Video Player & Downloader" switch in Nova's 3-dot menu.
 */

(function () {
  const HEARTBEAT_STALE_MS = 5000;
  const prevInstance = window.__novaVideo;
  if (prevInstance && prevInstance.beat && Date.now() - prevInstance.beat < HEARTBEAT_STALE_MS) {
    return;
  }
  try {
    const stale = document.querySelectorAll("#nova-video-host");
    for (const el of stale) {
      if (el.parentNode) el.parentNode.removeChild(el);
    }
  } catch (e) {
    /* ignore */
  }
  const instance = { beat: Date.now() };
  window.__novaVideo = instance;
  function heartbeat() {
    instance.beat = Date.now();
  }

  const IS_TOP = (function () {
    try {
      return window.top === window;
    } catch (e) {
      return false;
    }
  })();

  const IS_YOUTUBE = /(^|\.)youtube(-nocookie)?\.com$/.test(location.hostname);
  const MIN_W = 160;
  const MIN_H = 100;
  const MAX_CORNER_BTNS = 4;
  const LONG_PRESS_MS = 450;

  let contextDead = false;

  function send(type, extra) {
    if (contextDead) return Promise.resolve({ ok: false, error: "context dead" });
    return browser.runtime
      .sendMessage(Object.assign({ type: type }, extra || {}))
      .then(function (res) {
        return res || { ok: false, error: "no response" };
      })
      .catch(function (e) {
        const message = String((e && e.message) || e);
        if (/context invalidated|Extension context|receiving end does not exist/i.test(message)) {
          contextDead = true;
          teardown();
        }
        return { ok: false, error: message };
      });
  }

  /* ---------------------------------------------------------------- */
  /* Prism DOM / Post URL / Element Extraction                        */
  /* ---------------------------------------------------------------- */

  const POST_PATHS = [
    /^\/(?:[^/]+|i(?:\/web)?)\/status(?:es)?\/\d+/,
    /^\/(?:r|u|user)\/[^/]+\/comments\/[a-z0-9]+/i,
    /^\/(?:[\w.]+\/)?(?:p|reels?|tv)\/[\w-]+/,
    /^\/@[^/]+\/video\/\d+/,
    /^\/(?:[^/]+\/)?(?:videos|reel|posts)\/[\w.:-]+/,
    /^\/share\/[rv]\/[\w-]+/,
    /^\/shorts\/[\w-]+/,
    /^\/video\/[\w-]+/,
    /^\/[^/]+\/clip\/[\w-]+/,
    /^\/\d{5,}(?:\/[0-9a-f]{6,})?\/?$/,
    /^\/watch\/[a-z]{2}\d+/,
    /^\/v[a-z0-9]+-[\w-]+\.html/,
    /^\/(?:video|clip)-?\d+_\d+/,
    /^\/talks\/[\w-]+/,
    /^\/@[^/]+\/[^/]+:[0-9a-z]+/i,
    /^\/track\/[\w-]+/,
    /^\/feed\/update\/urn:li:(?:activity|ugcPost|share):\d+/,
  ];

  function siteKey(host) {
    const h = host.toLowerCase().replace(/^(?:www|m|mobile|old|new|web)\./, "");
    const aliases = { "twitter.com": "x.com", "fb.watch": "facebook.com", "youtu.be": "youtube.com" };
    return aliases[h] || h;
  }

  function canonicalPostUrl(href, pageUrl) {
    if (!href) return null;
    let u;
    let page;
    try {
      page = new URL(pageUrl);
      u = new URL(href, page);
    } catch (e) {
      return null;
    }
    if (!/^https?:$/.test(u.protocol) || siteKey(u.hostname) !== siteKey(page.hostname)) return null;
    if (/^\/watch\/?$/.test(u.pathname) && u.searchParams.get("v")) {
      return u.origin + u.pathname + "?v=" + encodeURIComponent(u.searchParams.get("v"));
    }
    for (const re of POST_PATHS) {
      const m = re.exec(u.pathname);
      if (m) return u.origin + m[0].replace(/\/$/, "");
    }
    return null;
  }

  function composedClosest(el, selector) {
    for (let n = el; n;) {
      const hit = n.closest ? n.closest(selector) : null;
      if (hit) return hit;
      const root = n.getRootNode ? n.getRootNode() : null;
      n = root && root.host ? root.host : null;
    }
    return null;
  }

  function linkedinPostPath(values) {
    for (const v of values) {
      const m = v ? /urn:li:(activity|ugcPost):(\d{6,})/.exec(v) : null;
      if (m) return "/feed/update/urn:li:" + m[1] + ":" + m[2] + "/";
    }
    return null;
  }

  function postUrlOf(v, pageUrl) {
    if (canonicalPostUrl(pageUrl, pageUrl)) return null;
    const anchor = composedClosest(v, "a[href]");
    const tile = canonicalPostUrl(anchor && anchor.href, pageUrl);
    if (tile) return tile;
    if (/(^|\.)linkedin\.com$/.test(location.hostname)) {
      for (let n = v, i = 0; n && i < 30; i++) {
        if (n !== v && n.querySelectorAll && n.querySelectorAll("video").length > 1) break;
        const attrs = n.attributes ? Array.from(n.attributes).map(function (a) { return a.value; }) : [];
        const path = linkedinPostPath(attrs);
        if (path) return canonicalPostUrl(path, pageUrl);
        const root = n.getRootNode ? n.getRootNode() : null;
        n = n.parentElement || (root && root.host ? root.host : null);
      }
    }
    const post = composedClosest(v, 'article, [role="article"], shreddit-post');
    if (!post) return null;
    const links = [post.getAttribute("permalink")];
    const anchors = post.querySelectorAll("a[href]");
    for (let i = 0; i < anchors.length; i++) links.push(anchors[i].href);
    for (const href of links) {
      const u = canonicalPostUrl(href, pageUrl);
      if (u) return u;
    }
    return null;
  }

  function extractElementSources(el) {
    const out = [];
    const seen = new Set();
    function add(raw, type) {
      if (typeof raw !== "string" || !raw.trim()) return;
      let abs;
      try {
        abs = new URL(raw.trim(), document.baseURI || location.href).href;
      } catch (e) {
        return;
      }
      if (!/^https?:$/i.test(abs) || seen.has(abs)) return;
      seen.add(abs);
      out.push(type ? { url: abs, type: type } : { url: abs });
    }
    add(el.currentSrc);
    add(el.getAttribute("src"));
    ["data-src", "data-hls", "data-mp4", "data-video-src", "data-url"].forEach(function (attr) {
      add(el.getAttribute(attr));
    });
    const sources = el.querySelectorAll("source");
    for (let i = 0; i < sources.length; i++) {
      add(sources[i].getAttribute("src") || sources[i].getAttribute("data-src"), sources[i].type);
    }
    const ds = el.getAttribute("data-sources");
    if (ds) {
      try {
        const list = JSON.parse(ds);
        if (Array.isArray(list)) {
          list.forEach(function (s) {
            if (s && typeof s === "object") add(s.src, s.type);
          });
        }
      } catch (e) {
        /* ignore malformed JSON */
      }
    }
    return out;
  }

  function extractMetaSources() {
    const out = [];
    const seen = new Set();
    function addUrl(raw) {
      if (!raw || typeof raw !== "string") return;
      try {
        const abs = new URL(raw.trim(), location.href).href;
        if (!/^https?:$/i.test(abs) || seen.has(abs)) return;
        if (/\.(html?|php|js|css|jpg|jpeg|png|webp|gif)(\?|#|$)/i.test(abs)) return;
        seen.add(abs);
        out.push(abs);
      } catch (e) {
        /* ignore */
      }
    }
    const metas = document.querySelectorAll(
      'meta[property="og:video"], meta[property="og:video:url"], meta[property="og:video:secure_url"], meta[name="twitter:player:stream"]'
    );
    for (let i = 0; i < metas.length; i++) addUrl(metas[i].getAttribute("content"));
    const ldScripts = document.querySelectorAll('script[type="application/ld+json"]');
    for (let i = 0; i < ldScripts.length && i < 6; i++) {
      try {
        const data = JSON.parse(ldScripts[i].textContent || "");
        const items = Array.isArray(data) ? data : [data];
        for (const item of items) {
          if (item && typeof item === "object" && item.contentUrl) addUrl(item.contentUrl);
        }
      } catch (e) {
        /* ignore */
      }
    }
    return out;
  }

  function extractEmbedUrl() {
    const frames = document.querySelectorAll("iframe[src]");
    for (let i = 0; i < frames.length; i++) {
      const src = frames[i].getAttribute("src") || "";
      if (/youtube(-nocookie)?\.com\/embed\/|player\.vimeo\.com\/video\/|dailymotion\.com\/embed\//i.test(src)) {
        try {
          return new URL(src, location.href).href;
        } catch (e) {
          /* ignore */
        }
      }
    }
    return null;
  }

  function targetOf(v) {
    if (IS_YOUTUBE) {
      return v.closest("#movie_player, #shorts-player, ytd-reel-video-renderer .html5-video-player") || null;
    }
    return v;
  }

  function eligible(v, r) {
    if (r.width < MIN_W || r.height < MIN_H) return false;
    if (v.muted && v.autoplay && v.loop && !v.controls && (r.width < 360 || r.height < 200)) return false;
    if (typeof v.checkVisibility === "function") {
      try {
        if (!v.checkVisibility({ opacityProperty: true, visibilityProperty: true })) return false;
      } catch (e) {
        /* ignore */
      }
    }
    return true;
  }

  let shadowScanAt = 0;
  let cachedShadowVideos = [];
  function allVideos() {
    const out = [];
    const seen = new Set();
    try {
      const light = document.querySelectorAll("video");
      for (let i = 0; i < light.length; i++) {
        seen.add(light[i]);
        out.push(light[i]);
      }
    } catch (e) {
      /* ignore */
    }
    const now = Date.now();
    if (now - shadowScanAt >= 2000) {
      shadowScanAt = now;
      cachedShadowVideos = [];
      try {
        const nodes = document.querySelectorAll("*");
        const limit = Math.min(nodes.length, 6000);
        for (let i = 0; i < limit; i++) {
          const root = nodes[i].shadowRoot;
          if (!root) continue;
          const vids = root.querySelectorAll("video");
          for (let j = 0; j < vids.length; j++) cachedShadowVideos.push(vids[j]);
        }
      } catch (e) {
        /* ignore */
      }
    }
    for (const v of cachedShadowVideos) {
      if (v.isConnected && !seen.has(v)) {
        seen.add(v);
        out.push(v);
      }
    }
    return out;
  }

  function reportElementsAndPreExtract() {
    if (contextDead || prefs.downloader === false) return;
    const out = [];
    const nodes = allVideos();
    for (const el of nodes) {
      const sources = extractElementSources(el);
      for (const s of sources) {
        out.push({
          url: s.url,
          tag: "video",
          width: el.videoWidth || 0,
          height: el.videoHeight || 0,
          duration: isFinite(el.duration) ? el.duration : 0,
        });
      }
      const post = postUrlOf(el, location.href);
      if (post) {
        triggerPreExtract(post, null);
      }
    }
    const audioNodes = document.querySelectorAll("audio");
    for (const a of audioNodes) {
      const sources = extractElementSources(a);
      for (const s of sources) {
        out.push({ url: s.url, tag: "audio", width: 0, height: 0, duration: isFinite(a.duration) ? a.duration : 0 });
      }
    }
    if (out.length) {
      send("novaVideo:reportElements", { elements: out, title: document.title || "" });
    }
    if (IS_TOP) {
      triggerPreExtract(null, extractEmbedUrl());
    }
  }

  const preExtractSent = new Set();
  function triggerPreExtract(postUrl, embedUrl) {
    const key = postUrl || embedUrl || location.href;
    if (preExtractSent.has(key)) return;
    preExtractSent.add(key);
    send("novaVideo:preExtract", {
      pageUrl: location.href,
      postUrl: postUrl || undefined,
      embedUrl: embedUrl || undefined,
    });
  }

  /* ---------------------------------------------------------------- */
  /* Shadow DOM UI (Corner Video Icons + Fallback Play + Download UI) */
  /* ---------------------------------------------------------------- */

  let prefs = { downloader: true };
  let prefsBusy = false;
  let entries = [];
  let host = null;
  let shadow = null;
  let cornerLayer = null;
  let fallbackBtn = null;
  let panelEl = null;
  let listEl = null;
  let panelOpen = false;
  let rowRefs = new Map();
  let hlsInfo = new Map();
  let dashInfo = new Map();
  let ytdlpJobs = new Map();
  let ytdlpPump = null;
  let ytdlpListBusy = false;
  let pollTimer = null;
  let prefsTimer = null;
  let reportTimer = null;
  let pos = null;
  let observer = null;
  let io = null;
  const observedVideos = new Set();
  const visibleVideos = new Set();
  const cornerButtons = new Map(); // video -> { btn, dot, rectTimer }

  const CSS = `
    :host { all: initial; }
    * { box-sizing: border-box; }
    [hidden] { display: none !important; }
    .nv-corner-layer {
      position: fixed; inset: 0; pointer-events: none; z-index: 2147483646;
    }
    .nv-vbtn {
      position: fixed; width: 34px; height: 34px; border-radius: 11px;
      background: rgba(15, 17, 26, 0.86);
      border: 1px solid rgba(255, 255, 255, 0.24);
      box-shadow: 0 4px 14px rgba(0, 0, 0, 0.5);
      backdrop-filter: blur(8px);
      -webkit-backdrop-filter: blur(8px);
      display: flex; align-items: center; justify-content: center;
      cursor: pointer; pointer-events: auto; touch-action: manipulation;
      opacity: 0.88; transition: transform .14s ease, opacity .2s ease;
    }
    .nv-vbtn:active { transform: scale(0.92); opacity: 1; }
    .nv-vbtn svg { width: 18px; height: 18px; fill: #ffffff; pointer-events: none; }
    .nv-vbtn .nv-dot {
      position: absolute; top: 4px; right: 4px; width: 6px; height: 6px;
      border-radius: 50%; background: #7f9dff; box-shadow: 0 0 6px #7f9dff;
    }
    .nv-fallback {
      position: fixed; width: 36px; height: 36px; border-radius: 12px;
      background: rgba(15, 17, 26, 0.9);
      border: 1px solid rgba(127, 157, 255, 0.45);
      box-shadow: 0 4px 16px rgba(0, 0, 0, 0.55);
      backdrop-filter: blur(8px);
      display: flex; align-items: center; justify-content: center;
      cursor: pointer; pointer-events: auto; touch-action: none;
      opacity: 0.92; z-index: 2147483647;
    }
    .nv-fallback svg { width: 19px; height: 19px; fill: #7f9dff; pointer-events: none; }
    .nv-panel {
      position: fixed; width: 300px; max-width: calc(100vw - 20px);
      max-height: min(44vh, 360px);
      z-index: 2147483647; pointer-events: auto;
      background: #1b1c21; color: #e9e9ef;
      border: 1px solid #34363f; border-radius: 14px; overflow: hidden;
      box-shadow: 0 12px 34px rgba(0,0,0,.65);
      font: 13px/1.45 -apple-system, system-ui, "Segoe UI", Roboto, sans-serif;
      display: flex; flex-direction: column;
    }
    .nv-head {
      display: flex; align-items: center; gap: 8px; flex: none;
      padding: 8px 8px 8px 12px; border-bottom: 1px solid #2b2d35; background: #202127;
    }
    .nv-head .nv-title { flex: 1; font-weight: 600; font-size: 13px; }
    .nv-x {
      width: 32px; height: 32px; border: 0; border-radius: 9px; cursor: pointer;
      background: #2c2e37; color: #d5d6de; font-size: 18px; line-height: 1;
    }
    .nv-list { min-height: 0; overflow-y: auto; -webkit-overflow-scrolling: touch; padding: 6px; flex: 1; }
    .nv-empty { padding: 16px 12px; color: #9a9cab; text-align: center; }
    .nv-row { padding: 9px 10px; border-radius: 10px; }
    .nv-row + .nv-row { margin-top: 4px; }
    .nv-row-top { display: flex; align-items: center; gap: 7px; }
    .nv-kind {
      flex: none; font-size: 10px; font-weight: 700; letter-spacing: .04em;
      text-transform: uppercase; padding: 2px 6px; border-radius: 6px;
      background: #33364a; color: #a9b4ff;
    }
    .nv-kind.nv-audio { background: #2f3a33; color: #8fe0a8; }
    .nv-kind.nv-hls, .nv-kind.nv-dash { background: #3c3231; color: #ffb184; }
    .nv-kind.nv-ytdlp { background: #432b3a; color: #f7a8d8; }
    .nv-name { flex: 1; min-width: 0; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; font-size: 12.5px; }
    .nv-size { flex: none; color: #8d8fa0; font-size: 11.5px; }
    .nv-meta {
      color: #83859a; font-size: 11px; margin-top: 3px;
      display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical;
      overflow: hidden; word-break: break-all;
    }
    .nv-actions { display: flex; align-items: center; gap: 6px; margin-top: 7px; flex-wrap: wrap; }
    .nv-go {
      border: 0; border-radius: 8px; padding: 7px 14px; cursor: pointer;
      background: #5847f5; color: #fff; font-size: 12px; font-weight: 600;
    }
    .nv-go[disabled] { opacity: .5; cursor: default; }
    .nv-copy {
      border: 0; border-radius: 8px; padding: 7px 11px; cursor: pointer;
      background: #2c2e37; color: #cfd0d8; font-size: 12px;
    }
    .nv-cancel { background: #3a2b31; color: #ffb1c1; }
    .nv-check { display: inline-flex; align-items: center; gap: 5px; font-size: 12px; color: #cfd0d8; cursor: pointer; }
    .nv-select {
      background: #2c2e37; color: #e9e9ef; border: 1px solid #3a3c47;
      border-radius: 8px; padding: 6px 8px; font-size: 12px; max-width: 150px;
    }
    .nv-status { font-size: 11.5px; color: #8d8fa0; margin-top: 6px; }
    .nv-status.nv-err { color: #ff8f9f; }
    .nv-prog { height: 4px; border-radius: 2px; background: #2c2e37; margin-top: 7px; overflow: hidden; }
    .nv-prog > i { display: block; height: 100%; width: 0; background: #5847f5; transition: width .15s; }
    .nv-toast {
      position: fixed; max-width: 280px; background: #26272e; color: #e9e9ef;
      border: 1px solid #3a3c47; border-radius: 10px; padding: 9px 12px;
      z-index: 2147483647; pointer-events: none;
      font: 12px/1.4 -apple-system, system-ui, sans-serif;
      box-shadow: 0 8px 24px rgba(0,0,0,.5);
    }
    @keyframes nova-keepalive {
      0%, 91% { visibility: visible; }
      100% { visibility: hidden; }
    }
    .nv-corner-layer, .nv-fallback, .nv-panel, .nv-toast {
      animation: nova-keepalive 2.6s linear forwards;
    }
  `;

  /* Video-frame with play triangle SVG icon */
  const VIDEO_PLAY_ICON =
    '<svg viewBox="0 0 24 24"><path d="M4 5C2.9 5 2 5.9 2 7v10c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2H4zm0 2h16v10H4V7zm6 2.2v5.6L15.2 12 10 9.2z"/></svg>';

  function applyStyles(root) {
    try {
      const sheet = new CSSStyleSheet();
      sheet.replaceSync(CSS);
      root.adoptedStyleSheets = [sheet];
    } catch (e) {
      const style = document.createElement("style");
      style.textContent = CSS;
      root.appendChild(style);
    }
  }

  function keepAlive() {
    if (!shadow) return;
    const els = [cornerLayer, fallbackBtn, panelEl, shadow.querySelector(".nv-toast")];
    for (const el of els) {
      if (!el) continue;
      el.style.animation = "none";
      void el.offsetWidth;
      el.style.animation = "";
    }
  }

  function buildHost() {
    if (host) return;
    host = document.createElement("div");
    host.id = "nova-video-host";
    host.style.cssText =
      "all:initial;position:fixed;top:0;left:0;width:0;height:0;z-index:2147483647;pointer-events:none;";
    shadow = host.attachShadow({ mode: "open" });
    applyStyles(shadow);

    cornerLayer = document.createElement("div");
    cornerLayer.className = "nv-corner-layer";
    shadow.appendChild(cornerLayer);

    if (IS_TOP) {
      fallbackBtn = document.createElement("div");
      fallbackBtn.className = "nv-fallback";
      fallbackBtn.title = "Open in Nova Video Player (long-press to download)";
      fallbackBtn.innerHTML = VIDEO_PLAY_ICON;
      fallbackBtn.hidden = true;

      panelEl = document.createElement("div");
      panelEl.className = "nv-panel";
      panelEl.hidden = true;
      panelEl.innerHTML =
        '<div class="nv-head"><span class="nv-title">Video Streams</span>' +
        '<button class="nv-x" type="button" title="Close" aria-label="Close">\u00d7</button></div>' +
        '<div class="nv-list"></div>';

      shadow.appendChild(fallbackBtn);
      shadow.appendChild(panelEl);
      listEl = panelEl.querySelector(".nv-list");

      const closeBtn = panelEl.querySelector(".nv-x");
      const doClose = function (e) {
        if (e) {
          e.preventDefault();
          e.stopPropagation();
        }
        closePanel();
      };
      closeBtn.addEventListener("click", doClose);
      closeBtn.addEventListener("touchend", doClose);
      setupFallbackInteractions();
      window.addEventListener("resize", positionPanel);
      positionFallback();
    }

    (document.body || document.documentElement).appendChild(host);
    keepAlive();
  }

  function isPageFullscreen() {
    try {
      return !!(document.fullscreenElement || document.webkitFullscreenElement);
    } catch (e) {
      return false;
    }
  }

  function openBuiltInPlayerForVideo(videoEl) {
    if (contextDead || prefs.downloader === false) return;
    const sources = videoEl ? extractElementSources(videoEl) : [];
    const post = videoEl ? postUrlOf(videoEl, location.href) : null;
    const metaSources = IS_TOP ? extractMetaSources() : [];
    const embedUrl = IS_TOP ? extractEmbedUrl() : null;
    const rawSrc = videoEl ? (videoEl.currentSrc || videoEl.getAttribute("src") || "") : "";
    const hasBlobOnly = rawSrc.startsWith("blob:") && sources.length === 0;

    if (videoEl && !videoEl.paused) {
      try {
        videoEl.pause();
      } catch (e) {
        /* ignore */
      }
    }

    const title = (IS_YOUTUBE ? document.title.replace(/ - YouTube$/, "") : document.title) || location.hostname;
    send("novaVideo:openPlayer", {
      pageUrl: location.href,
      postUrl: post || undefined,
      embedUrl: embedUrl || undefined,
      title: title,
      elementSources: sources,
      metaSources: metaSources,
      hasBlobOnly: hasBlobOnly,
    }).then(function (res) {
      if (!res || !res.ok) {
        toast((res && res.error) || "Could not open Nova Video Player");
      }
    });
  }

  /* ---------------------------------------------------------------- */
  /* Corner Icons on Videos                                           */
  /* ---------------------------------------------------------------- */

  function scanVideos() {
    if (contextDead || prefs.downloader === false) return;
    const current = allVideos();
    for (const v of current) {
      if (!observedVideos.has(v)) {
        observedVideos.add(v);
        if (io) io.observe(v);
      }
    }
    for (const v of observedVideos) {
      if (!v.isConnected) {
        observedVideos.delete(v);
        visibleVideos.delete(v);
        if (io) io.unobserve(v);
        removeCornerButton(v);
      }
    }
    positionCornerButtons();
  }

  function ensureCornerButton(v) {
    let entry = cornerButtons.get(v);
    if (entry) return entry;
    buildHost();
    const btn = document.createElement("div");
    btn.className = "nv-vbtn";
    btn.title = "Play in Nova Video Player (long-press to download)";
    btn.innerHTML = VIDEO_PLAY_ICON + '<span class="nv-dot"></span>';

    let pressTimer = null;
    let longPressed = false;
    btn.addEventListener("pointerdown", function (e) {
      if (!e.isTrusted) return;
      e.stopPropagation();
      longPressed = false;
      clearTimeout(pressTimer);
      if (IS_TOP) {
        pressTimer = setTimeout(function () {
          longPressed = true;
          openPanel();
        }, LONG_PRESS_MS);
      }
    });
    btn.addEventListener("pointerup", function (e) {
      if (!e.isTrusted) return;
      e.preventDefault();
      e.stopPropagation();
      clearTimeout(pressTimer);
      if (!longPressed) openBuiltInPlayerForVideo(v);
    });
    btn.addEventListener("pointercancel", function () {
      clearTimeout(pressTimer);
    });
    btn.addEventListener("click", function (e) {
      e.preventDefault();
      e.stopPropagation();
    });

    cornerLayer.appendChild(btn);
    entry = { btn: btn };
    cornerButtons.set(v, entry);
    return entry;
  }

  function removeCornerButton(v) {
    const entry = cornerButtons.get(v);
    if (!entry) return;
    if (entry.btn && entry.btn.parentNode) entry.btn.parentNode.removeChild(entry.btn);
    cornerButtons.delete(v);
  }

  function positionCornerButtons() {
    if (contextDead || prefs.downloader === false || isPageFullscreen()) {
      for (const v of Array.from(cornerButtons.keys())) removeCornerButton(v);
      checkFallbackVisibility();
      return;
    }

    const vw = document.documentElement.clientWidth || window.innerWidth;
    const vh = document.documentElement.clientHeight || window.innerHeight;
    const candidates = [];

    for (const v of observedVideos) {
      if (!v.isConnected) continue;
      const target = targetOf(v);
      if (!target) continue;
      const r = target.getBoundingClientRect();
      if (!eligible(v, r)) continue;
      if (r.bottom < 40 || r.top > vh - 40 || r.right < 50 || r.left > vw - 50) continue;
      candidates.push({ v: v, r: r, area: r.width * r.height });
    }

    candidates.sort(function (a, b) {
      const aPlaying = !a.v.paused && !a.v.ended ? 1 : 0;
      const bPlaying = !b.v.paused && !b.v.ended ? 1 : 0;
      return bPlaying - aPlaying || b.area - a.area;
    });

    const activeSet = new Set();
    for (let i = 0; i < candidates.length && i < MAX_CORNER_BTNS; i++) {
      const item = candidates[i];
      activeSet.add(item.v);
      const entry = ensureCornerButton(item.v);
      const left = Math.max(8, Math.min(item.r.right, vw) - 42);
      const top = Math.max(8, Math.min(Math.max(item.r.top + 8, 8), vh - 44));
      entry.btn.style.left = left + "px";
      entry.btn.style.top = top + "px";
      entry.btn.hidden = false;
    }

    for (const v of Array.from(cornerButtons.keys())) {
      if (!activeSet.has(v)) removeCornerButton(v);
    }

    if (host) keepAlive();
    checkFallbackVisibility();
  }

  /* ---------------------------------------------------------------- */
  /* Fallback Floating Play Button (when <video> hasn't mounted yet)  */
  /* ---------------------------------------------------------------- */

  function setupFallbackInteractions() {
    let dragging = false;
    let moved = false;
    let startX = 0;
    let startY = 0;
    let originLeft = 0;
    let originTop = 0;
    let pressTimer = null;
    let longPressed = false;

    fallbackBtn.addEventListener("pointerdown", function (e) {
      if (!e.isTrusted) return;
      dragging = true;
      moved = false;
      longPressed = false;
      const rect = fallbackBtn.getBoundingClientRect();
      startX = e.clientX;
      startY = e.clientY;
      originLeft = rect.left;
      originTop = rect.top;
      clearTimeout(pressTimer);
      pressTimer = setTimeout(function () {
        if (!moved) {
          longPressed = true;
          openPanel();
        }
      }, LONG_PRESS_MS);
      try {
        fallbackBtn.setPointerCapture(e.pointerId);
      } catch (err) {
        /* ignore */
      }
      e.preventDefault();
      e.stopPropagation();
    });

    fallbackBtn.addEventListener("pointermove", function (e) {
      if (!dragging) return;
      const dx = e.clientX - startX;
      const dy = e.clientY - startY;
      if (!moved && Math.abs(dx) + Math.abs(dy) < 8) return;
      moved = true;
      clearTimeout(pressTimer);
      const left = Math.min(Math.max(4, originLeft + dx), window.innerWidth - 46);
      const top = Math.min(Math.max(4, originTop + dy), window.innerHeight - 46);
      pos = { left: left, top: top };
      applyPos();
      positionPanel();
    });

    fallbackBtn.addEventListener("pointerup", function (e) {
      if (!dragging) return;
      dragging = false;
      clearTimeout(pressTimer);
      try {
        fallbackBtn.releasePointerCapture(e.pointerId);
      } catch (err) {
        /* ignore */
      }
      e.preventDefault();
      e.stopPropagation();
      if (!moved) {
        if (!longPressed) openBuiltInPlayerForVideo(null);
        return;
      }
      snapToEdge();
    });

    fallbackBtn.addEventListener("pointercancel", function () {
      dragging = false;
      clearTimeout(pressTimer);
    });
  }

  function applyPos() {
    if (!pos || !fallbackBtn) return;
    fallbackBtn.style.left = pos.left + "px";
    fallbackBtn.style.top = pos.top + "px";
    fallbackBtn.style.right = "auto";
    fallbackBtn.style.bottom = "auto";
  }

  function positionFallback() {
    if (!fallbackBtn) return;
    if (!pos) {
      pos = {
        left: Math.max(10, window.innerWidth - 48),
        top: Math.max(10, window.innerHeight - 150),
      };
    }
    pos.left = Math.min(Math.max(4, pos.left), Math.max(4, window.innerWidth - 46));
    pos.top = Math.min(Math.max(4, pos.top), Math.max(4, window.innerHeight - 46));
    applyPos();
  }

  function snapToEdge() {
    const rect = fallbackBtn.getBoundingClientRect();
    const margin = 10;
    const toLeft = rect.left + rect.width / 2 < window.innerWidth / 2;
    const top = Math.min(Math.max(margin, rect.top), window.innerHeight - rect.height - margin);
    const left = toLeft ? margin : window.innerWidth - rect.width - margin;
    pos = { left: left, top: top };
    applyPos();
    positionPanel();
  }

  function checkFallbackVisibility() {
    if (!IS_TOP || !fallbackBtn) return;
    const hasCornerIcons = cornerButtons.size > 0;
    const hasMetaOrEmbed = extractMetaSources().length > 0 || !!extractEmbedUrl();
    const wanted = prefs.downloader !== false &&
      !isPageFullscreen() &&
      !hasCornerIcons &&
      (entries.length > 0 || hasMetaOrEmbed);
    fallbackBtn.hidden = !wanted;
    if (wanted) positionFallback();
  }

  /* ---------------------------------------------------------------- */
  /* Quick Download Picker (Long-press)                               */
  /* ---------------------------------------------------------------- */

  function openPanel() {
    if (!panelEl) return;
    panelOpen = true;
    panelEl.hidden = false;
    keepAlive();
    renderList();
    positionPanel();
    requestAnimationFrame(positionPanel);
    refreshEntries(true);
    restoreYtdlpJobs();
  }

  function closePanel() {
    panelOpen = false;
    if (panelEl) panelEl.hidden = true;
  }

  function positionPanel() {
    if (!panelEl || panelEl.hidden) return;
    const margin = 10;
    const width = Math.min(300, window.innerWidth - 20);
    const left = Math.max(margin, window.innerWidth - width - margin);
    const top = Math.max(margin, Math.min(window.innerHeight - 300, 68));
    panelEl.style.left = left + "px";
    panelEl.style.top = top + "px";
  }

  function toast(message) {
    if (!shadow || !IS_TOP) return;
    let el = shadow.querySelector(".nv-toast");
    if (!el) {
      el = document.createElement("div");
      el.className = "nv-toast";
      shadow.appendChild(el);
    }
    el.textContent = message;
    el.hidden = false;
    el.style.left = "50%";
    el.style.bottom = "26px";
    el.style.transform = "translateX(-50%)";
    clearTimeout(el.__timer);
    el.__timer = setTimeout(function () {
      el.hidden = true;
    }, 3200);
  }

  function fmtBytes(n) {
    if (!n || n < 0) return "";
    const units = ["B", "KB", "MB", "GB"];
    let i = 0;
    let value = n;
    while (value >= 1024 && i < units.length - 1) {
      value /= 1024;
      i++;
    }
    return (value >= 10 || i === 0 ? Math.round(value) : value.toFixed(1)) + " " + units[i];
  }

  function fmtDuration(s) {
    if (!s || !isFinite(s)) return "";
    s = Math.round(s);
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const sec = s % 60;
    const pad = function (x) { return (x < 10 ? "0" : "") + x; };
    return h ? h + ":" + pad(m) + ":" + pad(sec) : m + ":" + pad(sec);
  }

  function fileNameOf(url) {
    try {
      const u = new URL(url, location.href);
      const last = u.pathname.split("/").filter(Boolean).pop() || "";
      if (last) return decodeURIComponent(last);
    } catch (e) {
      /* ignore */
    }
    return url.slice(0, 60);
  }

  function kindLabel(kind) {
    if (kind === "hls") return "HLS";
    if (kind === "dash") return "DASH";
    if (kind === "audio") return "Audio";
    if (kind === "ytdlp") return "yt-dlp";
    return "Video";
  }

  function renderList() {
    if (!listEl) return;
    rowRefs = new Map();
    listEl.innerHTML = "";
    if (!entries.length) {
      const empty = document.createElement("div");
      empty.className = "nv-empty";
      empty.textContent = "No streams detected yet.";
      listEl.appendChild(empty);
      return;
    }
    for (const entry of entries) listEl.appendChild(buildRow(entry));
  }

  function buildRow(entry) {
    const row = document.createElement("div");
    row.className = "nv-row";
    const top = document.createElement("div");
    top.className = "nv-row-top";

    const kind = document.createElement("span");
    kind.className = "nv-kind nv-" + entry.kind;
    kind.textContent = entry.kind === "ytdlp" ? (entry.site || "yt-dlp") : kindLabel(entry.kind);
    top.appendChild(kind);

    const name = document.createElement("span");
    name.className = "nv-name";
    name.textContent = entry.title || fileNameOf(entry.url);
    top.appendChild(name);

    const size = document.createElement("span");
    size.className = "nv-size";
    size.textContent = entry.contentLength ? fmtBytes(entry.contentLength) : "";
    top.appendChild(size);
    row.appendChild(top);

    const meta = document.createElement("div");
    meta.className = "nv-meta";
    const bits = [];
    if (entry.width && entry.height) bits.push(entry.width + "\u00d7" + entry.height);
    if (entry.duration) bits.push(fmtDuration(entry.duration));
    bits.push(entry.url);
    meta.textContent = bits.join("  \u00b7  ");
    row.appendChild(meta);

    const actions = document.createElement("div");
    actions.className = "nv-actions";

    const go = document.createElement("button");
    go.className = "nv-go";
    go.type = "button";
    go.textContent = "Download";
    let audioBox = null;
    go.addEventListener("click", function () {
      if (entry.kind === "ytdlp") startYtDlp(entry, audioBox && audioBox.checked);
      else startDownload(entry);
    });
    actions.appendChild(go);

    let cancelBtn = null;
    if (entry.kind === "ytdlp") {
      cancelBtn = document.createElement("button");
      cancelBtn.className = "nv-copy nv-cancel";
      cancelBtn.type = "button";
      cancelBtn.textContent = "Cancel";
      cancelBtn.hidden = true;
      cancelBtn.addEventListener("click", function () { cancelYtDlp(entry); });
      actions.appendChild(cancelBtn);

      const audioLabel = document.createElement("label");
      audioLabel.className = "nv-check";
      audioBox = document.createElement("input");
      audioBox.type = "checkbox";
      audioLabel.appendChild(audioBox);
      audioLabel.appendChild(document.createTextNode("Audio only"));
      actions.appendChild(audioLabel);
    }

    const playBtn = document.createElement("button");
    playBtn.className = "nv-copy";
    playBtn.type = "button";
    playBtn.textContent = "Play";
    playBtn.addEventListener("click", function () {
      closePanel();
      openBuiltInPlayerForVideo(null);
    });
    actions.appendChild(playBtn);

    let select = null;
    if (entry.kind === "hls" || entry.kind === "dash") {
      select = document.createElement("select");
      select.className = "nv-select";
      actions.appendChild(select);
    }
    row.appendChild(actions);

    const status = document.createElement("div");
    status.className = "nv-status";
    row.appendChild(status);

    const prog = document.createElement("div");
    prog.className = "nv-prog";
    prog.hidden = true;
    const bar = document.createElement("i");
    prog.appendChild(bar);
    row.appendChild(prog);

    rowRefs.set(entry.url, { row: row, status: status, prog: prog, bar: bar, go: go, select: select, cancel: cancelBtn });
    const activeJob = entry.kind === "ytdlp" ? ytdlpJobs.get(entry.url) : null;
    if (activeJob) {
      go.disabled = true;
      if (cancelBtn) cancelBtn.hidden = false;
      status.textContent = activeJob.message || "Downloading\u2026";
    }
    if (entry.kind === "hls") scheduleHlsInfo(entry);
    if (entry.kind === "dash") scheduleDashInfo(entry);
    return row;
  }

  function setStatus(url, message, isError) {
    const ref = rowRefs.get(url);
    if (!ref) return;
    ref.status.textContent = message || "";
    ref.status.className = "nv-status" + (isError ? " nv-err" : "");
  }

  function setProgress(url, ratio) {
    const ref = rowRefs.get(url);
    if (!ref) return;
    if (ratio == null) {
      ref.prog.hidden = true;
      return;
    }
    ref.prog.hidden = false;
    ref.bar.style.width = Math.max(0, Math.min(100, Math.round(ratio * 100))) + "%";
  }

  function setBusy(url, isBusy) {
    const ref = rowRefs.get(url);
    if (ref) ref.go.disabled = isBusy;
  }

  function scheduleHlsInfo(entry) {
    if (hlsInfo.has(entry.url)) {
      applyHlsInfo(entry);
      return;
    }
    setStatus(entry.url, "Reading playlist\u2026");
    send("novaVideo:resolveHls", { url: entry.url }).then(function (res) {
      hlsInfo.set(entry.url, res);
      applyHlsInfo(entry);
    });
  }

  function applyHlsInfo(entry) {
    const res = hlsInfo.get(entry.url);
    const ref = rowRefs.get(entry.url);
    if (!res || !ref) return;
    if (!res.ok) {
      setStatus(entry.url, "Playlist error: " + (res.error || "unknown"), true);
      return;
    }
    if (res.type === "master") {
      ref.select.innerHTML = "";
      for (const variant of res.variants) {
        const opt = document.createElement("option");
        opt.value = variant.url;
        opt.textContent = variant.name + (variant.bandwidth ? " \u00b7 " + Math.round(variant.bandwidth / 1000) + " kbps" : "");
        ref.select.appendChild(opt);
      }
      setStatus(entry.url, res.variants.length + " qualities available");
    } else {
      const opt = document.createElement("option");
      opt.value = entry.url;
      opt.textContent = "Auto (best)";
      ref.select.appendChild(opt);
      setStatus(entry.url, res.segments.length + " segments");
    }
  }

  function scheduleDashInfo(entry) {
    if (dashInfo.has(entry.url)) {
      applyDashInfo(entry);
      return;
    }
    setStatus(entry.url, "Reading manifest\u2026");
    send("novaVideo:resolveDash", { url: entry.url }).then(function (res) {
      dashInfo.set(entry.url, res);
      applyDashInfo(entry);
    });
  }

  function applyDashInfo(entry) {
    const res = dashInfo.get(entry.url);
    const ref = rowRefs.get(entry.url);
    if (!res || !ref) return;
    if (!res.ok) {
      setStatus(entry.url, "Manifest error: " + (res.error || "unknown"), true);
      return;
    }
    ref.select.innerHTML = "";
    res.reps.forEach(function (rep, index) {
      const opt = document.createElement("option");
      opt.value = String(index);
      const label = [];
      if (rep.height) label.push(rep.height + "p");
      label.push(rep.type === "audio" ? "audio" : "video");
      if (rep.bandwidth) label.push(Math.round(rep.bandwidth / 1000) + " kbps");
      opt.textContent = label.join(" \u00b7 ");
      ref.select.appendChild(opt);
    });
    setStatus(entry.url, "Select track");
  }

  function base64ToBytes(b64) {
    const binary = atob(b64);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
    return bytes;
  }

  function fetchBytes(url) {
    return fetch(url, { credentials: "include" })
      .then(function (res) {
        if (!res.ok) throw new Error("HTTP " + res.status);
        return res.arrayBuffer();
      })
      .then(function (buf) { return new Uint8Array(buf); })
      .catch(function () {
        return send("novaVideo:fetchBinary", { url: url }).then(function (res) {
          if (!res || !res.ok || !res.base64) throw new Error((res && res.error) || "Network request failed");
          return base64ToBytes(res.base64);
        });
      });
  }

  async function downloadSegments(segments, filename, mime, entryUrl) {
    const parts = new Array(segments.length);
    let done = 0;
    let next = 0;
    const workerCount = Math.min(3, segments.length);
    async function worker() {
      for (;;) {
        const index = next++;
        if (index >= segments.length) return;
        parts[index] = await fetchBytes(segments[index]);
        done++;
        setProgress(entryUrl, done / segments.length);
      }
    }
    await Promise.all(Array.from({ length: workerCount }, worker));
    setProgress(entryUrl, null);
    saveBlob(new Blob(parts, { type: mime || "application/octet-stream" }), filename);
  }

  function saveBlob(blob, filename) {
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url;
    link.download = filename;
    link.style.display = "none";
    (document.body || document.documentElement).appendChild(link);
    link.click();
    setTimeout(function () {
      link.remove();
      URL.revokeObjectURL(url);
    }, 120000);
  }

  function guessName(entry, ext) {
    const base = (document.title || "video").replace(/[^\w\- ]+/g, "").trim().slice(0, 60) || "video";
    return base + "." + ext;
  }

  async function startDownload(entry) {
    const ref = rowRefs.get(entry.url);
    if (!ref || ref.go.disabled) return;
    setBusy(entry.url, true);
    setStatus(entry.url, "Starting\u2026");
    try {
      if (entry.kind === "hls") {
        let resolved = await send("novaVideo:resolveHls", { url: ref.select ? ref.select.value : entry.url });
        if (!resolved || !resolved.ok) throw new Error((resolved && resolved.error) || "Could not read playlist");
        if (resolved.type === "master") {
          resolved = await send("novaVideo:resolveHls", { url: resolved.variants[0].url });
          if (!resolved || !resolved.ok) throw new Error((resolved && resolved.error) || "Could not read quality playlist");
        }
        await downloadSegments(resolved.segments, guessName(entry, resolved.hasInit ? "mp4" : "ts"), resolved.hasInit ? "video/mp4" : "video/mp2t", entry.url);
      } else if (entry.kind === "dash") {
        const res = dashInfo.get(entry.url) || (await send("novaVideo:resolveDash", { url: entry.url }));
        if (!res || !res.ok) throw new Error((res && res.error) || "Could not read manifest");
        const idx = ref.select ? parseInt(ref.select.value, 10) || 0 : 0;
        const rep = res.reps[idx] || res.reps[0];
        await downloadSegments(rep.segments, guessName(entry, rep.type === "audio" ? "m4a" : "mp4"), rep.mime || "video/mp4", entry.url);
      } else {
        const filename = guessName(entry, entry.kind === "audio" ? "m4a" : "mp4");
        const nativeRes = await send("novaVideo:directDownload", {
          url: entry.url,
          filename: filename,
          contentType: entry.contentType || "",
          referrer: location.href,
        });
        if (!nativeRes || !nativeRes.ok) {
          const bytes = await fetchBytes(entry.url);
          saveBlob(new Blob([bytes], { type: entry.contentType || "video/mp4" }), filename);
        }
      }
      setStatus(entry.url, "Download started. Check your downloads.");
    } catch (e) {
      setStatus(entry.url, "Failed: " + ((e && e.message) || e), true);
    } finally {
      setBusy(entry.url, false);
      setProgress(entry.url, null);
    }
  }

  function sendYtDlp(extra) {
    return Promise.race([
      send("novaVideo:ytdlp", extra),
      new Promise(function (resolve) { setTimeout(function () { resolve({ ok: false, timeout: true }); }, 6000); }),
    ]);
  }

  function startPump() {
    if (ytdlpPump) return;
    ytdlpPump = setInterval(pumpYtDlp, 1000);
    pumpYtDlp();
  }

  function stopPumpIfIdle() {
    if (ytdlpPump && ytdlpJobs.size === 0) {
      clearInterval(ytdlpPump);
      ytdlpPump = null;
    }
  }

  function pumpYtDlp() {
    if (contextDead || !ytdlpJobs.size) {
      stopPumpIfIdle();
      return;
    }
    if (ytdlpListBusy) return;
    ytdlpListBusy = true;
    sendYtDlp({ action: "list" }).then(function (res) {
      ytdlpListBusy = false;
      if (!res || !res.ok || !Array.isArray(res.jobs)) return;
      for (const nj of res.jobs) {
        const local = nj && nj.url ? ytdlpJobs.get(nj.url) : null;
        if (!local) continue;
        local.id = nj.id;
        local.state = nj.state;
        local.progress = nj.progress;
        local.message = nj.message;
        const ref = rowRefs.get(local.url);
        if (ref) {
          setProgress(local.url, nj.progress);
          setStatus(local.url, nj.message || "Downloading\u2026", nj.state === "error");
        }
        if (nj.state === "done" || nj.state === "canceled" || nj.state === "error") {
          ytdlpJobs.delete(local.url);
          if (ref) {
            ref.go.disabled = false;
            if (ref.cancel) ref.cancel.hidden = true;
          }
        }
      }
      stopPumpIfIdle();
    });
  }

  function restoreYtdlpJobs() {
    sendYtDlp({ action: "list" }).then(function (res) {
      if (!res || !res.ok || !Array.isArray(res.jobs)) return;
      for (const nj of res.jobs) {
        if (nj && nj.url && (nj.state === "running" || nj.state === "starting")) {
          ytdlpJobs.set(nj.url, nj);
        }
      }
      if (ytdlpJobs.size) startPump();
    });
  }

  async function startYtDlp(entry, audioOnly) {
    const job = { id: null, url: entry.url, state: "starting", progress: 0, message: "Starting\u2026" };
    ytdlpJobs.set(entry.url, job);
    setBusy(entry.url, true);
    setStatus(entry.url, "Starting\u2026");
    startPump();
    const res = await sendYtDlp({
      action: "start",
      url: entry.url,
      audioOnly: !!audioOnly,
      title: entry.title || document.title || "",
    });
    if (res && res.ok && res.id) job.id = res.id;
  }

  function cancelYtDlp(entry) {
    const job = ytdlpJobs.get(entry.url);
    if (job && job.id) send("novaVideo:ytdlp", { action: "cancel", id: job.id });
  }

  /* ---------------------------------------------------------------- */
  /* Lifecycle, Prefs & SPA Navigation                                */
  /* ---------------------------------------------------------------- */

  function teardown() {
    contextDead = true;
    instance.beat = 0;
    clearInterval(pollTimer);
    clearInterval(prefsTimer);
    clearInterval(reportTimer);
    clearInterval(ytdlpPump);
    if (observer) observer.disconnect();
    if (io) io.disconnect();
    cornerButtons.clear();
    if (host && host.parentNode) host.parentNode.removeChild(host);
    host = null;
    shadow = null;
  }

  function fetchPrefs() {
    if (contextDead || prefsBusy) return;
    prefsBusy = true;
    send("novaVideo:prefs", {}).then(function (res) {
      prefsBusy = false;
      if (contextDead || !res || !res.ok) return;
      const next = res.downloader !== false;
      if (next !== prefs.downloader) {
        prefs.downloader = next;
        if (!next) {
          for (const v of Array.from(cornerButtons.keys())) removeCornerButton(v);
          if (fallbackBtn) fallbackBtn.hidden = true;
          closePanel();
        } else {
          scanVideos();
          if (IS_TOP) refreshEntries(true);
        }
      }
    });
  }

  let lastHref = location.href;
  function onPossibleSpaNavigation() {
    if (contextDead || location.href === lastHref) return;
    lastHref = location.href;
    entries = [];
    preExtractSent.clear();
    closePanel();
    if (IS_TOP) {
      send("novaVideo:spaNavigate", {}).then(function () {
        refreshEntries(true);
      });
    }
    reportElementsAndPreExtract();
    scanVideos();
  }

  function refreshEntries(force) {
    if (!IS_TOP || contextDead) return;
    heartbeat();
    if (location.href !== lastHref) {
      onPossibleSpaNavigation();
      return;
    }
    send("novaVideo:get", { pageUrl: location.href, pageTitle: document.title || "" }).then(function (res) {
      if (contextDead) return;
      const next = (res && res.ok && Array.isArray(res.entries)) ? res.entries : [];
      const changed = next.length !== entries.length || next.some(function (e, i) { return !entries[i] || entries[i].url !== e.url; });
      entries = next;
      checkFallbackVisibility();
      if (panelOpen && (changed || force)) renderList();
    });
  }

  function boot() {
    buildHost();
    if (typeof IntersectionObserver === "function") {
      io = new IntersectionObserver(function (list) {
        for (const item of list) {
          if (item.isIntersecting) visibleVideos.add(item.target);
          else visibleVideos.delete(item.target);
        }
        positionCornerButtons();
      });
    }
    observer = new MutationObserver(function () {
      scanVideos();
      reportElementsAndPreExtract();
    });
    observer.observe(document.documentElement, { childList: true, subtree: true });

    window.addEventListener("scroll", function () { requestAnimationFrame(positionCornerButtons); }, { capture: true, passive: true });
    window.addEventListener("resize", function () { requestAnimationFrame(positionCornerButtons); }, { passive: true });
    document.addEventListener("fullscreenchange", positionCornerButtons, true);
    document.addEventListener("webkitfullscreenchange", positionCornerButtons, true);
    document.addEventListener("play", function () {
      reportElementsAndPreExtract();
      scanVideos();
    }, true);
    document.addEventListener("loadedmetadata", reportElementsAndPreExtract, true);
    document.addEventListener("loadeddata", reportElementsAndPreExtract, true);
    document.addEventListener("pointerdown", function (e) {
      if (!panelOpen || !host) return;
      const path = typeof e.composedPath === "function" ? e.composedPath() : [];
      if (path.indexOf(panelEl) === -1 && path.indexOf(fallbackBtn) === -1) closePanel();
    }, true);
    document.addEventListener("visibilitychange", function () { if (!document.hidden) fetchPrefs(); });
    window.addEventListener("focus", fetchPrefs);
    window.addEventListener("popstate", onPossibleSpaNavigation);
    window.addEventListener("yt-navigate-finish", onPossibleSpaNavigation);

    fetchPrefs();
    scanVideos();
    reportElementsAndPreExtract();
    if (IS_TOP) refreshEntries(true);
    reportTimer = setInterval(function () {
      reportElementsAndPreExtract();
      scanVideos();
    }, 2200);
    prefsTimer = setInterval(fetchPrefs, 2000);
    if (IS_TOP) pollTimer = setInterval(refreshEntries, 1500);
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", boot, { once: true });
  } else {
    boot();
  }
})();
