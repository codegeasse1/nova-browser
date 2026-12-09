"use strict";

/*
 * Nova Media Controller - background script.
 *
 * Bridges Kotlin (NovaMediaBridge) and page content scripts so:
 *  - Video-only PiP isolates the active <video> across top frames & iframes.
 *  - Background / multi-tab playback keeps sites from pausing on visibilitychange.
 */

const PORT_NAME = "novaMedia";

let nativePort = null;
let keepAliveHosts = new Set();

function postNative(payload) {
  if (!nativePort) return;
  try {
    nativePort.postMessage(payload);
  } catch (e) {
    /* ignore */
  }
}

async function getActiveTab() {
  try {
    const tabs = await browser.tabs.query({ active: true, currentWindow: true });
    if (tabs && tabs.length) return tabs[0];
  } catch (e) {
    /* ignore */
  }
  try {
    const tabs = await browser.tabs.query({ active: true });
    if (tabs && tabs.length) return tabs[0];
  } catch (e) {
    /* ignore */
  }
  return null;
}

async function handleNativeCommand(msg) {
  if (!msg || typeof msg !== "object") return;
  if (msg.action === "keepAliveHosts" && Array.isArray(msg.hosts)) {
    keepAliveHosts = new Set(msg.hosts.map((h) => String(h).toLowerCase()));
    try {
      const tabs = await browser.tabs.query({});
      for (const tab of tabs) {
        if (typeof tab.id === "number") {
          browser.tabs
            .sendMessage(tab.id, { type: "novaMedia:hostsUpdated", hosts: Array.from(keepAliveHosts) })
            .catch(() => {});
        }
      }
    } catch (e) {
      /* ignore */
    }
    return;
  }

  if (msg.action === "enterPip") {
    const tab = await getActiveTab();
    if (!tab || typeof tab.id !== "number") return;
    browser.tabs.sendMessage(tab.id, { type: "novaMedia:enterPip" }).catch(() => {});
    return;
  }

  if (msg.action === "exitPip") {
    try {
      const tabs = await browser.tabs.query({});
      for (const tab of tabs) {
        if (typeof tab.id === "number") {
          browser.tabs.sendMessage(tab.id, { type: "novaMedia:exitPip" }).catch(() => {});
        }
      }
    } catch (e) {
      /* ignore */
    }
    return;
  }

  if (msg.action === "probeVideo") {
    const tab = await getActiveTab();
    if (!tab || typeof tab.id !== "number") return;
    browser.tabs.sendMessage(tab.id, { type: "novaMedia:probeVideo" }).catch(() => {});
    return;
  }

  if (msg.action === "resumePip") {
    const tab = await getActiveTab();
    if (!tab || typeof tab.id !== "number") return;
    browser.tabs.sendMessage(tab.id, { type: "novaMedia:resumePip" }).catch(() => {});
  }
}

function connectNative() {
  try {
    nativePort = browser.runtime.connectNative(PORT_NAME);
    nativePort.onMessage.addListener(handleNativeCommand);
    nativePort.onDisconnect.addListener(() => {
      nativePort = null;
      setTimeout(connectNative, 1000);
    });
    postNative({ action: "ready" });
  } catch (e) {
    nativePort = null;
    setTimeout(connectNative, 1500);
  }
}

connectNative();

browser.runtime.onMessage.addListener((msg, sender) => {
  if (!msg || !msg.type) return undefined;

  if (msg.type === "novaMedia:getHosts") {
    return Promise.resolve({ hosts: Array.from(keepAliveHosts) });
  }

  if (msg.type === "novaMedia:pipMeta") {
    postNative({
      action: "pipMeta",
      width: msg.width || 0,
      height: msg.height || 0,
      playing: !!msg.playing,
    });
    return Promise.resolve({ ok: true });
  }

  if (msg.type === "novaMedia:childPipEnter") {
    const tabId = sender && sender.tab && typeof sender.tab.id === "number" ? sender.tab.id : -1;
    if (tabId >= 0) {
      browser.tabs
        .sendMessage(tabId, {
          type: "novaMedia:expandIframeForPip",
          frameUrl: (sender && sender.url) || "",
        })
        .catch(() => {});
    }
    return Promise.resolve({ ok: true });
  }

  return undefined;
});
