// Host contract: keep a registry of real Chromium IDs per WebView, and
// resolve tab/window queries against the shell's active content tab.
// Reply with {kind:"wedged.reply", requestId, result, popupTabIds, error?}.
// Only the registry may supply results. A native fallback would return the
// focused popup when no content tab can be resolved.
(() => {
  const api = globalThis.chrome;
  const bridge = globalThis.window?.chrome?.webview ?? api.webview;
  const channel = "wedged.registry.v1";
  const pending = new Map();
  const ports = new Set();
  const methods = {
    tabs: ["query", "create", "update", "remove"],
    windows: ["getCurrent", "getAll", "getLastFocused"],
    action: ["setBadgeText", "setBadgeBackgroundColor", "setIcon"]
  };
  const popup = typeof document !== "undefined" && document.currentScript?.src.endsWith("/_wedged_wv2_shim_ui.js");
  const selfId = popup && api.tabs?.getCurrent
    ? new Promise(resolve => api.tabs.getCurrent(t => resolve(t?.id)))
    : Promise.resolve(undefined);

  function reply(data) {
    if (data?.kind !== "wedged.reply") return;
    const call = pending.get(data.requestId);
    if (!call) return;
    pending.delete(data.requestId);
    clearTimeout(call.timer);
    if (data.error) call.reject(new Error(data.error));
    else call.resolve(data);
  }
  bridge?.addEventListener("message", event => reply(event.data));

  // Workers have no window. A connected extension document or isolated
  // content probe transports only the allowlisted registry operations.
  if (!popup) {
    api.runtime.onConnect.addListener(port => {
      if (port.name !== channel || port.sender?.id !== api.runtime.id) return;
      port.onDisconnect.addListener(() => ports.delete(port));
      port.onMessage.addListener(message => {
        if (message?.kind === "ready") {
          ports.add(port);
          const tabId = port.sender.tab?.id;
          if (Number.isInteger(tabId)) port.postMessage({kind:"wedged.probe", extensionId:api.runtime.id, tabId, popup:message.popup});
          for (const call of pending.values()) if (!call.sent) dispatch(call);
        } else reply(message);
      });
    });
  }
  function dispatch(call) {
    const transport = bridge ?? ports.values().next().value;
    if (!transport) return;
    call.sent = true;
    transport.postMessage(call.request);
  }
  if (bridge && popup) {
    selfId.then(tabId => {
      if (Number.isInteger(tabId))
        bridge.postMessage({kind:"wedged.probe", extensionId:api.runtime.id, tabId, popup:true});
    });
    const port = api.runtime.connect({name:channel});
    port.onMessage.addListener(data => bridge.postMessage(data));
    const relay = e => {
      if (e.data?.kind === "wedged.reply") port.postMessage(e.data);
    };
    bridge.addEventListener("message", relay);
    port.onDisconnect.addListener(() => bridge.removeEventListener("message", relay));
    port.postMessage({kind:"ready", popup:true});
  }

  async function route(method, args) {
    const popupTabId = await selfId;
    const requestId = crypto.randomUUID();
    const request = {kind:"wedged.route", extensionId:api.runtime.id, requestId, method, args, popupTabId};
    const {result, popupTabIds = []} = await new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        pending.delete(requestId);
        reject(new Error("Wedged tab registry unavailable"));
      }, 5000);
      const call = {request, resolve, reject, timer};
      pending.set(requestId, call);
      dispatch(call);
    });
    const excluded = new Set([...popupTabIds, popupTabId]);
    const content = tab => Number.isInteger(tab?.id) && !excluded.has(tab.id) && !tab.isPopup;
    const cleanWindow = win => win?.tabs ? {...win, tabs:win.tabs.filter(content)} : win;
    if (method === "tabs.query") return result.filter(content);
    if (method === "windows.getAll") return result.map(cleanWindow);
    if (method.startsWith("windows.")) return cleanWindow(result);
    return result;
  }
  for (const [group, names] of Object.entries(methods)) {
    for (const name of names) {
      if (typeof api[group]?.[name] !== "function") continue;
      api[group][name] = (...args) => {
        const callback = typeof args.at(-1) === "function" ? args.pop() : null;
        const task = route(group + "." + name, args);
        if (!callback) return task;
        task.then(callback, () => callback(group === "tabs" && name === "query" ? [] : undefined));
      };
    }
  }
})();
