(() => {
  const api = globalThis.chrome ?? globalThis.browser;
  if (api.offscreen) return;
  let frame;
  api.offscreen = {
    async hasDocument() { return !!frame; },
    async createDocument({url}) {
      if (frame) throw new Error("Only one offscreen document is supported");
      const target = new URL(url, location.href);
      if (target.protocol !== location.protocol || target.host !== location.host)
        throw new Error("Expected a local extension document");
      frame = document.createElement("iframe");
      frame.hidden = true;
      frame.src = target.href;
      await new Promise((resolve, reject) => {
        frame.onload = () => resolve();
        frame.onerror = () => { frame.remove(); frame = null; reject(new Error("Offscreen load failed")); };
        document.body.appendChild(frame);
      });
    },
    async closeDocument() { frame?.remove(); frame = null; }
  };
})();
