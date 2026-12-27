// The background reads sender.tab.id from Chromium, never from page JS.
(() => {
  const bridge = window.chrome?.webview;
  if (!bridge || window.top !== window || globalThis.__wedgedTabProbe) return;
  globalThis.__wedgedTabProbe = true;
  const port = chrome.runtime.connect({name:"wedged.registry.v1"});
  port.onMessage.addListener(data => bridge.postMessage({...data, extensionId:chrome.runtime.id}));
  const reply = event => {
    if (event.data?.kind === "wedged.reply") port.postMessage(event.data);
  };
  bridge.addEventListener("message", reply);
  port.onDisconnect.addListener(() => {
    globalThis.__wedgedTabProbe = false;
    bridge.removeEventListener("message", reply);
  });
  port.postMessage({kind:"ready", popup:false});
})();
