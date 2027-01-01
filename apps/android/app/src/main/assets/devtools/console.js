import { text as ui } from "./ui.js";
import { byId, el, icon, report } from "./ui.js";

function describe(remote) {
  if (remote.unserializableValue != null) return remote.unserializableValue;
  if ("value" in remote) return String(remote.value);
  const name = remote.description ?? remote.type;
  const preview = remote.preview;
  if (!preview?.properties.length || remote.subtype === "error") return name;
  const values = preview.properties.slice(0, 5).map(p => p.name + ": " + (p.value ?? p.type));
  if (preview.overflow || preview.properties.length > 5) values.push("…");
  return name + " { " + values.join(", ") + " }";
}

function stack(trace) {
  return (trace?.callFrames ?? []).map(frame =>
    "\n    at " + (frame.functionName || "(anonymous)") + " (" + frame.url + ":" +
    (frame.lineNumber + 1) + ":" + (frame.columnNumber + 1) + ")"
  ).join("");
}

function exception(details) {
  const message = details.exception ? describe(details.exception) : details.text;
  return message.includes("\n    at ") ? message : message + stack(details.stackTrace);
}

function severity(type) {
  if (["error", "assert"].includes(type)) return "Error";
  return type === "warning" ? "Warn" : "Info";
}

export async function loadProperties(call, objectId, list) {
  list.textContent = ui("common.loading");
  try {
    const { result, exceptionDetails } = await call("Runtime.getProperties", { objectId, ownProperties: true });
    if (exceptionDetails) throw new Error(exception(exceptionDetails));
    list.replaceChildren();
    for (const property of result) {
      const row = el("div");
      row.append(el("span", property.name + ": ", "key"),
        property.value ? remoteValue(call, property.value) : "(accessor)");
      list.append(row);
    }
    if (!result.length) list.textContent = "{}";
  } catch (error) {
    list.textContent = error.message;
  }
}

function remoteValue(call, remote) {
  const text = describe(remote);
  if (!remote.objectId) return document.createTextNode(text);
  const wrapper = el("span");
  const button = el("button", null, "object");
  button.append(icon("arrow"), el("span", text));
  button.setAttribute("aria-expanded", "false");
  const list = el("div", null, "properties");
  list.hidden = true;
  button.onclick = () => {
    list.hidden = !list.hidden;
    button.setAttribute("aria-expanded", String(!list.hidden));
    if (!list.hidden && !list.hasChildNodes()) loadProperties(call, remote.objectId, list);
  };
  wrapper.append(button, list);
  return wrapper;
}

export function consolePanel(call, on) {
  const logs = byId("logs");
  const level = byId("level");
  const input = byId("expression");
  let generation = 0;

  function scrollToEnd() {
    logs.scrollTop = logs.scrollHeight;
  }

  function revealInput() {
    requestAnimationFrame(() => {
      if (byId("console").hidden || document.activeElement !== input) return;
      scrollToEnd();
      input.scrollIntoView({ block: "nearest" });
    });
  }
  input.addEventListener("focus", revealInput);
  window.visualViewport?.addEventListener("resize", revealInput);

  function filtered(row) {
    return level.value !== "All" && row.dataset.level !== level.value;
  }

  function append(kind, ...parts) {
    const follow = logs.scrollHeight - logs.scrollTop - logs.clientHeight < 32;
    const row = el("div", null, "log");
    row.dataset.level = kind;
    row.hidden = filtered(row);
    for (const part of parts) {
      if (row.childNodes.length) row.append(" ");
      row.append(typeof part === "string" ? part : remoteValue(call, part));
    }
    logs.append(row);
    if (logs.childElementCount > 1000) logs.firstElementChild.remove();
    if (follow) scrollToEnd();
  }

  function reset() {
    generation++;
    logs.replaceChildren();
  }

  level.onchange = () => {
    for (const row of logs.children) row.hidden = filtered(row);
    scrollToEnd();
  };
  byId("clearLogs").onclick = () => {
    reset();
    call("Runtime.discardConsoleEntries").catch(report);
    call("Runtime.releaseObjectGroup", { objectGroup: "wedged-repl" }).catch(report);
    call("Log.clear").catch(report);
  };
  on("Runtime.consoleAPICalled", ({ type, args, stackTrace }) => {
    if (type === "clear") return reset();
    append(severity(type), ...args, ...(type === "trace" ? [stack(stackTrace)] : []));
  });
  on("Runtime.exceptionThrown", ({ exceptionDetails }) => append("Error", exception(exceptionDetails)));
  on("Log.entryAdded", ({ entry }) => {
    append(severity(entry.level), entry.text + stack(entry.stackTrace), ...(entry.args ?? []));
  });

  byId("repl").onsubmit = async event => {
    event.preventDefault();
    const expression = input.value;
    if (!expression.trim()) return;
    const current = generation;
    input.value = "";
    append("Info", expression);
    try {
      const { result, exceptionDetails } = await call("Runtime.evaluate", {
        expression, includeCommandLineAPI: true, generatePreview: true, awaitPromise: true,
        objectGroup: "wedged-repl"
      });
      if (generation !== current) return;
      if (exceptionDetails) append("Error", exception(exceptionDetails));
      else append("Info", result);
    } catch (error) {
      if (generation === current && error.name !== "AbortError") append("Error", error.message);
    }
  };
  return { reset, scrollToEnd };
}
