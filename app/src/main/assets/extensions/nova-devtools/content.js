"use strict";

/*
 * Nova Developer Tools - content script (runs at document_start).
 *
 * Captures console output, errors, fetch/XHR payloads, and exposes live DOM
 * tree inspection, tap-to-inspect element picking, JS evaluation, sources, and
 * storage inspection to the DevTools tab.
 */

(function () {
  if (window.__novaDevToolsContent) return;
  window.__novaDevToolsContent = true;

  const NONCE = "nvdt_" + Math.random().toString(36).slice(2);

  function pushConsole(level, text, source) {
    try {
      browser.runtime
        .sendMessage({
          type: "novaDev:consolePush",
          level: level,
          text: String(text || "").slice(0, 8000),
          source: source || "",
          ts: Date.now(),
        })
        .catch(() => {});
    } catch (e) {}
  }

  /* ---------------------- Page-world hook injection ---------------------- */

  function injectPageHook() {
    const code = `
      (function () {
        if (window.__novaDevHooked) return;
        window.__novaDevHooked = true;
        var N = ${JSON.stringify(NONCE)};

        function fmtArg(a) {
          if (a === undefined) return "undefined";
          if (a === null) return "null";
          if (typeof a === "string") return a;
          if (a instanceof Error) return a.stack || (a.name + ": " + a.message);
          if (typeof a === "object") {
            try { return JSON.stringify(a); } catch (e) { return String(a); }
          }
          return String(a);
        }

        function emit(type, detail) {
          try {
            window.dispatchEvent(new CustomEvent(N + ":" + type, { detail: JSON.stringify(detail) }));
          } catch (e) {}
        }

        ["log", "info", "warn", "error", "debug"].forEach(function (lvl) {
          var orig = console[lvl];
          console[lvl] = function () {
            try {
              var msg = Array.prototype.slice.call(arguments).map(fmtArg).join(" ");
              emit("console", { level: lvl, text: msg, source: "" });
            } catch (e) {}
            return orig ? orig.apply(this, arguments) : undefined;
          };
        });

        window.addEventListener("error", function (ev) {
          var src = ev && ev.filename ? (ev.filename + ":" + (ev.lineno || 0)) : "";
          var msg = (ev && ev.message) || (ev && ev.error && ev.error.stack) || "Uncaught error";
          emit("console", { level: "error", text: msg, source: src });
        });

        window.addEventListener("unhandledrejection", function (ev) {
          var r = ev && ev.reason;
          emit("console", { level: "error", text: "Unhandled Promise Rejection: " + fmtArg(r), source: "" });
        });

        if (typeof window.fetch === "function") {
          var origFetch = window.fetch;
          window.fetch = function (input, init) {
            var url = typeof input === "string" ? input : (input && input.url) || "";
            var reqBody = (init && typeof init.body === "string") ? init.body.slice(0, 8192) : "";
            return origFetch.apply(this, arguments).then(function (res) {
              try {
                var clone = res.clone();
                clone.text().then(function (txt) {
                  emit("net", { url: res.url || url, reqBody: reqBody, resPreview: txt.slice(0, 16384), size: txt.length });
                }).catch(function () {});
              } catch (e) {}
              return res;
            });
          };
        }

        if (window.XMLHttpRequest) {
          var origOpen = XMLHttpRequest.prototype.open;
          var origSend = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.open = function (m, u) {
            this.__nvUrl = u;
            return origOpen.apply(this, arguments);
          };
          XMLHttpRequest.prototype.send = function (body) {
            var xhr = this;
            var reqBody = typeof body === "string" ? body.slice(0, 8192) : "";
            xhr.addEventListener("loadend", function () {
              try {
                var preview = "";
                if (!xhr.responseType || xhr.responseType === "text") {
                  preview = String(xhr.responseText || "").slice(0, 16384);
                } else if (xhr.responseType === "json" && xhr.response) {
                  preview = JSON.stringify(xhr.response).slice(0, 16384);
                }
                emit("net", { url: xhr.responseURL || xhr.__nvUrl || "", reqBody: reqBody, resPreview: preview, size: preview.length });
              } catch (e) {}
            });
            return origSend.apply(this, arguments);
          };
        }

        window.addEventListener(N + ":evalReq", function (ev) {
          var reqId = "";
          var code = "";
          try {
            var data = JSON.parse(ev.detail);
            reqId = data.reqId;
            code = data.code;
            var val = (0, eval)(code);
            emit("evalRes", { reqId: reqId, ok: true, result: fmtArg(val) });
          } catch (e) {
            emit("evalRes", { reqId: reqId, ok: false, error: (e && (e.stack || e.message)) || String(e) });
          }
        });
      })();
    `;

    try {
      const s = document.createElement("script");
      s.textContent = code;
      (document.head || document.documentElement).appendChild(s);
      s.remove();
    } catch (e) {
      /* CSP blocked inline script; fallback listeners below still capture errors */
    }
  }

  const evalPending = new Map();

  window.addEventListener(NONCE + ":console", (ev) => {
    try {
      const d = JSON.parse(ev.detail);
      pushConsole(d.level, d.text, d.source);
    } catch (e) {}
  });

  window.addEventListener(NONCE + ":net", (ev) => {
    try {
      const d = JSON.parse(ev.detail);
      browser.runtime.sendMessage(Object.assign({ type: "novaDev:hookNetwork" }, d)).catch(() => {});
    } catch (e) {}
  });

  window.addEventListener(NONCE + ":evalRes", (ev) => {
    try {
      const d = JSON.parse(ev.detail);
      const cb = evalPending.get(d.reqId);
      if (cb) {
        evalPending.delete(d.reqId);
        cb(d);
      }
    } catch (e) {}
  });

  injectPageHook();

  /* ----------------------------- DOM Registry ---------------------------- */

  let nextNodeId = 1;
  const idToNode = new Map();
  const nodeToId = new WeakMap();

  function getId(node) {
    if (!node) return 0;
    let id = nodeToId.get(node);
    if (!id) {
      id = nextNodeId++;
      nodeToId.set(node, id);
      idToNode.set(id, node);
    }
    return id;
  }

  function serializeNode(node, depth) {
    if (!node) return null;
    if (node.nodeType === Node.TEXT_NODE) {
      const txt = (node.nodeValue || "").trim();
      if (!txt) return null;
      return { id: getId(node), kind: "text", text: txt.slice(0, 300) };
    }
    if (node.nodeType === Node.COMMENT_NODE) {
      return { id: getId(node), kind: "comment", text: (node.nodeValue || "").slice(0, 200) };
    }
    if (node.nodeType !== Node.ELEMENT_NODE) return null;

    const id = getId(node);
    const attrs = [];
    for (let i = 0; i < Math.min(node.attributes.length, 30); i++) {
      const a = node.attributes[i];
      attrs.push({ name: a.name, value: a.value });
    }
    const rawChildren = Array.from(node.childNodes || []);
    const children = [];
    let hasChildren = false;
    for (const c of rawChildren) {
      if (c.nodeType === Node.TEXT_NODE && !(c.nodeValue || "").trim()) continue;
      if (c.nodeType === Node.ELEMENT_NODE || c.nodeType === Node.TEXT_NODE || c.nodeType === Node.COMMENT_NODE) {
        hasChildren = true;
        if (depth > 0) {
          const serialized = serializeNode(c, depth - 1);
          if (serialized) children.push(serialized);
        }
      }
    }
    return {
      id: id,
      kind: "element",
      tag: node.tagName.toLowerCase(),
      attrs: attrs,
      hasChildren: hasChildren,
      children: children,
    };
  }

  function getNodeDetails(nodeId) {
    const el = idToNode.get(nodeId);
    if (!el || el.nodeType !== Node.ELEMENT_NODE) return { ok: false, error: "Element no longer exists" };
    const attrs = [];
    for (let i = 0; i < el.attributes.length; i++) {
      attrs.push({ name: el.attributes[i].name, value: el.attributes[i].value });
    }
    const cs = window.getComputedStyle(el);
    const rect = el.getBoundingClientRect();
    const keys = [
      "display", "position", "width", "height", "color", "background-color",
      "font-family", "font-size", "font-weight", "line-height",
      "margin-top", "margin-right", "margin-bottom", "margin-left",
      "padding-top", "padding-right", "padding-bottom", "padding-left",
      "border-top-width", "border-right-width", "border-bottom-width", "border-left-width",
      "z-index", "opacity", "overflow", "flex-direction", "justify-content", "align-items",
    ];
    const computed = {};
    for (const k of keys) computed[k] = cs.getPropertyValue(k);

    return {
      ok: true,
      id: nodeId,
      tag: el.tagName.toLowerCase(),
      inlineStyle: el.getAttribute("style") || "",
      attrs: attrs,
      computed: computed,
      box: {
        width: Math.round(rect.width),
        height: Math.round(rect.height),
        top: Math.round(rect.top),
        left: Math.round(rect.left),
      },
      outerHTML: (el.outerHTML || "").slice(0, 65536),
    };
  }

  function pathForNode(node) {
    const chain = [];
    let cur = node;
    while (cur && cur.nodeType === Node.ELEMENT_NODE) {
      chain.unshift(getId(cur));
      if (cur === document.documentElement) break;
      cur = cur.parentElement;
    }
    return chain;
  }

  function searchNodes(query) {
    const q = String(query || "").trim().toLowerCase();
    if (!q) return [];
    const results = [];
    try {
      let matched = [];
      if (/^[.#a-zA-Z0-9_\-\[\]="':> ]+$/.test(query)) {
        try { matched = Array.from(document.querySelectorAll(query)).slice(0, 30); } catch (e) {}
      }
      if (!matched.length) {
        const all = document.querySelectorAll("*");
        for (let i = 0; i < Math.min(all.length, 3000) && matched.length < 30; i++) {
          const el = all[i];
          const label = (el.tagName + " " + (el.id || "") + " " + (el.className || "")).toLowerCase();
          if (label.includes(q)) matched.push(el);
        }
      }
      for (const el of matched) {
        results.push({
          id: getId(el),
          tag: el.tagName.toLowerCase(),
          elId: el.id || "",
          cls: typeof el.className === "string" ? el.className.trim().split(/\s+/).slice(0, 3).join(".") : "",
          path: pathForNode(el),
        });
      }
    } catch (e) {}
    return results;
  }

  /* ------------------------ Inspect Element Picker ----------------------- */

  let pickerActive = false;
  let pickerBox = null;
  let pickerLabel = null;

  function ensurePickerUi() {
    if (pickerBox) return;
    pickerBox = document.createElement("div");
    pickerBox.style.cssText =
      "position:fixed;pointer-events:none;z-index:2147483646;border:2px solid #8ab4f8;" +
      "background:rgba(138,180,248,0.22);box-sizing:border-box;display:none;";
    pickerLabel = document.createElement("div");
    pickerLabel.style.cssText =
      "position:fixed;pointer-events:none;z-index:2147483647;background:#202124;color:#e8eaed;" +
      "font:12px/1.3 monospace;padding:4px 8px;border-radius:4px;border:1px solid #5f6368;display:none;";
    (document.body || document.documentElement).appendChild(pickerBox);
    (document.body || document.documentElement).appendChild(pickerLabel);
  }

  function highlightEl(el) {
    if (!el || el === pickerBox || el === pickerLabel || el === document.documentElement) return;
    ensurePickerUi();
    const r = el.getBoundingClientRect();
    pickerBox.style.display = "block";
    pickerBox.style.left = r.left + "px";
    pickerBox.style.top = r.top + "px";
    pickerBox.style.width = Math.max(2, r.width) + "px";
    pickerBox.style.height = Math.max(2, r.height) + "px";

    const idPart = el.id ? "#" + el.id : "";
    const clsPart = typeof el.className === "string" && el.className.trim()
      ? "." + el.className.trim().split(/\s+/).slice(0, 2).join(".")
      : "";
    pickerLabel.textContent = el.tagName.toLowerCase() + idPart + clsPart +
      " · " + Math.round(r.width) + "×" + Math.round(r.height);
    pickerLabel.style.display = "block";
    pickerLabel.style.left = Math.max(6, Math.min(window.innerWidth - 220, r.left)) + "px";
    pickerLabel.style.top = (r.top > 30 ? r.top - 28 : Math.min(window.innerHeight - 30, r.bottom + 6)) + "px";
  }

  function stopPicker() {
    pickerActive = false;
    document.removeEventListener("pointermove", onPickMove, true);
    document.removeEventListener("pointerdown", onPickTap, true);
    document.removeEventListener("click", onPickBlock, true);
    if (pickerBox) { pickerBox.remove(); pickerBox = null; }
    if (pickerLabel) { pickerLabel.remove(); pickerLabel = null; }
  }

  function onPickMove(e) {
    if (!pickerActive) return;
    const el = document.elementFromPoint(e.clientX, e.clientY);
    if (el) highlightEl(el);
  }

  function onPickBlock(e) {
    if (!pickerActive) return;
    e.preventDefault();
    e.stopPropagation();
  }

  function onPickTap(e) {
    if (!pickerActive) return;
    e.preventDefault();
    e.stopPropagation();
    const el = document.elementFromPoint(e.clientX, e.clientY) || e.target;
    stopPicker();
    if (el && el.nodeType === Node.ELEMENT_NODE) {
      const id = getId(el);
      const path = pathForNode(el);
      browser.runtime.sendMessage({ type: "novaDev:pickerDone", nodeId: id, path: path }).catch(() => {});
    }
  }

  function startPicker() {
    stopPicker();
    pickerActive = true;
    ensurePickerUi();
    document.addEventListener("pointermove", onPickMove, true);
    document.addEventListener("pointerdown", onPickTap, true);
    document.addEventListener("click", onPickBlock, true);
  }

  /* ----------------------------- Message API ----------------------------- */

  browser.runtime.onMessage.addListener((msg) => {
    if (!msg || typeof msg.type !== "string") return undefined;

    switch (msg.type) {
      case "novaDev:getRootDom": {
        const rootNode = document.documentElement;
        return Promise.resolve({
          ok: true,
          url: location.href,
          title: document.title || "",
          tree: serializeNode(rootNode, 2),
        });
      }
      case "novaDev:expandNode": {
        const node = idToNode.get(msg.nodeId);
        if (!node) return Promise.resolve({ ok: false, error: "Node not found" });
        const children = [];
        for (const c of Array.from(node.childNodes || [])) {
          const s = serializeNode(c, 1);
          if (s) children.push(s);
        }
        return Promise.resolve({ ok: true, nodeId: msg.nodeId, children: children });
      }
      case "novaDev:expandPath": {
        const out = {};
        for (const nid of (msg.path || [])) {
          const n = idToNode.get(nid);
          if (!n) continue;
          const children = [];
          for (const c of Array.from(n.childNodes || [])) {
            const s = serializeNode(c, 1);
            if (s) children.push(s);
          }
          out[nid] = children;
        }
        return Promise.resolve({ ok: true, expanded: out });
      }
      case "novaDev:getNodeDetails": {
        return Promise.resolve(getNodeDetails(msg.nodeId));
      }
      case "novaDev:searchDom": {
        return Promise.resolve({ ok: true, results: searchNodes(msg.query) });
      }
      case "novaDev:setAttr": {
        const el = idToNode.get(msg.nodeId);
        if (!el || el.nodeType !== Node.ELEMENT_NODE) return Promise.resolve({ ok: false });
        if (msg.remove) el.removeAttribute(msg.name);
        else el.setAttribute(msg.name, msg.value || "");
        return Promise.resolve(getNodeDetails(msg.nodeId));
      }
      case "novaDev:setInlineStyle": {
        const el = idToNode.get(msg.nodeId);
        if (!el || el.nodeType !== Node.ELEMENT_NODE) return Promise.resolve({ ok: false });
        el.setAttribute("style", msg.style || "");
        return Promise.resolve(getNodeDetails(msg.nodeId));
      }
      case "novaDev:deleteNode": {
        const el = idToNode.get(msg.nodeId);
        if (el && el.parentNode && el !== document.documentElement) {
          el.parentNode.removeChild(el);
          return Promise.resolve({ ok: true });
        }
        return Promise.resolve({ ok: false });
      }
      case "novaDev:startPicker": {
        startPicker();
        return Promise.resolve({ ok: true });
      }
      case "novaDev:evalJs": {
        return new Promise((resolve) => {
          const reqId = "ev_" + Date.now() + "_" + Math.random().toString(36).slice(2);
          const timer = setTimeout(() => {
            evalPending.delete(reqId);
            resolve({ ok: false, error: "Blocked by page CSP or timed out (inline eval restricted on this site)." });
          }, 1500);
          evalPending.set(reqId, (res) => {
            clearTimeout(timer);
            resolve(res);
          });
          try {
            window.dispatchEvent(
              new CustomEvent(NONCE + ":evalReq", { detail: JSON.stringify({ reqId: reqId, code: msg.code || "" }) })
            );
          } catch (e) {
            clearTimeout(timer);
            evalPending.delete(reqId);
            resolve({ ok: false, error: String(e) });
          }
        });
      }
      case "novaDev:getSources": {
        const scripts = Array.from(document.querySelectorAll("script")).map((s, idx) => ({
          kind: "js",
          name: s.src ? s.src.split("/").pop().split("?")[0] || s.src : "inline-script-" + (idx + 1) + ".js",
          url: s.src || "",
          inline: s.src ? "" : (s.textContent || "").slice(0, 200000),
        }));
        const styles = Array.from(document.querySelectorAll('link[rel="stylesheet"], style')).map((s, idx) => ({
          kind: "css",
          name: s.href ? s.href.split("/").pop().split("?")[0] || s.href : "inline-style-" + (idx + 1) + ".css",
          url: s.href || "",
          inline: s.href ? "" : (s.textContent || "").slice(0, 200000),
        }));
        const docHtml = (document.documentElement ? document.documentElement.outerHTML : "").slice(0, 400000);
        return Promise.resolve({
          ok: true,
          url: location.href,
          docHtml: docHtml,
          scripts: scripts,
          styles: styles,
        });
      }
      case "novaDev:getStorage": {
        const local = [];
        const session = [];
        try {
          for (let i = 0; i < localStorage.length; i++) {
            const k = localStorage.key(i);
            local.push({ key: k, value: localStorage.getItem(k) });
          }
        } catch (e) {}
        try {
          for (let i = 0; i < sessionStorage.length; i++) {
            const k = sessionStorage.key(i);
            session.push({ key: k, value: sessionStorage.getItem(k) });
          }
        } catch (e) {}
        let perf = {};
        try {
          const nav = performance.getEntriesByType("navigation")[0];
          if (nav) {
            perf = {
              domContentLoadedMs: Math.round(nav.domContentLoadedEventEnd),
              loadMs: Math.round(nav.loadEventEnd),
            };
          }
        } catch (e) {}
        return Promise.resolve({
          ok: true,
          localStorage: local,
          sessionStorage: session,
          info: {
            url: location.href,
            title: document.title,
            userAgent: navigator.userAgent,
            viewport: window.innerWidth + " × " + window.innerHeight,
            dpr: window.devicePixelRatio,
            charset: document.characterSet,
            readyState: document.readyState,
            perf: perf,
          },
        });
      }
      case "novaDev:setStorage": {
        try {
          const store = msg.kind === "session" ? sessionStorage : localStorage;
          if (msg.remove) store.removeItem(msg.key);
          else store.setItem(msg.key, msg.value || "");
          return Promise.resolve({ ok: true });
        } catch (e) {
          return Promise.resolve({ ok: false, error: String(e) });
        }
      }
      case "novaDev:getDocCookies": {
        const list = (document.cookie || "")
          .split(";")
          .map((p) => p.trim())
          .filter(Boolean)
          .map((p) => {
            const eq = p.indexOf("=");
            return {
              name: eq > -1 ? p.slice(0, eq) : p,
              value: eq > -1 ? p.slice(eq + 1) : "",
              domain: location.hostname,
              path: "/",
              httpOnly: false,
            };
          });
        return Promise.resolve({ ok: true, cookies: list, api: false });
      }
      case "novaDev:setDocCookie": {
        document.cookie = encodeURIComponent(msg.name) + "=" + encodeURIComponent(msg.value || "") + "; path=/";
        return Promise.resolve({ ok: true });
      }
      case "novaDev:deleteDocCookie": {
        document.cookie = encodeURIComponent(msg.name) + "=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/";
        return Promise.resolve({ ok: true });
      }
      default:
        return undefined;
    }
  });
})();
