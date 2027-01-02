import { text as ui } from "./ui.js";
import { byId, detail, el, group, pairs, report } from "./ui.js";

const MAX_REQUESTS = 500;

function size(bytes) {
  if (bytes == null) return "";
  if (bytes < 1024) return bytes + " B";
  return (bytes / 1024).toFixed(1) + " KB";
}

function name(url) {
  try {
    const parsed = new URL(url);
    return parsed.pathname.split("/").pop() || parsed.host || url;
  } catch {
    return url;
  }
}

export function network(call, on) {
  const table = byId("requests");
  const type = byId("type");
  const panel = byId("request");
  const latest = new Map();
  const rows = [];
  const types = new Set();
  let selected, timer;

  function deselect() {
    selected?.row.classList.remove("selected");
    selected = null;
    panel.hidden = true;
    panel.replaceChildren();
  }

  function reset() {
    deselect();
    latest.clear();
    rows.length = 0;
    table.replaceChildren();
    render();
  }

  function inspect(item) {
    deselect();
    selected = item;
    item.row.classList.add("selected");
    detail(panel, item.request.method + " " + item.request.url, deselect);
    panel.append(el("pre", item.request.url));
    const requestHeaders = item.response?.requestHeaders ?? item.request.headers;
    panel.append(group("Request headers", pairs(Object.entries(requestHeaders ?? {}))));
    if (item.response) {
      panel.append(group("Response headers", pairs(Object.entries(item.response.headers))));
    }
    const body = el("pre", ui("common.loading"));
    panel.append(group("Response body", body));
    if (item.error) body.textContent = item.error;
    else if (item.redirect) body.textContent = "HTTP 3xx";
    else if (item.end != null) {
      body.textContent = ui("common.loading");
      call("Network.getResponseBody", { requestId: item.id }).then(result => {
        body.textContent = (result.base64Encoded ? "Base64\n" : "") + result.body;
      }).catch(error => { body.textContent = error.message; });
    }
  }

  function render() {
    clearTimeout(timer);
    timer = null;
    if (byId("network").hidden) return;
    const now = performance.now() / 1000;
    let visible = 0;
    let active = false;
    let start = Infinity;
    let right = -Infinity;
    for (const item of rows) {
      start = Math.min(start, item.start);
      if (item.end == null) active = true;
      right = Math.max(right, item.end ?? item.start + (now - item.arrival));
    }
    const span = Math.max(0.001, right - start);
    for (const item of rows) {
      const { row } = item;
      row.hidden = type.value !== "All" && type.value !== item.type;
      if (row.hidden) continue;
      visible++;
      const elapsed = Math.max(0, item.end == null ? now - item.arrival : item.end - item.start);
      const cells = row.cells;
      if (item.dirty || item.end == null) {
        const status = item.response?.status;
        row.classList.toggle("failed", !!item.error || status >= 400);
        cells[1].textContent = item.error ? "Failed" : (status ?? "Pending");
        cells[3].textContent = item.type;
        cells[4].textContent = size(item.bytes);
        cells[5].textContent = (elapsed * 1000).toFixed(1);
        item.dirty = false;
      }
      item.bar.style.marginLeft = 100 * (item.start - start) / span + "%";
      item.bar.style.width = 100 * elapsed / span + "%";
    }
    byId("count").textContent = visible + " / " + rows.length;
    byId("waiting").hidden = rows.length > 0;
    if (active) timer = setTimeout(render, 120);
  }

  function update(item) {
    item.dirty = true;
    if (!types.has(item.type)) {
      types.add(item.type);
      type.append(el("option", item.type));
    }
    if (!timer && !byId("network").hidden) timer = setTimeout(render, 60);
  }

  function finish(item, timestamp, bytes) {
    item.end = timestamp;
    if (bytes >= 0) item.bytes = bytes;
    update(item);
    if (selected === item) inspect(item);
  }

  on("Network.requestWillBeSent", ({ requestId, request, timestamp, type, redirectResponse }) => {
    const previous = latest.get(requestId);
    if (previous && redirectResponse) {
      previous.redirect = true;
      previous.response = redirectResponse;
      finish(previous, timestamp, redirectResponse.encodedDataLength);
    }
    const row = el("tr");
    row.hidden = true;
    const bar = el("div", null, "waterfall");
    const item = {
      id: requestId, request, type: type ?? "Other", start: timestamp,
      arrival: performance.now() / 1000, row, bar
    };
    row.tabIndex = 0;
    row.title = request.url;
    row.append(el("td", name(request.url)), el("td"), el("td", request.method),
      el("td"), el("td"), el("td"), el("td"));
    row.lastElementChild.append(bar);
    row.onclick = () => selected === item ? deselect() : inspect(item);
    row.onkeydown = event => { if (event.key === "Enter") row.click(); };
    latest.set(requestId, item);
    rows.push(item);
    if (rows.length > MAX_REQUESTS) {
      const oldest = rows.shift();
      if (selected === oldest) deselect();
      if (latest.get(oldest.id) === oldest) latest.delete(oldest.id);
      oldest.row.remove();
    }
    table.append(row);
    update(item);
  });
  on("Network.responseReceived", ({ requestId, response, type }) => {
    const item = latest.get(requestId);
    if (!item) return;
    item.response = response;
    item.type = type;
    update(item);
    if (selected === item) inspect(item);
  });
  on("Network.dataReceived", ({ requestId, encodedDataLength }) => {
    const item = latest.get(requestId);
    if (!item) return;
    item.bytes = (item.bytes ?? 0) + encodedDataLength;
    update(item);
  });
  on("Network.loadingFinished", ({ requestId, timestamp, encodedDataLength }) => {
    const item = latest.get(requestId);
    if (item) finish(item, timestamp, encodedDataLength);
  });
  on("Network.loadingFailed", ({ requestId, timestamp, errorText }) => {
    const item = latest.get(requestId);
    if (!item) return;
    item.error = errorText;
    finish(item, timestamp);
  });
  type.onchange = render;
  byId("clearRequests").onclick = reset;
  byId("reload").onclick = () => {
    reset();
    call("Page.reload").catch(report);
  };
  return { reset, render };
}
