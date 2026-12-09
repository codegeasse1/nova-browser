"use strict";

/*
 * Nova Developer Tools UI Controller.
 * Connects to nova-devtools background.js over browser.runtime.sendMessage to
 * inspect the target tab's Network, DOM Elements, Console, Sources, and Storage.
 */

const urlParams = new URLSearchParams(location.search);
let targetTabId = parseInt(urlParams.get("tabId") || "-1", 10);

let activePanel = "network";
let netTypeFilter = "all";
let netSearchQuery = "";
let selectedNetId = null;
let selectedNetTab = "headers";
let netCache = [];

let domRoot = null;
let expandedNodes = new Set();
let childrenMap = new Map();
let selectedNodeId = null;
let selectedElTab = "styles";
let selectedNodeDetails = null;

let conLevelFilter = "all";
let conSearchQuery = "";
let conHistory = [];

let srcData = null;
let selectedSourceText = "";
let appSubTab = "cookies";

const $ = (id) => document.getElementById(id);

function esc(s) {
  return String(s == null ? "" : s)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function sendBg(msg) {
  return browser.runtime.sendMessage(Object.assign({ tabId: targetTabId }, msg)).catch((e) => ({
    ok: false,
    error: String((e && e.message) || e),
  }));
}

function sendPage(payload) {
  return sendBg({ type: "novaDev:pageCmd", payload: payload });
}

function formatBytes(bytes) {
  const b = Number(bytes) || 0;
  if (b <= 0) return "0 B";
  if (b < 1024) return b + " B";
  return (b / 1024).toFixed(1) + " kB";
}

/* -------------------------- Tab List & Navigation ----------------------- */

async function refreshTabList() {
  const res = await sendBg({ type: "novaDev:listTabs" });
  if (!res || !res.ok || !Array.isArray(res.tabs)) return;
  const sel = $("tab-selector");
  if (!res.tabs.length) {
    sel.innerHTML = '<option value="-1">No tabs</option>';
    $("target-url").textContent = "No inspectable tab open";
    return;
  }
  if (!res.tabs.some((t) => t.id === targetTabId)) {
    targetTabId = res.tabs[0].id;
  }
  sel.innerHTML = res.tabs
    .map((t) => {
      const label = (t.title || t.url || "Tab").slice(0, 32);
      return `<option value="${t.id}" ${t.id === targetTabId ? "selected" : ""}>${esc(label)}</option>`;
    })
    .join("");
  const current = res.tabs.find((t) => t.id === targetTabId);
  $("target-url").textContent = current ? current.url || current.title : "";
}

function switchPanel(panel) {
  activePanel = panel;
  document.querySelectorAll(".dt-tab").forEach((btn) => {
    btn.classList.toggle("active", btn.dataset.panel === panel);
  });
  document.querySelectorAll(".dt-panel").forEach((el) => {
    el.classList.toggle("active", el.id === "panel-" + panel);
  });
  if (panel === "network") refreshNetwork();
  else if (panel === "elements" && !domRoot) refreshDom();
  else if (panel === "console") refreshConsole();
  else if (panel === "sources" && !srcData) refreshSources();
  else if (panel === "application") refreshApplication();
}

/* -------------------------- Network Panel ------------------------------- */

function statusClass(req) {
  if (req.error || req.status === "(failed)") return "net-st-err";
  const c = req.statusCode || 0;
  if (c >= 400) return "net-st-4xx";
  if (c >= 300) return "net-st-3xx";
  if (c >= 200) return "net-st-2xx";
  return "net-st-pend";
}

function buildCurl(req) {
  const parts = ["curl", "-X", req.method || "GET", "'" + String(req.url).replace(/'/g, "'\\''") + "'"];
  for (const h of req.reqHeaders || []) {
    if (!h || !h.name) continue;
    parts.push("-H", "'" + (h.name + ": " + (h.value || "")).replace(/'/g, "'\\''") + "'");
  }
  if (req.reqBody) {
    parts.push("--data-raw", "'" + String(req.reqBody).replace(/'/g, "'\\''") + "'");
  }
  return parts.join(" ");
}

function renderNetDetail() {
  const drawer = $("net-detail");
  const req = netCache.find((r) => r.id === selectedNetId);
  if (!req) {
    drawer.classList.add("hidden");
    return;
  }
  drawer.classList.remove("hidden");
  document.querySelectorAll("#net-detail-tabs .dt-subtab").forEach((b) => {
    b.classList.toggle("active", b.dataset.dtab === selectedNetTab);
  });

  const body = $("net-detail-body");
  if (selectedNetTab === "headers") {
    let html = '<div class="kv-section-title">General</div>';
    html += `<div class="kv-row"><span class="kv-k">Request URL</span><span class="kv-v">${esc(req.url)}</span></div>`;
    html += `<div class="kv-row"><span class="kv-k">Method</span><span class="kv-v">${esc(req.method)}</span></div>`;
    html += `<div class="kv-row"><span class="kv-k">Status Code</span><span class="kv-v">${esc(req.status)}</span></div>`;
    if (req.mime) {
      html += `<div class="kv-row"><span class="kv-k">MIME Type</span><span class="kv-v">${esc(req.mime)}</span></div>`;
    }
    html += '<div class="kv-section-title">Response Headers</div>';
    if (req.resHeaders && req.resHeaders.length) {
      html += req.resHeaders
        .map((h) => `<div class="kv-row"><span class="kv-k">${esc(h.name)}</span><span class="kv-v">${esc(h.value)}</span></div>`)
        .join("");
    } else {
      html += '<div class="dt-muted">No response headers captured yet.</div>';
    }
    html += '<div class="kv-section-title">Request Headers</div>';
    if (req.reqHeaders && req.reqHeaders.length) {
      html += req.reqHeaders
        .map((h) => `<div class="kv-row"><span class="kv-k">${esc(h.name)}</span><span class="kv-v">${esc(h.value)}</span></div>`)
        .join("");
    } else {
      html += '<div class="dt-muted">No request headers captured.</div>';
    }
    body.innerHTML = html;
  } else if (selectedNetTab === "payload") {
    let parsedQuery = "";
    try {
      const u = new URL(req.url);
      const entries = Array.from(u.searchParams.entries());
      if (entries.length) {
        parsedQuery =
          '<div class="kv-section-title">Query String Parameters</div>' +
          entries.map(([k, v]) => `<div class="kv-row"><span class="kv-k">${esc(k)}</span><span class="kv-v">${esc(v)}</span></div>`).join("");
      }
    } catch (e) {}
    const reqBodyHtml = req.reqBody
      ? `<div class="kv-section-title">Request Payload</div><pre class="dt-code-viewer">${esc(req.reqBody)}</pre>`
      : '<div class="dt-muted">No request body payload.</div>';
    body.innerHTML = parsedQuery + reqBodyHtml;
  } else if (selectedNetTab === "response") {
    if (req.resPreview) {
      body.innerHTML = `<pre class="dt-code-viewer">${esc(req.resPreview)}</pre>`;
    } else {
      body.innerHTML = `<div class="dt-muted">Response preview is captured for page Fetch/XHR requests. Static assets can be inspected directly via URL or Sources tab.</div>`;
    }
  } else if (selectedNetTab === "timing") {
    const maxEnd = Math.max(100, ...netCache.map((r) => (r.startMs || 0) + (r.durationMs || 1)));
    const leftPct = Math.min(98, ((req.startMs || 0) / maxEnd) * 100);
    const widthPct = Math.max(2, Math.min(100 - leftPct, ((req.durationMs || 1) / maxEnd) * 100));
    body.innerHTML =
      `<div class="kv-section-title">Timing Breakdown</div>` +
      `<div class="kv-row"><span class="kv-k">Started at</span><span class="kv-v">${req.startMs || 0} ms</span></div>` +
      `<div class="kv-row"><span class="kv-k">Duration</span><span class="kv-v">${req.done ? (req.durationMs || 0) + " ms" : "pending"}</span></div>` +
      `<div class="wf-track"><div class="wf-bar" style="left:${leftPct.toFixed(1)}%;width:${widthPct.toFixed(1)}%"></div></div>`;
  }
}

async function refreshNetwork() {
  if (targetTabId < 0) return;
  const res = await sendBg({ type: "novaDev:getNetwork" });
  if (!res || !res.ok) return;

  $("net-record").classList.toggle("recording", !!res.recording);
  $("net-preserve").checked = !!res.preserve;

  netCache = res.requests || [];
  const q = netSearchQuery.trim().toLowerCase();
  const filtered = netCache.filter((r) => {
    if (netTypeFilter !== "all" && r.type !== netTypeFilter) return false;
    if (q) {
      const hay = `${r.name} ${r.url} ${r.method} ${r.status} ${r.initiator}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });

  const maxSpan = Math.max(500, ...filtered.map((r) => (r.startMs || 0) + (r.durationMs || 0)));
  const step = Math.round(maxSpan / 4);
  $("net-ruler").innerHTML = [1, 2, 3, 4].map((i) => `<span>${step * i} ms</span>`).join("");

  const totalBytes = filtered.reduce((acc, r) => acc + (r.size || 0), 0);
  $("net-summary-text").textContent = `${filtered.length} / ${netCache.length} req · ${formatBytes(totalBytes)}`;

  const tbody = $("net-tbody");
  tbody.innerHTML = filtered
    .map((r) => {
      const cls = [
        r.id === selectedNetId ? "selected" : "",
        r.error || (r.statusCode || 0) >= 400 ? "err" : "",
      ].join(" ");
      let initShort = "";
      if (r.initiator) {
        try {
          initShort = new URL(r.initiator).pathname.split("/").filter(Boolean).pop() || new URL(r.initiator).hostname;
        } catch (e) {
          initShort = r.initiator;
        }
      }
      const timeStr = r.done ? `${r.durationMs} ms` : "pending";
      return `<tr class="${cls}" data-id="${esc(r.id)}">
        <td class="col-name" title="${esc(r.url)}">${esc(r.name)}</td>
        <td class="col-status ${statusClass(r)}">${esc(r.status)}</td>
        <td class="col-type">${esc(r.type)}</td>
        <td class="col-init" title="${esc(r.initiator)}">${esc(initShort || "-")}</td>
        <td class="col-size">${r.size ? formatBytes(r.size) : "0 B"}</td>
        <td class="col-time">${esc(timeStr)}</td>
      </tr>`;
    })
    .join("");

  if (selectedNetId) renderNetDetail();
}

/* -------------------------- Elements Panel ------------------------------ */

function formatAttrs(attrs) {
  if (!attrs || !attrs.length) return "";
  return attrs
    .map((a) => ` <span class="dom-attr-n">${esc(a.name)}</span>=<span class="dom-attr-v">"${esc(a.value)}"</span>`)
    .join("");
}

function renderDomNode(node) {
  if (!node) return "";
  if (node.kind === "text") {
    return `<div class="dom-node"><div class="dom-line"><span class="dom-twist"></span><span class="dom-text">${esc(node.text)}</span></div></div>`;
  }
  if (node.kind === "comment") {
    return `<div class="dom-node"><div class="dom-line"><span class="dom-twist"></span><span class="dom-comment">&lt;!-- ${esc(node.text)} --&gt;</span></div></div>`;
  }

  const children = childrenMap.get(node.id) || node.children || [];
  if (children.length && !childrenMap.has(node.id)) {
    childrenMap.set(node.id, children);
  }
  const isOpen = expandedNodes.has(node.id);
  const twist = node.hasChildren ? (isOpen ? "▾" : "▸") : "";
  const selCls = node.id === selectedNodeId ? "selected" : "";

  let html = `<div class="dom-node">`;
  html += `<div class="dom-line ${selCls}" data-nid="${node.id}">
    <span class="dom-twist" data-twist="${node.id}">${twist}</span>
    <span>&lt;<span class="dom-tag">${esc(node.tag)}</span>${formatAttrs(node.attrs)}&gt;${isOpen || !node.hasChildren ? "" : `<span class="dt-muted">…&lt;/${esc(node.tag)}&gt;</span>`}</span>
  </div>`;

  if (isOpen && children.length) {
    for (const c of children) {
      html += renderDomNode(c);
    }
    html += `<div class="dom-line"><span class="dom-twist"></span><span>&lt;/<span class="dom-tag">${esc(node.tag)}</span>&gt;</span></div>`;
  } else if (!node.hasChildren) {
    // Void or empty tag closed inline
  }
  html += `</div>`;
  return html;
}

function renderDomTree() {
  const wrap = $("dom-tree");
  if (!domRoot) {
    wrap.innerHTML = '<div class="dt-muted" style="padding:12px;">Click "Refresh DOM" to inspect page elements.</div>';
    return;
  }
  wrap.innerHTML = renderDomNode(domRoot);
}

async function toggleDomNode(nodeId) {
  if (expandedNodes.has(nodeId)) {
    expandedNodes.delete(nodeId);
    renderDomTree();
    return;
  }
  if (!childrenMap.has(nodeId)) {
    const res = await sendPage({ type: "novaDev:expandNode", nodeId: nodeId });
    if (res && res.ok && Array.isArray(res.children)) {
      childrenMap.set(nodeId, res.children);
    }
  }
  expandedNodes.add(nodeId);
  renderDomTree();
}

async function selectDomNode(nodeId) {
  selectedNodeId = nodeId;
  renderDomTree();
  const res = await sendPage({ type: "novaDev:getNodeDetails", nodeId: nodeId });
  if (!res || !res.ok) return;
  selectedNodeDetails = res;
  renderNodeInspector();
}

function renderNodeInspector() {
  const panel = $("el-inspector");
  const d = selectedNodeDetails;
  if (!d) {
    panel.classList.add("hidden");
    return;
  }
  panel.classList.remove("hidden");
  document.querySelectorAll("#el-inspector-tabs .dt-subtab").forEach((b) => {
    b.classList.toggle("active", b.dataset.etab === selectedElTab);
  });

  const body = $("el-inspector-body");
  if (selectedElTab === "styles") {
    const box = d.box || {};
    body.innerHTML =
      `<div class="kv-section-title">&lt;${esc(d.tag)}&gt; · ${box.width || 0} × ${box.height || 0}px</div>` +
      `<div class="kv-section-title">element.style (editable)</div>` +
      `<textarea id="style-editor" class="style-editor" placeholder="e.g. color: red; display: none;">${esc(d.inlineStyle)}</textarea>` +
      `<div style="margin-top:6px;"><button id="apply-style-btn" class="dt-mini-btn primary">Apply Inline Style</button></div>`;
    $("apply-style-btn").onclick = async () => {
      const val = $("style-editor").value;
      const res = await sendPage({ type: "novaDev:setInlineStyle", nodeId: d.id, style: val });
      if (res && res.ok) {
        selectedNodeDetails = res;
        renderNodeInspector();
      }
    };
  } else if (selectedElTab === "computed") {
    const comp = d.computed || {};
    body.innerHTML = Object.keys(comp)
      .map((k) => `<div class="kv-row"><span class="kv-k">${esc(k)}</span><span class="kv-v">${esc(comp[k])}</span></div>`)
      .join("");
  } else if (selectedElTab === "attrs") {
    const attrs = d.attrs || [];
    let html =
      `<div class="app-form">
        <input id="attr-name-in" class="dt-input" placeholder="Attribute name" />
        <input id="attr-val-in" class="dt-input" placeholder="Value" />
        <button id="attr-set-btn" class="dt-mini-btn primary">Set</button>
      </div>`;
    html += attrs
      .map(
        (a) => `<div class="app-row">
          <span class="kv-k">${esc(a.name)}</span>
          <span class="kv-v">${esc(a.value)}</span>
          <button class="dt-mini-btn danger attr-del-btn" data-aname="${esc(a.name)}">Del</button>
        </div>`
      )
      .join("");
    body.innerHTML = html;
    $("attr-set-btn").onclick = async () => {
      const name = $("attr-name-in").value.trim();
      const value = $("attr-val-in").value;
      if (!name) return;
      const res = await sendPage({ type: "novaDev:setAttr", nodeId: d.id, name, value });
      if (res && res.ok) {
        selectedNodeDetails = res;
        renderNodeInspector();
        refreshDom();
      }
    };
    body.querySelectorAll(".attr-del-btn").forEach((btn) => {
      btn.onclick = async () => {
        const res = await sendPage({ type: "novaDev:setAttr", nodeId: d.id, name: btn.dataset.aname, remove: true });
        if (res && res.ok) {
          selectedNodeDetails = res;
          renderNodeInspector();
          refreshDom();
        }
      };
    });
  } else if (selectedElTab === "html") {
    body.innerHTML = `<pre class="dt-code-viewer">${esc(d.outerHTML)}</pre>`;
  }
}

async function revealNodePath(nodeId, path) {
  if (Array.isArray(path) && path.length) {
    const exp = await sendPage({ type: "novaDev:expandPath", path: path });
    if (exp && exp.ok && exp.expanded) {
      for (const [pid, kids] of Object.entries(exp.expanded)) {
        const nid = parseInt(pid, 10);
        childrenMap.set(nid, kids);
        expandedNodes.add(nid);
      }
    }
  }
  await selectDomNode(nodeId);
  const targetLine = document.querySelector(`.dom-line[data-nid="${nodeId}"]`);
  if (targetLine) targetLine.scrollIntoView({ block: "center" });
}

async function refreshDom() {
  const res = await sendPage({ type: "novaDev:getRootDom" });
  if (!res || !res.ok || !res.tree) {
    $("dom-tree").innerHTML = `<div class="dt-muted" style="padding:12px;">${esc((res && res.error) || "Unable to read DOM.")}</div>`;
    return;
  }
  domRoot = res.tree;
  childrenMap.clear();
  expandedNodes.clear();
  expandedNodes.add(domRoot.id);
  if (Array.isArray(domRoot.children)) {
    childrenMap.set(domRoot.id, domRoot.children);
    for (const c of domRoot.children) {
      if (c.tag === "body" || c.tag === "head") expandedNodes.add(c.id);
    }
  }
  renderDomTree();
}

/* -------------------------- Console Panel ------------------------------- */

async function refreshConsole() {
  if (targetTabId < 0) return;
  const res = await sendBg({ type: "novaDev:getConsole" });
  if (!res || !res.ok) return;
  $("con-preserve").checked = !!res.preserve;
  conHistory = res.logs || [];
  renderConsole();
}

function renderConsole() {
  const q = conSearchQuery.trim().toLowerCase();
  const items = conHistory.filter((item) => {
    if (conLevelFilter !== "all" && item.level !== conLevelFilter) return false;
    if (q && !String(item.text || "").toLowerCase().includes(q)) return false;
    return true;
  });
  const list = $("con-list");
  list.innerHTML = items.length
    ? items
        .map((m) => {
          const ts = m.ts ? new Date(m.ts).toLocaleTimeString() : "";
          return `<div class="con-item ${esc(m.level)}">
            ${ts ? `<span class="con-meta">${esc(ts)}</span>` : ""}
            ${esc(m.text)}
          </div>`;
        })
        .join("")
    : '<div class="dt-muted" style="padding:12px;">Console is empty. Run JS below to interact with the page.</div>';
}

/* -------------------------- Sources Panel ------------------------------- */

async function refreshSources() {
  const res = await sendPage({ type: "novaDev:getSources" });
  if (!res || !res.ok) {
    $("src-list").innerHTML = `<div class="dt-muted" style="padding:12px;">${esc((res && res.error) || "Unable to read page sources.")}</div>`;
    return;
  }
  srcData = res;
  renderSourcesList();
}

function renderSourcesList() {
  if (!srcData) return;
  const q = $("src-filter").value.trim().toLowerCase();
  const entries = [
    { kind: "html", name: "document (HTML)", url: srcData.url, inline: srcData.docHtml },
    ...(srcData.scripts || []),
    ...(srcData.styles || []),
  ].filter((e) => !q || `${e.name} ${e.url}`.toLowerCase().includes(q));

  $("src-list").innerHTML = entries
    .map(
      (e, idx) => `<div class="src-item" data-sidx="${idx}">
        <span class="src-badge ${esc(e.kind)}">${esc(e.kind.toUpperCase())}</span>
        <span class="src-name" title="${esc(e.url)}">${esc(e.name)}</span>
      </div>`
    )
    .join("");

  $("src-list").querySelectorAll(".src-item").forEach((row) => {
    row.onclick = async () => {
      $("src-list").querySelectorAll(".src-item").forEach((r) => r.classList.remove("selected"));
      row.classList.add("selected");
      const entry = entries[parseInt(row.dataset.sidx, 10)];
      if (!entry) return;
      $("src-viewer-name").textContent = entry.url || entry.name;
      if (entry.inline) {
        selectedSourceText = entry.inline;
        $("src-viewer").textContent = entry.inline;
      } else if (entry.url) {
        $("src-viewer").textContent = "Fetching " + entry.url + "…";
        const fetched = await sendBg({ type: "novaDev:fetchSource", url: entry.url });
        selectedSourceText = fetched && fetched.ok ? fetched.text : "Error: " + ((fetched && fetched.error) || "Failed to fetch");
        $("src-viewer").textContent = selectedSourceText;
      }
    };
  });
}

/* -------------------------- Application Panel --------------------------- */

async function refreshApplication() {
  document.querySelectorAll("#app-subtabs .dt-subtab").forEach((b) => {
    b.classList.toggle("active", b.dataset.atab === appSubTab);
  });
  const body = $("app-body");

  if (appSubTab === "cookies") {
    const res = await sendBg({ type: "novaDev:getCookies" });
    const cookies = res && res.ok ? res.cookies || [] : [];
    let html = `<div class="app-form">
      <input id="ck-name" class="dt-input" placeholder="Cookie name" />
      <input id="ck-val" class="dt-input" placeholder="Value" />
      <button id="ck-add" class="dt-mini-btn primary">Set Cookie</button>
    </div>`;
    if (!cookies.length) {
      html += '<div class="dt-muted">No cookies found for this origin.</div>';
    } else {
      html += cookies
        .map(
          (c) => `<div class="app-row">
            <span class="kv-k">${esc(c.name)}</span>
            <span class="kv-v">${esc(c.value)}</span>
            <button class="dt-mini-btn danger ck-del" data-cname="${esc(c.name)}">Del</button>
          </div>`
        )
        .join("");
    }
    body.innerHTML = html;
    $("ck-add").onclick = async () => {
      const name = $("ck-name").value.trim();
      const value = $("ck-val").value;
      if (!name) return;
      await sendBg({ type: "novaDev:setCookie", name, value });
      refreshApplication();
    };
    body.querySelectorAll(".ck-del").forEach((b) => {
      b.onclick = async () => {
        await sendBg({ type: "novaDev:deleteCookie", name: b.dataset.cname });
        refreshApplication();
      };
    });
    return;
  }

  const res = await sendPage({ type: "novaDev:getStorage" });
  if (!res || !res.ok) {
    body.innerHTML = `<div class="dt-muted">${esc((res && res.error) || "Unable to read storage.")}</div>`;
    return;
  }

  if (appSubTab === "local" || appSubTab === "session") {
    const kind = appSubTab;
    const rows = kind === "local" ? res.localStorage || [] : res.sessionStorage || [];
    let html = `<div class="app-form">
      <input id="st-key" class="dt-input" placeholder="Key" />
      <input id="st-val" class="dt-input" placeholder="Value" />
      <button id="st-add" class="dt-mini-btn primary">Save</button>
    </div>`;
    if (!rows.length) {
      html += `<div class="dt-muted">${kind}Storage is empty.</div>`;
    } else {
      html += rows
        .map(
          (r) => `<div class="app-row">
            <span class="kv-k">${esc(r.key)}</span>
            <span class="kv-v">${esc(r.value)}</span>
            <button class="dt-mini-btn danger st-del" data-skey="${esc(r.key)}">Del</button>
          </div>`
        )
        .join("");
    }
    body.innerHTML = html;
    $("st-add").onclick = async () => {
      const key = $("st-key").value.trim();
      const value = $("st-val").value;
      if (!key) return;
      await sendPage({ type: "novaDev:setStorage", kind, key, value });
      refreshApplication();
    };
    body.querySelectorAll(".st-del").forEach((b) => {
      b.onclick = async () => {
        await sendPage({ type: "novaDev:setStorage", kind, key: b.dataset.skey, remove: true });
        refreshApplication();
      };
    });
  } else if (appSubTab === "info") {
    const info = res.info || {};
    const perf = info.perf || {};
    body.innerHTML =
      `<div class="kv-row"><span class="kv-k">URL</span><span class="kv-v">${esc(info.url)}</span></div>` +
      `<div class="kv-row"><span class="kv-k">Title</span><span class="kv-v">${esc(info.title)}</span></div>` +
      `<div class="kv-row"><span class="kv-k">Viewport</span><span class="kv-v">${esc(info.viewport)} (DPR ${esc(info.dpr)})</span></div>` +
      `<div class="kv-row"><span class="kv-k">ReadyState</span><span class="kv-v">${esc(info.readyState)}</span></div>` +
      `<div class="kv-row"><span class="kv-k">Charset</span><span class="kv-v">${esc(info.charset)}</span></div>` +
      `<div class="kv-row"><span class="kv-k">DOMContentLoaded</span><span class="kv-v">${perf.domContentLoadedMs || 0} ms</span></div>` +
      `<div class="kv-row"><span class="kv-k">Load Event</span><span class="kv-v">${perf.loadMs || 0} ms</span></div>` +
      `<div class="kv-row"><span class="kv-k">User-Agent</span><span class="kv-v">${esc(info.userAgent)}</span></div>`;
  }
}

/* -------------------------- Wire Events & Listeners --------------------- */

document.querySelectorAll(".dt-tab").forEach((btn) => {
  btn.onclick = () => switchPanel(btn.dataset.panel);
});

$("tab-selector").onchange = (e) => {
  targetTabId = parseInt(e.target.value, 10);
  domRoot = null;
  srcData = null;
  selectedNetId = null;
  selectedNodeId = null;
  refreshTabList();
  switchPanel(activePanel);
};

$("btn-picker").onclick = () => sendBg({ type: "novaDev:startPicker" });
$("btn-reload-target").onclick = async () => {
  await sendBg({ type: "novaDev:reloadTarget" });
  setTimeout(() => {
    domRoot = null;
    srcData = null;
    switchPanel(activePanel);
  }, 800);
};
$("btn-focus-target").onclick = () => sendBg({ type: "novaDev:focusTarget" });

// Network controls
$("net-record").onclick = async () => {
  const next = !$("net-record").classList.contains("recording");
  await sendBg({ type: "novaDev:setNetworkOpts", recording: next });
  refreshNetwork();
};
$("net-clear").onclick = async () => {
  selectedNetId = null;
  await sendBg({ type: "novaDev:clearNetwork" });
  renderNetDetail();
  refreshNetwork();
};
$("net-preserve").onchange = async (e) => {
  await sendBg({ type: "novaDev:setNetworkOpts", preserve: e.target.checked });
};
$("net-search").oninput = (e) => {
  netSearchQuery = e.target.value;
  refreshNetwork();
};
$("net-type-chips").onclick = (e) => {
  const chip = e.target.closest(".dt-chip");
  if (!chip) return;
  netTypeFilter = chip.dataset.type;
  document.querySelectorAll("#net-type-chips .dt-chip").forEach((c) => c.classList.toggle("active", c === chip));
  refreshNetwork();
};
$("net-tbody").onclick = (e) => {
  const row = e.target.closest("tr[data-id]");
  if (!row) return;
  selectedNetId = row.dataset.id;
  refreshNetwork();
};
$("net-detail-tabs").onclick = (e) => {
  const tab = e.target.closest(".dt-subtab");
  if (!tab) return;
  selectedNetTab = tab.dataset.dtab;
  renderNetDetail();
};
$("net-detail-close").onclick = () => {
  selectedNetId = null;
  $("net-detail").classList.add("hidden");
  refreshNetwork();
};
$("net-copy-curl").onclick = () => {
  const req = netCache.find((r) => r.id === selectedNetId);
  if (!req) return;
  navigator.clipboard?.writeText(buildCurl(req)).catch(() => {});
  $("net-copy-curl").textContent = "Copied!";
  setTimeout(() => ($("net-copy-curl").textContent = "Copy cURL"), 1200);
};

// Elements controls
$("el-refresh").onclick = refreshDom;
$("el-search-btn").onclick = async () => {
  const q = $("el-search").value.trim();
  const box = $("el-search-results");
  if (!q) {
    box.classList.add("hidden");
    return;
  }
  const res = await sendPage({ type: "novaDev:searchDom", query: q });
  const hits = res && res.ok ? res.results || [] : [];
  box.classList.remove("hidden");
  if (!hits.length) {
    box.innerHTML = '<div class="dt-muted">No matching elements.</div>';
    return;
  }
  box.innerHTML = hits
    .map(
      (h, idx) => `<div class="dom-search-hit" data-hidx="${idx}">
        <span class="dom-tag">&lt;${esc(h.tag)}&gt;</span>
        ${h.elId ? "#" + esc(h.elId) : ""}
        ${h.cls ? "." + esc(h.cls) : ""}
      </div>`
    )
    .join("");
  box.querySelectorAll(".dom-search-hit").forEach((row) => {
    row.onclick = () => {
      const hit = hits[parseInt(row.dataset.hidx, 10)];
      if (hit) revealNodePath(hit.id, hit.path);
    };
  });
};
$("dom-tree").onclick = (e) => {
  const twist = e.target.closest("[data-twist]");
  if (twist) {
    toggleDomNode(parseInt(twist.dataset.twist, 10));
    return;
  }
  const line = e.target.closest(".dom-line[data-nid]");
  if (line) {
    selectDomNode(parseInt(line.dataset.nid, 10));
  }
};
$("el-inspector-tabs").onclick = (e) => {
  const tab = e.target.closest(".dt-subtab");
  if (!tab) return;
  selectedElTab = tab.dataset.etab;
  renderNodeInspector();
};
$("el-inspector-close").onclick = () => {
  selectedNodeDetails = null;
  $("el-inspector").classList.add("hidden");
};
$("el-delete-node").onclick = async () => {
  if (!selectedNodeId) return;
  const res = await sendPage({ type: "novaDev:deleteNode", nodeId: selectedNodeId });
  if (res && res.ok) {
    selectedNodeId = null;
    selectedNodeDetails = null;
    $("el-inspector").classList.add("hidden");
    refreshDom();
  }
};

// Console controls
$("con-clear").onclick = async () => {
  await sendBg({ type: "novaDev:clearConsole" });
  conHistory = [];
  renderConsole();
};
$("con-preserve").onchange = (e) => sendBg({ type: "novaDev:setConsolePreserve", preserve: e.target.checked });
$("con-filter").oninput = (e) => {
  conSearchQuery = e.target.value;
  renderConsole();
};
$("con-level-chips").onclick = (e) => {
  const chip = e.target.closest(".dt-chip");
  if (!chip) return;
  conLevelFilter = chip.dataset.level;
  document.querySelectorAll("#con-level-chips .dt-chip").forEach((c) => c.classList.toggle("active", c === chip));
  renderConsole();
};
$("con-repl").onsubmit = async (e) => {
  e.preventDefault();
  const input = $("con-input");
  const code = input.value.trim();
  if (!code) return;
  input.value = "";
  conHistory.push({ level: "eval-in", text: "> " + code, ts: Date.now() });
  renderConsole();
  const res = await sendPage({ type: "novaDev:evalJs", code });
  if (res && res.ok) {
    conHistory.push({ level: "eval-out", text: "← " + res.result, ts: Date.now() });
  } else {
    conHistory.push({ level: "error", text: (res && res.error) || "Evaluation failed", ts: Date.now() });
  }
  renderConsole();
  $("con-list").scrollTop = $("con-list").scrollHeight;
};

// Sources controls
$("src-refresh").onclick = refreshSources;
$("src-filter").oninput = renderSourcesList;
$("src-copy").onclick = () => {
  if (!selectedSourceText) return;
  navigator.clipboard?.writeText(selectedSourceText).catch(() => {});
  $("src-copy").textContent = "Copied!";
  setTimeout(() => ($("src-copy").textContent = "Copy"), 1200);
};

// Application controls
$("app-refresh").onclick = refreshApplication;
$("app-subtabs").onclick = (e) => {
  const tab = e.target.closest(".dt-subtab");
  if (!tab) return;
  appSubTab = tab.dataset.atab;
  refreshApplication();
};

// Picked element push from background.js
browser.runtime.onMessage.addListener((msg) => {
  if (!msg || msg.type !== "novaDev:pickedNode") return;
  switchPanel("elements");
  (async () => {
    if (!domRoot) await refreshDom();
    await revealNodePath(msg.nodeId, msg.path || []);
  })();
});

// Init + lightweight live polling for active Network / Console panels
refreshTabList().then(() => {
  refreshNetwork();
});
setInterval(() => {
  refreshTabList();
  if (activePanel === "network") refreshNetwork();
  else if (activePanel === "console") {
    sendBg({ type: "novaDev:getConsole" }).then((res) => {
      if (res && res.ok && Array.isArray(res.logs)) {
        const evalLocal = conHistory.filter((x) => x.level === "eval-in" || x.level === "eval-out");
        conHistory = [...res.logs, ...evalLocal].sort((a, b) => (a.ts || 0) - (b.ts || 0));
        renderConsole();
      }
    });
  }
}, 1500);
