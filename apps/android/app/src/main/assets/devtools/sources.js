import { text as ui } from "./ui.js";
import { byId, el, group, icon, report } from "./ui.js";
import { loadProperties } from "./console.js";

const LINE_HEIGHT = 26;

function fileName(url) {
  return url.split(/[?#]/, 1)[0].split("/").pop() || url;
}

export function sources(call, on, showPanel) {
  const picker = byId("scripts");
  const editor = byId("editor");
  const source = byId("sourceLines");
  const execution = byId("execution");
  const steps = document.querySelectorAll("[data-step]");
  const stack = byId("frames");
  const scopes = byId("scopes");
  const scripts = new Map();
  const breakpoints = new Map();
  const pending = new Set();
  let enabled = false;
  let paused, frame, script, lines;

  function controls() {
    execution.disabled = !enabled;
    execution.replaceChildren(icon(paused ? "resume" : "pause"), paused ? ui("downloads.resume") : ui("downloads.pause"));
    for (const button of steps) button.disabled = !paused || !enabled;
    byId("debugState").textContent = paused ? ui("downloads.paused") + " · " + paused.reason : enabled ? ui("common.enabled") : "";
  }

  execution.onclick = () => call(paused ? "Debugger.resume" : "Debugger.pause").catch(report);
  for (const button of steps) {
    button.onclick = () => call("Debugger." + button.dataset.step).catch(report);
  }

  function addScript(info) {
    if (scripts.has(info.scriptId)) return;
    const { scriptId, url, startLine = 0, startColumn = 0 } = info;
    const name = url ? fileName(url) + " · " + url : "script:" + scriptId;
    const option = el("option", name + (startLine || startColumn ? " · " + (startLine + 1) : ""));
    option.value = scriptId;
    picker.append(option);
    scripts.set(scriptId, { scriptId, url, startLine, startColumn });
  }

  on("Debugger.scriptParsed", info => {
    if (!info.url || /^(?:chrome(?:-extension)?|devtools|v8|extensions|node|internal):/i.test(info.url)) return;
    addScript(info);
  });

  function lineKey(line) {
    return (script.url || "script:" + script.scriptId) + ":" + line;
  }

  async function toggleBreakpoint(line) {
    const key = lineKey(line);
    if (pending.has(key)) return;
    pending.add(key);
    const { scriptId, url, startLine, startColumn } = script;
    const location = { lineNumber: line, columnNumber: line === startLine ? startColumn : 0 };
    try {
      if (breakpoints.has(key)) {
        await call("Debugger.removeBreakpoint", { breakpointId: breakpoints.get(key) });
        breakpoints.delete(key);
      } else {
        const result = url
          ? await call("Debugger.setBreakpointByUrl", { url, ...location })
          : await call("Debugger.setBreakpoint", { location: { scriptId, ...location } });
        breakpoints.set(key, result.breakpointId);
      }
    } catch (error) {
      report(error);
    } finally {
      pending.delete(key);
      render();
    }
  }

  // Only mount the visible lines of large scripts, keeping CDP's absolute, zero-based positions.
  function render() {
    if (!lines || byId("sources").hidden) return;
    const first = Math.max(0, Math.floor(editor.scrollTop / LINE_HEIGHT) - 8);
    const last = Math.min(lines.length, first + Math.ceil(editor.clientHeight / LINE_HEIGHT) + 16);
    const rows = document.createDocumentFragment();
    for (let i = first; i < last; i++) {
      const line = script.startLine + i;
      const key = lineKey(line);
      const row = el("div", null, "sourceLine");
      row.style.height = LINE_HEIGHT + "px";
      if (frame?.location.scriptId === script.scriptId && frame.location.lineNumber === line) {
        row.classList.add("current");
      }
      const number = el("button", String(line + 1));
      number.disabled = pending.has(key);
      number.setAttribute("aria-pressed", String(breakpoints.has(key)));
      number.setAttribute("aria-label", "Debugger.setBreakpoint · " + (line + 1));
      number.onclick = () => toggleBreakpoint(line);
      row.append(number, lines[i]);
      rows.append(row);
    }
    source.style.paddingTop = first * LINE_HEIGHT + "px";
    source.style.paddingBottom = (lines.length - last) * LINE_HEIGHT + "px";
    source.replaceChildren(rows);
  }

  editor.onscroll = render;
  window.addEventListener("resize", render);

  function clearSource(text) {
    lines = null;
    source.style.padding = "0";
    source.replaceChildren(el("p", text, "empty"));
    editor.scrollTop = editor.scrollLeft = 0;
  }

  async function openScript(target) {
    if (!target) return;
    picker.value = target.scriptId;
    if (script !== target) {
      script = target;
      clearSource(ui("common.loading"));
      try {
        const { scriptSource } = await call("Debugger.getScriptSource", { scriptId: target.scriptId });
        if (script !== target) return;
        lines = scriptSource.split(/\r\n|[\n\r\u2028\u2029]/);
      } catch (error) {
        if (script === target) {
          script = null;
          clearSource(error.message);
        }
        return;
      }
    }
    if (!lines) return;
    render();
    if (frame?.location.scriptId === target.scriptId) {
      const index = frame.location.lineNumber - target.startLine;
      editor.scrollTop = Math.max(0, index * LINE_HEIGHT - editor.clientHeight / 2);
      render();
    }
  }
  picker.onchange = () => openScript(scripts.get(picker.value));

  function selectFrame(item) {
    frame = item;
    for (const [i, button] of Array.from(stack.children).entries()) {
      button.setAttribute("aria-pressed", String(paused.callFrames[i] === frame));
    }
    const { scriptId } = frame.location;
    // Anonymous scripts stay out of the picker until execution actually stops in one.
    if (!scripts.has(scriptId)) addScript({ scriptId, url: frame.url });
    openScript(scripts.get(scriptId));
    scopes.replaceChildren();
    for (const scope of frame.scopeChain) {
      const { objectId } = scope.object;
      if (!objectId) continue;
      const list = el("div");
      const label = scope.type + (scope.name ? " · " + scope.name : "");
      const section = group(label, list, !scopes.childElementCount && scope.type !== "global");
      const load = () => {
        if (section.open && !list.hasChildNodes()) loadProperties(call, objectId, list);
      };
      section.ontoggle = load;
      scopes.append(section);
      load();
    }
  }

  on("Debugger.paused", event => {
    paused = event;
    showPanel();
    controls();
    byId("debugger").hidden = false;
    stack.replaceChildren();
    for (const item of event.callFrames) {
      const { scriptId, lineNumber, columnNumber } = item.location;
      const url = scripts.get(scriptId)?.url || item.url || "script:" + scriptId;
      const button = el("button", (item.functionName || "(anonymous)") + " · " +
        fileName(url) + ":" + (lineNumber + 1) + ":" + (columnNumber + 1));
      button.title = url;
      button.onclick = () => selectFrame(item);
      stack.append(button);
    }
    if (event.callFrames.length) selectFrame(event.callFrames[0]);
    byId("debugger").scrollTop = 0;
  });

  function resume() {
    paused = frame = null;
    stack.replaceChildren();
    scopes.replaceChildren();
    byId("debugger").hidden = true;
    controls();
    render();
  }
  on("Debugger.resumed", resume);

  function clearScripts() {
    script = null;
    scripts.clear();
    for (const key of breakpoints.keys()) {
      if (key.startsWith("script:")) breakpoints.delete(key);
    }
    const placeholder = el("option", ui("devtools.sources"));
    placeholder.value = "";
    placeholder.disabled = placeholder.selected = true;
    picker.replaceChildren(placeholder);
    clearSource(ui("devtools.sources"));
    resume();
  }
  // URL breakpoints survive navigation in the same debugger session.
  on("Runtime.executionContextsCleared", clearScripts);

  function reset() {
    enabled = false;
    breakpoints.clear();
    pending.clear();
    clearScripts();
  }
  reset();
  return { reset, render, ready() { enabled = true; controls(); } };
}
