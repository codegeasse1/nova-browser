"use strict";

/*
 * Nova Video Player & Downloader - background script.
 *
 * Implements Prism Download Manager's media sniffing, request header/cookie
 * capture, HLS/DASH classification, 206 Content-Range sizing, URL deduplication,
 * video-site rules, account-lock safety, and native yt-dlp / Built-in Player bridge.
 */

const HLS_MIMES = new Set([
  "application/vnd.apple.mpegurl",
  "application/x-mpegurl",
  "audio/mpegurl",
  "audio/x-mpegurl",
]);
const DASH_MIMES = new Set(["application/dash+xml"]);
const SEGMENT_MIMES = new Set(["video/mp2t", "video/iso.segment", "audio/iso.segment"]);
const GENERIC_MIMES = new Set([
  "",
  "application/octet-stream",
  "binary/octet-stream",
  "text/plain",
  "application/binary",
  "application/x-www-form-urlencoded",
]);

const VIDEO_EXTS = new Set(["MP4", "M4V", "WEBM", "MKV", "MOV", "FLV", "AVI", "OGV", "3GP", "WMV"]);
const AUDIO_EXTS = new Set(["MP3", "M4A", "AAC", "OGG", "OGA", "OPUS", "FLAC", "WAV", "WMA"]);
const SEGMENT_EXTS = new Set(["TS", "M4S", "M4F", "CMFV", "CMFA"]);

const MIN_DIRECT_MEDIA_BYTES = 64 * 1024;
const MAX_ENTRIES_PER_TAB = 100;
const REQUEST_TTL_MS = 60 * 1000;
const MAX_REQUEST_CACHE = 400;
const PRE_EXTRACT_TTL_MS = 10 * 60 * 1000;

const NATIVE_APP = "novaVideoYtdlp";

/* Prism's supported video sites (26+ platforms handled via yt-dlp). */
const VIDEO_SITES = [
  "youtube.com",
  "youtu.be",
  "youtube-nocookie.com",
  "vimeo.com",
  "twitch.tv",
  "x.com",
  "twitter.com",
  "instagram.com",
  "tiktok.com",
  "facebook.com",
  "fb.watch",
  "reddit.com",
  "dailymotion.com",
  "soundcloud.com",
  "bilibili.com",
  "rumble.com",
  "streamable.com",
  "bandcamp.com",
  "ted.com",
  "nicovideo.jp",
  "odysee.com",
  "vk.com",
  "vk.ru",
  "vkvideo.ru",
  "ok.ru",
  "linkedin.com",
];

/*
 * Sites that lock accounts if a background probe hits them with session cookies
 * (Prism GHSA-45cq). Never send cookies for passive pre-extraction on these sites.
 */
const ACCOUNT_LOCK_SITES = [
  "instagram.com",
  "threads.com",
  "threads.net",
  "facebook.com",
  "fb.watch",
  "linkedin.com",
  "hotstar.com",
  "jiocinema.com",
  "netflix.com",
  "primevideo.com",
];

function hostOf(url) {
  try {
    return new URL(url).hostname.toLowerCase();
  } catch (e) {
    return "";
  }
}

function hostMatchesList(url, list) {
  const host = hostOf(url);
  if (!host) return false;
  return list.some(function (domain) {
    return host === domain || host.endsWith("." + domain);
  });
}

function locksAccount(url) {
  return !!url && hostMatchesList(url, ACCOUNT_LOCK_SITES);
}

function isVideoSite(url) {
  if (!url) return false;
  return hostMatchesList(url, VIDEO_SITES);
}

function siteLabel(url) {
  const h = hostOf(url).replace(/^(www|m|mobile)\./, "");
  if (!h) return "Video";
  if (h.endsWith("youtube.com") || h === "youtu.be" || h.endsWith("youtube-nocookie.com")) return "YouTube";
  if (h.endsWith("vimeo.com")) return "Vimeo";
  if (h.endsWith("dailymotion.com")) return "Dailymotion";
  if (h.endsWith("facebook.com") || h === "fb.watch") return "Facebook";
  if (h.endsWith("instagram.com")) return "Instagram";
  if (h === "x.com" || h.endsWith("twitter.com")) return "X";
  if (h.endsWith("tiktok.com")) return "TikTok";
  if (h.endsWith("reddit.com")) return "Reddit";
  if (h.endsWith("twitch.tv")) return "Twitch";
  if (h.endsWith("soundcloud.com")) return "SoundCloud";
  if (h.endsWith("bilibili.com")) return "Bilibili";
  if (h.endsWith("linkedin.com")) return "LinkedIn";
  if (h.endsWith("rumble.com")) return "Rumble";
  if (h.endsWith("vk.com") || h.endsWith("vk.ru") || h.endsWith("vkvideo.ru")) return "VK";
  return h;
}

/* ------------------------------------------------------------------ */
/* Prism Request Header & Cookie Tracking                              */
/* ------------------------------------------------------------------ */

const reqById = new Map();
const reqByUrl = new Map();

function rememberReq(info) {
  reqByUrl.delete(info.url);
  reqByUrl.set(info.url, info);
  if (reqByUrl.size > MAX_REQUEST_CACHE) {
    const cutoff = Date.now() - REQUEST_TTL_MS;
    for (const [k, v] of reqByUrl) {
      if (reqByUrl.size <= MAX_REQUEST_CACHE * 0.75 && v.ts >= cutoff) break;
      reqByUrl.delete(k);
    }
  }
}

function headerValue(headers, name) {
  if (!headers) return null;
  const lc = name.toLowerCase();
  for (const h of headers) {
    if (h.name && h.name.toLowerCase() === lc) return h.value || null;
  }
  return null;
}

const SNIFF_TYPES = ["main_frame", "sub_frame", "media", "xmlhttprequest", "other", "object"];

if (browser.webRequest && browser.webRequest.onSendHeaders) {
  browser.webRequest.onSendHeaders.addListener(
    function (details) {
      const prev = reqById.get(details.requestId);
      const info = {
        requestId: details.requestId,
        url: details.url,
        originalUrl: prev ? prev.originalUrl || prev.url : undefined,
        tabId: details.tabId,
        referer: headerValue(details.requestHeaders, "referer"),
        origin: headerValue(details.requestHeaders, "origin"),
        cookie: headerValue(details.requestHeaders, "cookie"),
        ts: Date.now(),
      };
      reqById.set(details.requestId, info);
      rememberReq(info);
    },
    { urls: ["<all_urls>"], types: SNIFF_TYPES },
    ["requestHeaders"]
  );

  const cleanupReq = function (d) {
    setTimeout(function () {
      reqById.delete(d.requestId);
    }, 5000);
  };
  browser.webRequest.onCompleted.addListener(cleanupReq, { urls: ["<all_urls>"], types: SNIFF_TYPES });
  browser.webRequest.onErrorOccurred.addListener(cleanupReq, { urls: ["<all_urls>"], types: SNIFF_TYPES });
}

function parseCookiePairs(header) {
  if (!header) return [];
  return header
    .split(";")
    .map(function (p) { return p.trim(); })
    .filter(Boolean)
    .map(function (p) {
      const eq = p.indexOf("=");
      return eq < 0 ? ["", p] : [p.slice(0, eq).trim(), p.slice(eq + 1).trim()];
    });
}

function mergeCookieHeaders(sent, store) {
  const out = parseCookiePairs(sent);
  const names = new Set(out.map(function (p) { return p[0]; }));
  for (const [n, v] of parseCookiePairs(store)) {
    if (!names.has(n)) {
      out.push([n, v]);
      names.add(n);
    }
  }
  return out.map(function (p) { return p[0] ? p[0] + "=" + p[1] : p[1]; }).join("; ");
}

async function cookieHeaderFor(url, incognito, passive) {
  if (!url || !/^https?:/i.test(url)) return "";
  if (passive && locksAccount(url)) return "";
  const recent = reqByUrl.get(url);
  const sent = recent && Date.now() - recent.ts <= REQUEST_TTL_MS ? recent.cookie : undefined;
  let fromStore = "";
  if (browser.cookies && typeof browser.cookies.getAll === "function") {
    try {
      let storeId;
      if (incognito && typeof browser.cookies.getAllCookieStores === "function") {
        const stores = await browser.cookies.getAllCookieStores();
        const priv = stores.find(function (s) { return s.incognito || s.id === "firefox-private" || s.id === "1"; });
        if (priv) storeId = priv.id;
      }
      const details = storeId ? { url: url, storeId: storeId } : { url: url };
      const stored = await browser.cookies.getAll(details);
      stored.sort(function (a, b) {
        return ((b.path && b.path.length) || 0) - ((a.path && a.path.length) || 0);
      });
      fromStore = stored.map(function (c) {
        return c.name ? c.name + "=" + c.value : c.value;
      }).join("; ");
    } catch (e) {
      /* ignore cookie read errors */
    }
  }
  return mergeCookieHeaders(sent, fromStore);
}

/* ------------------------------------------------------------------ */
/* Prism Media Classification & Sniffing                               */
/* ------------------------------------------------------------------ */

function fileExtension(url) {
  try {
    const u = new URL(url);
    const last = u.pathname.split("/").filter(Boolean).pop() || "";
    const dot = last.lastIndexOf(".");
    if (dot <= 0 || dot === last.length - 1) return "";
    const ext = last.slice(dot + 1);
    return /^[a-z0-9]{1,10}$/i.test(ext) ? ext.toUpperCase() : "";
  } catch (e) {
    return "";
  }
}

function isIgnoredMediaUrl(url) {
  try {
    const u = new URL(url);
    return u.hostname.endsWith("googlevideo.com") || u.protocol === "blob:" || u.protocol === "data:";
  } catch (e) {
    return true;
  }
}

function classifyMedia(url, contentType, resourceType) {
  const mime = (contentType || "").split(";")[0].trim().toLowerCase();
  const ext = fileExtension(url);
  if (HLS_MIMES.has(mime) || ((ext === "M3U8" || ext === "M3U") && (GENERIC_MIMES.has(mime) || mime.includes("mpegurl")))) {
    return "hls";
  }
  if (DASH_MIMES.has(mime) || (ext === "MPD" && (GENERIC_MIMES.has(mime) || mime.endsWith("xml")))) {
    return "dash";
  }
  if (SEGMENT_MIMES.has(mime) || SEGMENT_EXTS.has(ext)) {
    if (mime.startsWith("text/html") || mime.startsWith("image/")) return null;
    return "segment";
  }
  if (mime.startsWith("video/")) return "video";
  if (mime.startsWith("audio/")) return "audio";
  if (GENERIC_MIMES.has(mime) || (resourceType === "media" && !mime.startsWith("text/"))) {
    if (VIDEO_EXTS.has(ext)) return "video";
    if (AUDIO_EXTS.has(ext)) return "audio";
  }
  return null;
}

function mediaKey(url) {
  try {
    const u = new URL(url);
    u.hash = "";
    ["range", "bytes", "rn", "rbuf", "bytestart", "byteend", "_"].forEach(function (p) {
      u.searchParams.delete(p);
    });
    return u.toString();
  } catch (e) {
    return url;
  }
}

function totalSize(status, contentLength, contentRange) {
  if (status === 206 && contentRange) {
    const m = /\/(\d+)\s*$/.exec(contentRange);
    if (m) return Number(m[1]);
  }
  if (contentLength && /^\d+$/.test(contentLength.trim())) {
    const n = Number(contentLength);
    return n > 0 ? n : null;
  }
  return null;
}

function qualityFromUrl(url) {
  let s = url;
  try {
    s = decodeURIComponent(url);
  } catch (e) {
    /* keep raw */
  }
  const m = /(?:^|[^0-9])(2160|1440|1080|720|540|480|360|240|144)p?(?:[^0-9]|$)/i.exec(s) ||
    /(?:^|[^0-9a-z])([1-9][0-9]{2,3})p(?:[^0-9a-z]|$)/i.exec(s);
  if (m) return m[1] + "p";
  if (/(?:^|[^a-z])(4k|uhd)(?:[^a-z]|$)/i.test(s)) return "2160p";
  return "";
}

function qualityHeight(label) {
  const m = /^(\d+)p/i.exec(label || "");
  return m ? parseInt(m[1], 10) || 0 : 0;
}

/** tabId -> Map(mediaKey -> entry) */
const tabMedia = new Map();
/** tabId -> Map(frameKey -> { pageUrl, title, elements }) */
const tabElements = new Map();
/** tabId -> last main URL (without #hash) */
const tabPages = new Map();
/** url -> timestamp of recent preExtract */
const preExtracted = new Map();

function getTabMap(tabId) {
  let map = tabMedia.get(tabId);
  if (!map) {
    map = new Map();
    tabMedia.set(tabId, map);
  }
  return map;
}

function getElementMap(tabId) {
  let map = tabElements.get(tabId);
  if (!map) {
    map = new Map();
    tabElements.set(tabId, map);
  }
  return map;
}

function clearTab(tabId) {
  tabMedia.delete(tabId);
  tabElements.delete(tabId);
}

const KIND_RANK = { ytdlp: 6, hls: 5, dash: 4, video: 3, audio: 2, segment: 1 };

function addSniffedEntry(tabId, item) {
  if (!item || !item.url) return;
  const map = getTabMap(tabId);
  let hasManifest = false;
  for (const existing of map.values()) {
    if (existing.kind === "hls" || existing.kind === "dash") {
      hasManifest = true;
      break;
    }
  }
  if (item.kind === "segment" && hasManifest) return;
  if (item.kind !== "hls" && item.kind !== "dash" && item.contentLength && item.contentLength < MIN_DIRECT_MEDIA_BYTES) {
    return;
  }

  const key = mediaKey(item.url);
  const prev = map.get(key);
  if (prev) {
    if (KIND_RANK[item.kind] > KIND_RANK[prev.kind]) prev.kind = item.kind;
    if (item.contentType) prev.contentType = item.contentType;
    if ((item.contentLength || 0) > (prev.contentLength || 0)) prev.contentLength = item.contentLength;
    if (item.headers && Object.keys(item.headers).length) prev.headers = Object.assign({}, prev.headers || {}, item.headers);
    if (item.quality && !prev.quality) prev.quality = item.quality;
    prev.ts = Date.now();
    return;
  }

  if (item.kind === "hls" || item.kind === "dash") {
    for (const [k, v] of map) {
      if (v.kind === "segment") map.delete(k);
    }
  }

  item.key = key;
  item.ts = Date.now();
  map.set(key, item);
  if (map.size > MAX_ENTRIES_PER_TAB) {
    let oldestKey = null;
    let oldest = Infinity;
    for (const [k, v] of map) {
      if (v.ts < oldest) {
        oldest = v.ts;
        oldestKey = k;
      }
    }
    if (oldestKey) map.delete(oldestKey);
  }
}

browser.webRequest.onBeforeRequest.addListener(
  function (details) {
    if (details.tabId < 0) return;
    if (details.type === "main_frame") {
      tabPages.set(details.tabId, details.url.split("#")[0]);
      clearTab(details.tabId);
      return;
    }
    if (isIgnoredMediaUrl(details.url)) return;
    const kind = classifyMedia(details.url, null, details.type);
    if (!kind || kind === "segment") return;
    addSniffedEntry(details.tabId, {
      url: details.url,
      kind: kind,
      quality: qualityFromUrl(details.url),
    });
  },
  { urls: ["<all_urls>"], types: SNIFF_TYPES }
);

browser.webRequest.onHeadersReceived.addListener(
  function (details) {
    if (details.tabId < 0 || details.statusCode < 200 || details.statusCode >= 400) return;
    if (isIgnoredMediaUrl(details.url)) return;
    const contentType = headerValue(details.responseHeaders, "content-type");
    const kind = classifyMedia(details.url, contentType, details.type);
    if (!kind) return;
    const size = totalSize(
      details.statusCode,
      headerValue(details.responseHeaders, "content-length"),
      headerValue(details.responseHeaders, "content-range")
    );
    const req = reqById.get(details.requestId);
    const headers = {};
    if (req && req.referer) headers.Referer = req.referer;
    if (req && req.origin) headers.Origin = req.origin;
    addSniffedEntry(details.tabId, {
      url: details.url,
      kind: kind,
      contentType: contentType ? contentType.split(";")[0].trim() : null,
      contentLength: size,
      quality: qualityFromUrl(details.url),
      headers: Object.keys(headers).length ? headers : null,
      frameUrl: details.documentUrl || details.originUrl || (req && req.referer) || null,
    });
  },
  { urls: ["<all_urls>"], types: SNIFF_TYPES },
  ["responseHeaders"]
);

if (browser.tabs && browser.tabs.onUpdated) {
  browser.tabs.onUpdated.addListener(function (tabId, changeInfo) {
    if (changeInfo.url) {
      const next = changeInfo.url.split("#")[0];
      const prev = tabPages.get(tabId);
      tabPages.set(tabId, next);
      if (prev && prev !== next) clearTab(tabId);
    }
  });
}

browser.tabs.onRemoved.addListener(function (tabId) {
  clearTab(tabId);
  tabPages.delete(tabId);
});

/* ------------------------------------------------------------------ */
/* HLS & DASH Playlist Parsing                                         */
/* ------------------------------------------------------------------ */

function absUrl(uri, base) {
  try {
    return new URL(uri, base).href;
  } catch (e) {
    return uri;
  }
}

function parseAttrs(str) {
  const out = {};
  const re = /([A-Za-z0-9_.-]+)\s*=\s*("[^"]*"|[^,]*)/g;
  let m;
  while ((m = re.exec(str))) {
    let value = m[2];
    if (value.length >= 2 && value[0] === '"' && value[value.length - 1] === '"') {
      value = value.slice(1, -1);
    }
    out[m[1].toUpperCase()] = value.trim();
  }
  return out;
}

function hlsVariantName(attrs) {
  if (attrs.RESOLUTION) {
    const parts = attrs.RESOLUTION.toLowerCase().split("x");
    if (parts.length === 2) {
      const w = parseInt(parts[0], 10) || 0;
      const h = parseInt(parts[1], 10) || 0;
      const shortSide = w && h ? Math.min(w, h) : h;
      if (shortSide >= 720) return shortSide + "p HD";
      if (shortSide > 0) return shortSide + "p";
    }
  }
  if (attrs.NAME) return attrs.NAME;
  if (attrs.BANDWIDTH) return Math.round(parseInt(attrs.BANDWIDTH, 10) / 1000) + " kbps";
  return "Stream";
}

function parseHlsMaster(text, base) {
  const lines = text.split(/\r?\n/);
  const variants = [];
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (!line.startsWith("#EXT-X-STREAM-INF:")) continue;
    const attrs = parseAttrs(line.slice("#EXT-X-STREAM-INF:".length));
    let uri = "";
    for (let j = i + 1; j < lines.length; j++) {
      const next = lines[j].trim();
      if (!next) continue;
      if (next.startsWith("#")) break;
      uri = next;
      break;
    }
    if (!uri) continue;
    let height = 0;
    if (attrs.RESOLUTION && attrs.RESOLUTION.indexOf("x") > -1) {
      const p = attrs.RESOLUTION.toLowerCase().split("x");
      const w = parseInt(p[0], 10) || 0;
      const h = parseInt(p[1], 10) || 0;
      height = w && h ? Math.min(w, h) : h;
    }
    variants.push({
      url: absUrl(uri, base),
      bandwidth: parseInt(attrs.BANDWIDTH, 10) || 0,
      resolution: attrs.RESOLUTION || "",
      height: height,
      name: hlsVariantName(attrs),
    });
  }
  variants.sort(function (a, b) {
    return b.height - a.height || b.bandwidth - a.bandwidth;
  });
  return variants;
}

function parseHlsMedia(text, base) {
  const lines = text.split(/\r?\n/);
  const segments = [];
  let hasInit = false;
  let encrypted = false;
  let duration = 0;
  for (const raw of lines) {
    const line = raw.trim();
    if (!line) continue;
    if (line.startsWith("#EXTINF:")) {
      duration += parseFloat(line.slice("#EXTINF:".length)) || 0;
      continue;
    }
    if (line.startsWith("#EXT-X-MAP:")) {
      const attrs = parseAttrs(line.slice("#EXT-X-MAP:".length));
      if (attrs.URI) {
        segments.push(absUrl(attrs.URI, base));
        hasInit = true;
      }
      continue;
    }
    if (line.startsWith("#EXT-X-KEY:")) {
      const attrs = parseAttrs(line.slice("#EXT-X-KEY:".length));
      if (attrs.METHOD && attrs.METHOD.toUpperCase() !== "NONE") encrypted = true;
      continue;
    }
    if (line.startsWith("#")) continue;
    segments.push(absUrl(line, base));
  }
  return { segments, hasInit, encrypted, duration };
}

function resolveHls(url) {
  return fetch(url, { credentials: "include" })
    .then(function (res) {
      if (!res.ok) throw new Error("HTTP " + res.status);
      return res.text().then(function (text) {
        const base = res.url || url;
        if (/#EXT-X-STREAM-INF:/.test(text)) {
          const variants = parseHlsMaster(text, base);
          if (variants.length) return { ok: true, type: "master", variants };
        }
        const media = parseHlsMedia(text, base);
        if (!media.segments.length) throw new Error("No segments found in playlist");
        return {
          ok: true,
          type: "media",
          segments: media.segments,
          hasInit: media.hasInit,
          encrypted: media.encrypted,
          duration: media.duration,
        };
      });
    })
    .catch(function (e) {
      return { ok: false, error: String((e && e.message) || e) };
    });
}

function mimeToType(mime) {
  if (!mime) return "";
  const lc = mime.toLowerCase();
  if (lc.startsWith("video/")) return "video";
  if (lc.startsWith("audio/")) return "audio";
  return "";
}

function childByName(el, name) {
  if (!el) return null;
  const kids = el.children || [];
  for (let i = 0; i < kids.length; i++) {
    if (kids[i].localName === name) return kids[i];
  }
  return null;
}

function textOf(el) {
  return el && el.textContent ? el.textContent.trim() : "";
}

function fillTemplate(tpl, values) {
  return tpl.replace(/\$(\w+)\$|(\$\$)/g, function (all, name) {
    if (all === "$$") return "$";
    if (!name) return all;
    const key = name.toUpperCase();
    if (key === "REPRESENTATIONID") return values.representationId || "";
    if (key === "BANDWIDTH") return String(values.bandwidth || "");
    if (key === "NUMBER") return String(values.number == null ? "" : values.number);
    if (key === "TIME") return String(values.time == null ? "" : values.time);
    return all;
  });
}

function dashSegmentsFromTemplate(template, base, values, totalDuration, timescale) {
  const out = [];
  const initUrl = template.getAttribute("initialization");
  if (initUrl) out.push(absUrl(fillTemplate(initUrl, values), base));
  const mediaTpl = template.getAttribute("media");
  if (!mediaTpl) return { segments: out, hasInit: !!initUrl };

  const timeline = childByName(template, "SegmentTimeline");
  if (timeline) {
    let time = 0;
    const ss = timeline.children || [];
    for (let i = 0; i < ss.length; i++) {
      if (ss[i].localName !== "S") continue;
      const t = ss[i].getAttribute("t");
      if (t != null) time = parseInt(t, 10) || 0;
      const d = parseInt(ss[i].getAttribute("d") || "0", 10) || 0;
      const r = parseInt(ss[i].getAttribute("r") || "0", 10) || 0;
      for (let k = 0; k <= r; k++) {
        out.push(absUrl(fillTemplate(mediaTpl, Object.assign({ time }, values)), base));
        time += d;
      }
    }
    return { segments: out, hasInit: !!initUrl };
  }

  const duration = parseInt(template.getAttribute("duration") || "0", 10) || 0;
  const scale = parseInt(template.getAttribute("timescale") || timescale || "1", 10) || 1;
  const startNumber = parseInt(template.getAttribute("startNumber") || "1", 10) || 1;
  if (!duration || !totalDuration) return { segments: out, hasInit: !!initUrl, incomplete: true };
  const segDuration = duration / scale;
  const count = Math.max(1, Math.ceil(totalDuration / segDuration));
  for (let i = 0; i < count && i < 20000; i++) {
    out.push(absUrl(fillTemplate(mediaTpl, Object.assign({ number: startNumber + i }, values)), base));
  }
  return { segments: out, hasInit: !!initUrl };
}

function dashSegmentsFromList(list, base, values) {
  const out = [];
  const init = childByName(list, "Initialization");
  if (init && (init.getAttribute("sourceURL") || init.getAttribute("media"))) {
    out.push(absUrl(fillTemplate(init.getAttribute("sourceURL") || init.getAttribute("media"), values), base));
  }
  const urls = list.children || [];
  for (let i = 0; i < urls.length; i++) {
    if (urls[i].localName !== "SegmentURL") continue;
    const media = urls[i].getAttribute("media");
    if (media) out.push(absUrl(fillTemplate(media, values), base));
  }
  return { segments: out, hasInit: out.length > 0 };
}

function parseDuration(value) {
  if (!value) return 0;
  const m = /^P(?:(\d+)D)?T?(?:(\d+)H)?(?:(\d+)M)?(?:([\d.]+)S)?$/.exec(value);
  if (!m) return 0;
  return (parseInt(m[1] || "0", 10) * 86400) +
    (parseInt(m[2] || "0", 10) * 3600) +
    (parseInt(m[3] || "0", 10) * 60) +
    parseFloat(m[4] || "0");
}

function parseDashMpd(text, url) {
  const doc = new DOMParser().parseFromString(text, "application/xml");
  if (doc.getElementsByTagName("parsererror").length) return { ok: false, error: "Invalid MPD document" };
  const mpd = doc.documentElement;
  if (!mpd || mpd.localName !== "MPD") return { ok: false, error: "Not an MPD document" };

  const totalDuration = parseDuration(mpd.getAttribute("mediaPresentationDuration"));
  const reps = [];
  const mpdBaseEl = childByName(mpd, "BaseURL");
  const rootBase = mpdBaseEl ? absUrl(textOf(mpdBaseEl), url) : url;
  const periods = doc.getElementsByTagName("Period");
  const period = periods.length ? periods[0] : null;
  const periodBaseEl = period ? childByName(period, "BaseURL") : null;
  const periodBase = periodBaseEl ? absUrl(textOf(periodBaseEl), rootBase) : rootBase;

  const adaptSets = doc.getElementsByTagName("AdaptationSet");
  for (let a = 0; a < adaptSets.length; a++) {
    const as = adaptSets[a];
    const asMime = as.getAttribute("mimeType") || "";
    const asType = as.getAttribute("contentType") || mimeToType(asMime);
    const asBaseEl = childByName(as, "BaseURL");
    const asBase = asBaseEl ? absUrl(textOf(asBaseEl), periodBase) : periodBase;
    const asTemplate = childByName(as, "SegmentTemplate");
    const asList = childByName(as, "SegmentList");
    const list = [];
    for (let i = 0; i < as.children.length; i++) {
      if (as.children[i].localName === "Representation") list.push(as.children[i]);
    }
    for (const rep of list) {
      const mime = rep.getAttribute("mimeType") || asMime;
      const type = rep.getAttribute("contentType") || asType || mimeToType(mime);
      const repBaseEl = childByName(rep, "BaseURL");
      const repBase = repBaseEl ? absUrl(textOf(repBaseEl), asBase) : asBase;
      const values = {
        representationId: rep.getAttribute("id") || "",
        bandwidth: parseInt(rep.getAttribute("bandwidth") || as.getAttribute("bandwidth") || "0", 10) || 0,
      };
      const template = childByName(rep, "SegmentTemplate") || asTemplate;
      const segList = childByName(rep, "SegmentList") || asList;
      const timescale = (template && template.getAttribute("timescale")) || (asTemplate && asTemplate.getAttribute("timescale")) || "1";
      let result = null;
      if (template) result = dashSegmentsFromTemplate(template, repBase, values, totalDuration, timescale);
      else if (segList) result = dashSegmentsFromList(segList, repBase, values);
      const baseMeta = {
        id: values.representationId || "",
        type: type || "video",
        mime: mime || "",
        codecs: rep.getAttribute("codecs") || as.getAttribute("codecs") || "",
        bandwidth: values.bandwidth,
        width: parseInt(rep.getAttribute("width") || as.getAttribute("width") || "0", 10) || 0,
        height: parseInt(rep.getAttribute("height") || as.getAttribute("height") || "0", 10) || 0,
      };
      if (result && result.segments && result.segments.length) {
        reps.push(Object.assign(baseMeta, { segments: result.segments, hasInit: !!result.hasInit, incomplete: !!result.incomplete, single: false }));
      } else {
        reps.push(Object.assign(baseMeta, { segments: [repBase], hasInit: false, incomplete: false, single: true }));
      }
    }
  }
  if (!reps.length) return { ok: false, error: "No downloadable representations found" };
  reps.sort(function (a, b) {
    const rank = { video: 2, audio: 1 };
    return (rank[b.type] || 0) - (rank[a.type] || 0) || b.bandwidth - a.bandwidth;
  });
  return { ok: true, reps };
}

function bytesToBase64(bytes) {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

function fetchBinary(url) {
  return fetch(url, { credentials: "include" })
    .then(function (res) {
      if (!res.ok) throw new Error("HTTP " + res.status);
      return res.arrayBuffer().then(function (buf) {
        return { ok: true, base64: bytesToBase64(new Uint8Array(buf)) };
      });
    })
    .catch(function (e) {
      return { ok: false, error: String((e && e.message) || e) };
    });
}

/* ------------------------------------------------------------------ */
/* Native Bridge & Player Stream Resolution                            */
/* ------------------------------------------------------------------ */

function normaliseNative(res) {
  if (typeof res === "string") {
    try {
      return JSON.parse(res);
    } catch (e) {
      return { ok: false, error: res || "bad response" };
    }
  }
  return res || { ok: false, error: "no response" };
}

function nativeWithTimeout(payload, ms) {
  return new Promise(function (resolve) {
    let settled = false;
    const timer = setTimeout(function () {
      if (settled) return;
      settled = true;
      resolve({ ok: false, timeout: true, error: "The downloader took too long to respond." });
    }, ms);
    if (!browser.runtime || typeof browser.runtime.sendNativeMessage !== "function") {
      settled = true;
      clearTimeout(timer);
      resolve({ ok: false, error: "No native bridge" });
      return;
    }
    browser.runtime.sendNativeMessage(NATIVE_APP, payload).then(function (res) {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(normaliseNative(res));
    }).catch(function (e) {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve({ ok: false, error: String((e && e.message) || e) });
    });
  });
}

let nativeWarm = false;
async function warmNativeBridge(attempt) {
  if (nativeWarm) return;
  const res = await nativeWithTimeout({ action: "ping", url: "", audioOnly: false }, 8000);
  if (res && res.ok) {
    nativeWarm = true;
    return;
  }
  if (attempt < 30) {
    setTimeout(function () { warmNativeBridge(attempt + 1); }, 2000);
  }
}
warmNativeBridge(0);

function collectEntries(tabId, pageUrl, pageTitle) {
  const out = [];
  if (isVideoSite(pageUrl)) {
    out.push({
      url: pageUrl,
      kind: "ytdlp",
      ytdlp: true,
      site: siteLabel(pageUrl),
      title: pageTitle || siteLabel(pageUrl),
      contentLength: 0,
    });
  }
  const map = tabMedia.get(tabId);
  if (map) {
    for (const entry of map.values()) {
      if (entry.kind !== "segment") out.push(entry);
    }
  }
  const elements = tabElements.get(tabId);
  if (elements) {
    for (const report of elements.values()) {
      for (const el of report.elements) {
        if (out.some(function (e) { return e.url === el.url; })) continue;
        const kind = el.tag === "audio" || classifyMedia(el.url, null, "media") === "audio" ? "audio" : "video";
        out.push({
          url: el.url,
          kind: classifyMedia(el.url, null, "media") || kind,
          fromElement: true,
          width: el.width || 0,
          height: el.height || 0,
          duration: el.duration || 0,
          pageUrl: report.pageUrl,
          title: report.title,
        });
      }
    }
  }
  out.sort(function (a, b) {
    const t = (KIND_RANK[b.kind] || 0) - (KIND_RANK[a.kind] || 0);
    if (t) return t;
    return (b.contentLength || 0) - (a.contentLength || 0);
  });
  return out;
}

function buildPlayerStreams(tabId, msg) {
  const sniffed = tabMedia.get(tabId);
  const byKey = new Map();
  if (sniffed) {
    for (const item of sniffed.values()) {
      if (item.kind !== "segment") byKey.set(item.key || mediaKey(item.url), item);
    }
  }

  const out = [];
  const seenUrls = new Set();
  const pushStream = function (item, priority) {
    if (!item || !item.url || seenUrls.has(item.url)) return;
    if (isIgnoredMediaUrl(item.url)) return;
    seenUrls.add(item.url);
    const kind = item.kind || classifyMedia(item.url, item.contentType, "media") || "video";
    const quality = item.quality || qualityFromUrl(item.url);
    const label = quality || (kind === "hls" ? "Auto (HLS)" : kind === "dash" ? "Auto (DASH)" : kind === "audio" ? "Audio" : "Direct Video");
    const detail = [
      kind === "hls" ? "HLS" : kind === "dash" ? "DASH" : "MP4",
      item.contentLength ? Math.round(item.contentLength / (1024 * 1024)) + " MB" : "",
    ].filter(Boolean).join(" · ");
    out.push({
      id: "s:" + out.length,
      label: label,
      detail: detail,
      kind: kind,
      url: item.url,
      headers: item.headers || (msg.pageUrl ? { Referer: msg.pageUrl } : {}),
      height: qualityHeight(quality),
      isAudioOnly: kind === "audio",
      _priority: priority,
    });
  };

  // 1. Element's own sources first (Prism elementMedia priority).
  const elSources = Array.isArray(msg.elementSources) ? msg.elementSources : [];
  for (const s of elSources) {
    if (!s || !s.url) continue;
    const hit = byKey.get(mediaKey(s.url));
    if (hit) {
      pushStream(hit, 100);
    } else {
      pushStream({
        url: s.url,
        kind: classifyMedia(s.url, s.type, "media") || "video",
        contentType: s.type || null,
        quality: qualityFromUrl(s.url),
        headers: msg.pageUrl ? { Referer: msg.pageUrl } : null,
      }, 90);
    }
  }

  // 2. Meta sources (og:video / twitter:player:stream / JSON-LD).
  const metaSources = Array.isArray(msg.metaSources) ? msg.metaSources : [];
  for (const mUrl of metaSources) {
    if (!mUrl) continue;
    pushStream({
      url: mUrl,
      kind: classifyMedia(mUrl, null, "media") || "video",
      quality: qualityFromUrl(mUrl),
      headers: msg.pageUrl ? { Referer: msg.pageUrl } : null,
    }, 70);
  }

  // 3. Sniffed streams on this tab (manifests before progressive files).
  if (sniffed) {
    const rest = Array.from(sniffed.values()).filter(function (m) { return m.kind !== "segment"; });
    rest.sort(function (a, b) {
      return (KIND_RANK[b.kind] || 0) - (KIND_RANK[a.kind] || 0) ||
        qualityHeight(b.quality) - qualityHeight(a.quality) ||
        (b.contentLength || 0) - (a.contentLength || 0);
    });
    for (const item of rest) pushStream(item, 50);
  }

  out.sort(function (a, b) {
    return b._priority - a._priority || b.height - a.height;
  });
  return out;
}

const ytdlpJobs = new Map();
const YTDLP_JOB_TTL_MS = 6 * 60 * 60 * 1000;

function pruneYtdlpJobs() {
  const cutoff = Date.now() - YTDLP_JOB_TTL_MS;
  ytdlpJobs.forEach(function (info, id) {
    if (!info || info.startedAt < cutoff) ytdlpJobs.delete(id);
  });
}

async function callNativeYtdlp(message, tabId, sender) {
  const action = message.action || "start";
  const incognito = !!(sender && sender.tab && sender.tab.incognito);
  const cookies = action === "start" && message.url ? await cookieHeaderFor(message.url, incognito, false) : "";
  const payload = {
    action: action,
    url: message.url || "",
    audioOnly: !!message.audioOnly,
    title: message.title || "",
    cookies: cookies,
    referer: (sender && sender.tab && sender.tab.url) || message.url || "",
    userAgent: navigator.userAgent || "",
    private: incognito,
  };
  if (message.id) payload.id = message.id;
  const res = await nativeWithTimeout(payload, 8000);
  if (res.ok && action === "start" && res.id) {
    pruneYtdlpJobs();
    ytdlpJobs.set(res.id, {
      url: payload.url,
      tabId: typeof tabId === "number" ? tabId : -1,
      audioOnly: payload.audioOnly,
      startedAt: Date.now(),
    });
  }
  return res;
}

async function listNativeYtdlp() {
  const res = await callNativeYtdlp({ action: "list" });
  if (res && res.ok && Array.isArray(res.jobs)) {
    pruneYtdlpJobs();
    res.jobs = res.jobs.map(function (job) {
      const info = job && job.id ? ytdlpJobs.get(job.id) : null;
      if (info) {
        if (!job.url) job.url = info.url;
        job.tabId = info.tabId;
        job.audioOnly = info.audioOnly;
        job.startedAt = info.startedAt;
      }
      return job;
    });
  }
  return res;
}

function tabIdOf(sender) {
  return sender && sender.tab && typeof sender.tab.id === "number" ? sender.tab.id : -1;
}

browser.runtime.onMessage.addListener(function (message, sender) {
  if (!message || typeof message.type !== "string") return;
  const tabId = tabIdOf(sender);
  const incognito = !!(sender && sender.tab && sender.tab.incognito);

  switch (message.type) {
    case "novaVideo:get": {
      return Promise.resolve({
        ok: true,
        entries: collectEntries(tabId, message.pageUrl, message.pageTitle),
      });
    }
    case "novaVideo:spaNavigate": {
      if (tabId >= 0) clearTab(tabId);
      return Promise.resolve({ ok: true });
    }
    case "novaVideo:prefs": {
      return nativeWithTimeout({ action: "prefs" }, 6000).then(function (res) {
        return { ok: true, downloader: !(res && res.ok && res.downloader === false) };
      });
    }
    case "novaVideo:preExtract": {
      const targetUrl = message.postUrl || message.embedUrl || message.pageUrl || "";
      if (!targetUrl || !isVideoSite(targetUrl) || locksAccount(targetUrl)) {
        return Promise.resolve({ ok: true, skipped: true });
      }
      const prevAt = preExtracted.get(targetUrl) || 0;
      if (Date.now() - prevAt < PRE_EXTRACT_TTL_MS) {
        return Promise.resolve({ ok: true, cached: true });
      }
      preExtracted.set(targetUrl, Date.now());
      return cookieHeaderFor(targetUrl, incognito, true).then(function (cookies) {
        return nativeWithTimeout({
          action: "preExtract",
          targetUrl: targetUrl,
          pageUrl: message.pageUrl || targetUrl,
          cookies: cookies,
          referer: message.pageUrl || targetUrl,
          userAgent: navigator.userAgent || "",
        }, 6000);
      });
    }
    case "novaVideo:openPlayer": {
      const targetUrl = message.postUrl || message.embedUrl || message.pageUrl || (sender && sender.tab && sender.tab.url) || "";
      const streams = buildPlayerStreams(tabId, message);
      const videoSite = isVideoSite(targetUrl) || isVideoSite(message.pageUrl);
      const hasPlayable = streams.some(function (s) { return !s.isAudioOnly; });
      const shouldProbeYtdlp = videoSite || !hasPlayable || !!message.hasBlobOnly;
      return cookieHeaderFor(targetUrl, incognito, false).then(function (cookies) {
        return nativeWithTimeout({
          action: "openPlayer",
          pageUrl: message.pageUrl || "",
          targetUrl: targetUrl,
          title: message.title || (sender && sender.tab && sender.tab.title) || siteLabel(targetUrl),
          userAgent: navigator.userAgent || "",
          referer: message.pageUrl || (sender && sender.url) || "",
          cookies: cookies,
          private: incognito,
          isVideoSite: videoSite,
          shouldProbeYtdlp: shouldProbeYtdlp,
          streams: streams,
        }, 6000);
      });
    }
    case "novaVideo:ytdlp": {
      if ((message.action || "start") === "list") return listNativeYtdlp();
      return callNativeYtdlp(message, tabId, sender);
    }
    case "novaVideo:directDownload": {
      return nativeWithTimeout({
        action: "directDownload",
        url: message.url || "",
        filename: message.filename || "",
        contentType: message.contentType || "",
        referrer: message.referrer || "",
        private: incognito,
      }, 6000);
    }
    case "novaVideo:resolveHls": {
      return resolveHls(message.url);
    }
    case "novaVideo:resolveDash": {
      return fetch(message.url, { credentials: "include" })
        .then(function (res) {
          if (!res.ok) throw new Error("HTTP " + res.status);
          return res.text().then(function (text) {
            return parseDashMpd(text, res.url || message.url);
          });
        })
        .catch(function (e) {
          return { ok: false, error: String((e && e.message) || e) };
        });
    }
    case "novaVideo:fetchBinary": {
      return fetchBinary(message.url);
    }
    case "novaVideo:reportElements": {
      if (tabId >= 0) {
        const map = getElementMap(tabId);
        const filtered = Array.isArray(message.elements)
          ? message.elements.filter(function (el) {
              return el && el.url && !String(el.url).startsWith("blob:");
            }).slice(0, 40)
          : [];
        const key = (sender.url || "") + "|" + (message.title || "");
        if (filtered.length) {
          map.set(key, {
            pageUrl: sender.url || "",
            title: message.title || "",
            elements: filtered,
            ts: Date.now(),
          });
        }
      }
      return Promise.resolve({ ok: true });
    }
    default:
      return Promise.resolve({ ok: false, error: "unknown message" });
  }
});
