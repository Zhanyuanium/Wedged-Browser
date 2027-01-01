import { text as ui } from "./ui.js";
import { byId, report } from "./ui.js";
import { elements } from "./elements.js";
import { consolePanel } from "./console.js";
import { network } from "./network.js";
import { sources } from "./sources.js";

const status = byId("connection");
const endpoint = new URLSearchParams(location.search).get("ws");
const pending = new Map();
const handlers = new Map();
let socket;
let sequence = 0;
let retries = 0;
let retryTimer;
let stableTimer;

function call(method, params = {}) {
  return new Promise((resolve, reject) => {
    if (socket?.readyState !== WebSocket.OPEN) throw new Error("CDP disconnected");
    const id = ++sequence;
    pending.set(id, { resolve, reject });
    socket.send(JSON.stringify({ id, method, params }));
  });
}

function on(method, handle) {
  handlers.set(method, handle);
}

function receive(event) {
  const { id, method, params, result, error } = JSON.parse(event.data);
  if (method) {
    handlers.get(method)?.(params);
    return;
  }
  const request = pending.get(id);
  if (!request) return;
  pending.delete(id);
  if (error) request.reject(new Error(error.message));
  else request.resolve(result);
}

const dom = elements(call, on);
const logs = consolePanel(call, on);
const requests = network(call, on);
const tabs = document.querySelectorAll("[data-panel]");
const sourceTab = document.querySelector('[data-panel="sources"]');
const scripts = sources(call, on, () => {
  sourceTab.click();
  sourceTab.scrollIntoView({ block: "nearest", inline: "nearest" });
});
for (const tab of tabs) {
  tab.onclick = () => {
    for (const item of tabs) {
      item.setAttribute("aria-pressed", String(item === tab));
      byId(item.dataset.panel).hidden = item !== tab;
    }
    if (tab.dataset.panel === "elements") dom.refresh();
    else dom.hideHighlight();
    if (tab.dataset.panel === "console") logs.scrollToEnd();
    if (tab.dataset.panel === "network") requests.render();
    if (tab.dataset.panel === "sources") scripts.render();
  };
}

function state(name, text) {
  status.dataset.state = name;
  status.textContent = text;
  status.disabled = name !== "offline";
}

function disconnected() {
  clearTimeout(stableTimer);
  for (const request of pending.values()) {
    request.reject(new DOMException("CDP disconnected", "AbortError"));
  }
  pending.clear();
  scripts.reset();
  state("offline", ui("common.retry"));
  if (retries < 3) retryTimer = setTimeout(connect, 400 * 2 ** retries++);
}

function connect() {
  clearTimeout(retryTimer);
  state("connecting", ui("common.loading"));
  socket = new WebSocket("ws://" + endpoint);
  socket.addEventListener("message", receive);
  socket.addEventListener("close", disconnected);
  socket.addEventListener("open", () => {
    state("live", ui("common.enabled"));
    stableTimer = setTimeout(() => { retries = 0; }, 5000);
    logs.reset();
    requests.reset();
    // CDP requires DOM before CSS and Overlay. Enable all domains even for hidden panels.
    for (const domain of ["Runtime", "Log", "Network", "Page"]) call(domain + ".enable").catch(report);
    call("DOM.enable").catch(report);
    call("CSS.enable").catch(report);
    call("Overlay.enable").catch(report);
    call("Debugger.enable").then(scripts.ready).catch(report);
    dom.start();
  });
}

status.onclick = connect;
if (/^localhost\/devtools\/page\/[A-Za-z0-9_-]+$/.test(endpoint)) connect();
else report(new Error("Invalid CDP endpoint"));
