"use strict";

/*
 * Nova Developer Tools - background script.
 *
 * Tracks per-tab network requests via webRequest and console messages pushed
 * from content.js, opens the Quetta-style devtools.html tab from native menu
 * commands, and proxies inspection actions between devtools.html and the target tab.
 */

const PORT_NAME = "novaDevTools";
const MAX_NET = 400;
const MAX_CONSOLE = 400;

let nativePort = null;

/** tabId -> { requests: Array, byRequestId: Map, startOrigin: number, preserve: boolean, recording: boolean } */
const tabNetwork = new Map();
/** tabId -> { logs: Array, preserve: boolean } */
const tabConsole = new Map();
/** targetTabId -> devtoolsTabId */
const devtoolsTabs = new Map();

function extBaseUrl() {
  return browser.runtime.getURL("");
}

function getNetState(tabId) {
  let state = tabNetwork.get(tabId);
  if (!state) {
    state = {
      requests: [],
      byRequestId: new Map(),
      startOrigin: Date.now(),
      preserve: false,
      recording: true,
    };
    tabNetwork.set(tabId, state);
  }
  return state;
}

function getConsoleState(tabId) {
  let state = tabConsole.get(tabId);
  if (!state) {
    state = { logs: [], preserve: false };
    tabConsole.set(tabId, state);
  }
  return state;
}

function mapReqType(type) {
  switch (type) {
    case "xmlhttprequest":
      return "xhr";
    case "main_frame":
    case "sub_frame":
      return "doc";
    case "stylesheet":
      return "css";
    case "script":
      return "js";
    case "font":
      return "font";
    case "image":
    case "imageset":
      return "img";
    case "media":
      return "media";
    default:
      return "other";
  }
}

function headerLookup(headers, name) {
  if (!headers) return "";
  const target = name.toLowerCase();
  for (const h of headers) {
    if (h.name && h.name.toLowerCase() === target) return h.value || "";
  }
  return "";
}

function shortNameOf(url) {
  try {
    const u = new URL(url);
    const last = u.pathname.split("/").filter(Boolean).pop();
    if (last) return last + (u.search ? u.search : "");
    return u.hostname + u.pathname + u.search;
  } catch (e) {
    return url;
  }
}

/* -------------------------- webRequest tracking -------------------------- */

browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    if (details.tabId < 0) return;
    if (details.url && details.url.startsWith(extBaseUrl())) return;

    const state = getNetState(details.tabId);
    if (details.type === "main_frame" && !state.preserve) {
      state.requests = [];
      state.byRequestId.clear();
      state.startOrigin = Date.now();
      const cState = getConsoleState(details.tabId);
      if (!cState.preserve) cState.logs = [];
    }
    if (!state.recording) return;

    let reqBody = "";
    if (details.requestBody) {
      if (details.requestBody.formData) {
        try {
          reqBody = JSON.stringify(details.requestBody.formData);
        } catch (e) {}
      } else if (details.requestBody.raw && details.requestBody.raw.length) {
        try {
          const dec = new TextDecoder("utf-8");
          reqBody = details.requestBody.raw
            .map((part) => (part.bytes ? dec.decode(part.bytes) : ""))
            .join("")
            .slice(0, 8192);
        } catch (e) {}
      }
    }

    const now = Date.now();
    const entry = {
      id: details.requestId,
      url: details.url,
      name: shortNameOf(details.url),
      method: details.method || "GET",
      type: mapReqType(details.type),
      rawType: details.type || "other",
      initiator: details.originUrl || details.documentUrl || "",
      status: "(pending)",
      statusCode: 0,
      mime: "",
      size: 0,
      startMs: Math.max(0, now - state.startOrigin),
      startTs: now,
      durationMs: 0,
      done: false,
      error: "",
      reqHeaders: [],
      resHeaders: [],
      reqBody: reqBody,
      resPreview: "",
    };

    state.requests.push(entry);
    state.byRequestId.set(details.requestId, entry);
    if (state.requests.length > MAX_NET) {
      const dropped = state.requests.shift();
      if (dropped) state.byRequestId.delete(dropped.id);
    }
  },
  { urls: ["<all_urls>"] },
  ["requestBody"]
);

browser.webRequest.onSendHeaders.addListener(
  (details) => {
    if (details.tabId < 0) return;
    const state = tabNetwork.get(details.tabId);
    if (!state) return;
    const entry = state.byRequestId.get(details.requestId);
    if (entry && details.requestHeaders) {
      entry.reqHeaders = details.requestHeaders.map((h) => ({ name: h.name, value: h.value || "" }));
    }
  },
  { urls: ["<all_urls>"] },
  ["requestHeaders"]
);

browser.webRequest.onHeadersReceived.addListener(
  (details) => {
    if (details.tabId < 0) return;
    const state = tabNetwork.get(details.tabId);
    if (!state) return;
    const entry = state.byRequestId.get(details.requestId);
    if (!entry) return;
    entry.statusCode = details.statusCode || 0;
    entry.status = details.statusCode ? String(details.statusCode) : entry.status;
    if (details.responseHeaders) {
      entry.resHeaders = details.responseHeaders.map((h) => ({ name: h.name, value: h.value || "" }));
      entry.mime = headerLookup(details.responseHeaders, "content-type").split(";")[0].trim();
      const len = parseInt(headerLookup(details.responseHeaders, "content-length"), 10);
      if (len > 0) entry.size = len;
    }
  },
  { urls: ["<all_urls>"] },
  ["responseHeaders"]
);

browser.webRequest.onCompleted.addListener(
  (details) => {
    if (details.tabId < 0) return;
    const state = tabNetwork.get(details.tabId);
    if (!state) return;
    const entry = state.byRequestId.get(details.requestId);
    if (!entry) return;
    entry.done = true;
    entry.statusCode = details.statusCode || entry.statusCode;
    entry.status = details.fromCache
      ? String(entry.statusCode || 200) + " (cache)"
      : String(entry.statusCode || 200);
    entry.durationMs = Math.max(1, Date.now() - entry.startTs);
  },
  { urls: ["<all_urls>"] }
);

browser.webRequest.onErrorOccurred.addListener(
  (details) => {
    if (details.tabId < 0) return;
    const state = tabNetwork.get(details.tabId);
    if (!state) return;
    const entry = state.byRequestId.get(details.requestId);
    if (!entry) return;
    entry.done = true;
    entry.error = details.error || "failed";
    entry.status = "(failed)";
    entry.durationMs = Math.max(1, Date.now() - entry.startTs);
  },
  { urls: ["<all_urls>"] }
);

browser.tabs.onRemoved.addListener((tabId) => {
  tabNetwork.delete(tabId);
  tabConsole.delete(tabId);
  devtoolsTabs.delete(tabId);
  for (const [targetId, dtId] of devtoolsTabs.entries()) {
    if (dtId === tabId) devtoolsTabs.delete(targetId);
  }
});

/* -------------------------- Native bridge ------------------------------- */

async function findTargetTab(preferredUrl) {
  const base = extBaseUrl();
  try {
    const active = await browser.tabs.query({ active: true });
    for (const t of active) {
      if (t && typeof t.id === "number" && !(t.url || "").startsWith(base)) {
        return t;
      }
    }
  } catch (e) {}
  if (preferredUrl) {
    try {
      const all = await browser.tabs.query({});
      const match = all.find((t) => t && t.url === preferredUrl && !(t.url || "").startsWith(base));
      if (match) return match;
    } catch (e) {}
  }
  return null;
}

async function openDevToolsForActiveTab(pageUrl) {
  const target = await findTargetTab(pageUrl);
  if (!target || typeof target.id !== "number") return;
  const existingId = devtoolsTabs.get(target.id);
  if (typeof existingId === "number") {
    try {
      const existingTab = await browser.tabs.get(existingId);
      if (existingTab) {
        await browser.tabs.update(existingId, { active: true });
        return;
      }
    } catch (e) {
      devtoolsTabs.delete(target.id);
    }
  }
  const url = browser.runtime.getURL("devtools.html") + "?tabId=" + encodeURIComponent(String(target.id));
  const created = await browser.tabs.create({ url: url, active: true });
  if (created && typeof created.id === "number") {
    devtoolsTabs.set(target.id, created.id);
  }
}

function connectNative() {
  try {
    nativePort = browser.runtime.connectNative(PORT_NAME);
    nativePort.onMessage.addListener((msg) => {
      if (!msg || typeof msg !== "object") return;
      if (msg.action === "openDevTools") {
        openDevToolsForActiveTab(msg.pageUrl || "");
      }
    });
    nativePort.onDisconnect.addListener(() => {
      nativePort = null;
      setTimeout(connectNative, 1000);
    });
    nativePort.postMessage({ action: "ready" });
  } catch (e) {
    nativePort = null;
    setTimeout(connectNative, 1500);
  }
}

connectNative();

/* -------------------------- Extension messaging ------------------------- */

async function forwardToTab(tabId, payload) {
  try {
    return await browser.tabs.sendMessage(tabId, payload);
  } catch (e) {
    return { ok: false, error: "Target tab cannot be reached (try reloading the page)." };
  }
}

browser.runtime.onMessage.addListener((msg, sender) => {
  if (!msg || typeof msg.type !== "string") return undefined;

  if (msg.type === "novaDev:consolePush") {
    const tabId = sender && sender.tab && typeof sender.tab.id === "number" ? sender.tab.id : -1;
    if (tabId >= 0) {
      const state = getConsoleState(tabId);
      state.logs.push({
        id: msg.id || Date.now() + "-" + Math.random(),
        level: msg.level || "log",
        text: msg.text || "",
        source: msg.source || "",
        ts: msg.ts || Date.now(),
      });
      if (state.logs.length > MAX_CONSOLE) state.logs.shift();
    }
    return Promise.resolve({ ok: true });
  }

  if (msg.type === "novaDev:hookNetwork") {
    const tabId = sender && sender.tab && typeof sender.tab.id === "number" ? sender.tab.id : -1;
    if (tabId >= 0) {
      const state = tabNetwork.get(tabId);
      if (state) {
        const match = [...state.requests].reverse().find((r) => r.url === msg.url);
        if (match) {
          if (msg.resPreview) match.resPreview = String(msg.resPreview).slice(0, 16384);
          if (msg.reqBody && !match.reqBody) match.reqBody = String(msg.reqBody).slice(0, 8192);
          if (msg.size && !match.size) match.size = msg.size;
        }
      }
    }
    return Promise.resolve({ ok: true });
  }

  if (msg.type === "novaDev:pickerDone") {
    const targetId = sender && sender.tab && typeof sender.tab.id === "number" ? sender.tab.id : -1;
    const dtId = devtoolsTabs.get(targetId);
    if (typeof dtId === "number") {
      browser.tabs.update(dtId, { active: true }).catch(() => {});
      browser.tabs.sendMessage(dtId, {
        type: "novaDev:pickedNode",
        nodeId: msg.nodeId,
        path: msg.path || [],
      }).catch(() => {});
    }
    return Promise.resolve({ ok: true });
  }

  const targetId = typeof msg.tabId === "number" ? msg.tabId : -1;

  switch (msg.type) {
    case "novaDev:listTabs": {
      const base = extBaseUrl();
      return browser.tabs.query({}).then((tabs) => ({
        ok: true,
        tabs: tabs
          .filter((t) => !(t.url || "").startsWith(base))
          .map((t) => ({ id: t.id, title: t.title || t.url || "Tab", url: t.url || "" })),
      }));
    }
    case "novaDev:getNetwork": {
      const state = getNetState(targetId);
      return Promise.resolve({
        ok: true,
        recording: state.recording,
        preserve: state.preserve,
        requests: state.requests,
      });
    }
    case "novaDev:setNetworkOpts": {
      const state = getNetState(targetId);
      if (typeof msg.recording === "boolean") state.recording = msg.recording;
      if (typeof msg.preserve === "boolean") state.preserve = msg.preserve;
      return Promise.resolve({ ok: true });
    }
    case "novaDev:clearNetwork": {
      const state = getNetState(targetId);
      state.requests = [];
      state.byRequestId.clear();
      state.startOrigin = Date.now();
      return Promise.resolve({ ok: true });
    }
    case "novaDev:getConsole": {
      const state = getConsoleState(targetId);
      return Promise.resolve({
        ok: true,
        preserve: state.preserve,
        logs: state.logs,
      });
    }
    case "novaDev:setConsolePreserve": {
      const state = getConsoleState(targetId);
      state.preserve = !!msg.preserve;
      return Promise.resolve({ ok: true });
    }
    case "novaDev:clearConsole": {
      const state = getConsoleState(targetId);
      state.logs = [];
      return Promise.resolve({ ok: true });
    }
    case "novaDev:fetchSource": {
      return fetch(msg.url, { credentials: "include" })
        .then((r) => r.text().then((text) => ({ ok: true, text: text.slice(0, 500000) })))
        .catch((e) => ({ ok: false, error: String((e && e.message) || e) }));
    }
    case "novaDev:getCookies": {
      return browser.tabs.get(targetId).then(async (tab) => {
        if (browser.cookies && tab && tab.url && tab.url.startsWith("http")) {
          try {
            const list = await browser.cookies.getAll({ url: tab.url });
            return { ok: true, cookies: list, api: true };
          } catch (e) {}
        }
        const fallback = await forwardToTab(targetId, { type: "novaDev:getDocCookies" });
        return fallback;
      }).catch((e) => ({ ok: false, error: String((e && e.message) || e) }));
    }
    case "novaDev:setCookie": {
      return browser.tabs.get(targetId).then(async (tab) => {
        if (browser.cookies && tab && tab.url && tab.url.startsWith("http")) {
          try {
            await browser.cookies.set({
              url: tab.url,
              name: msg.name,
              value: msg.value,
              path: msg.path || "/",
            });
            return { ok: true };
          } catch (e) {
            return { ok: false, error: String((e && e.message) || e) };
          }
        }
        return forwardToTab(targetId, { type: "novaDev:setDocCookie", name: msg.name, value: msg.value });
      });
    }
    case "novaDev:deleteCookie": {
      return browser.tabs.get(targetId).then(async (tab) => {
        if (browser.cookies && tab && tab.url && tab.url.startsWith("http")) {
          try {
            await browser.cookies.remove({ url: tab.url, name: msg.name });
            return { ok: true };
          } catch (e) {}
        }
        return forwardToTab(targetId, { type: "novaDev:deleteDocCookie", name: msg.name });
      });
    }
    case "novaDev:reloadTarget": {
      return browser.tabs.reload(targetId).then(() => ({ ok: true })).catch((e) => ({ ok: false, error: String(e) }));
    }
    case "novaDev:focusTarget": {
      return browser.tabs.update(targetId, { active: true }).then(() => ({ ok: true })).catch((e) => ({ ok: false, error: String(e) }));
    }
    case "novaDev:startPicker": {
      return forwardToTab(targetId, { type: "novaDev:startPicker" }).then(async (res) => {
        if (res && res.ok) {
          await browser.tabs.update(targetId, { active: true }).catch(() => {});
        }
        return res;
      });
    }
    case "novaDev:pageCmd": {
      return forwardToTab(targetId, msg.payload || {});
    }
    default:
      return undefined;
  }
});
