import catalog from "./locale.js";

export const text = key => catalog.strings[key];
document.documentElement.lang = catalog.locale;
for (const node of document.querySelectorAll("[data-text]")) node.textContent = text(node.dataset.text);
for (const node of document.querySelectorAll("[data-label]")) node.setAttribute("aria-label", text(node.dataset.label));
for (const node of document.querySelectorAll("[data-placeholder]")) node.placeholder = text(node.dataset.placeholder);

export const byId = id => document.getElementById(id);

export function el(tag, text, className) {
  const item = document.createElement(tag);
  if (text != null) item.textContent = text;
  if (className) item.className = className;
  return item;
}

export function icon(id) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  const use = document.createElementNS(svg.namespaceURI, "use");
  use.setAttribute("href", "#" + id);
  svg.append(use);
  return svg;
}

export function detail(panel, title, close) {
  const heading = el("div", null, "heading");
  const dismiss = el("button");
  dismiss.setAttribute("aria-label", text("common.close"));
  dismiss.append(icon("close"));
  dismiss.onclick = close;
  heading.append(el("strong", title), dismiss);
  panel.replaceChildren(heading);
  panel.scrollTop = 0;
  panel.hidden = false;
}

export function group(title, content, open = true) {
  const section = el("details");
  section.open = open;
  const summary = el("summary");
  summary.append(icon("arrow"), title);
  section.append(summary, content);
  return section;
}

export function pairs(entries) {
  const list = el("dl", null, "code");
  for (const [name, value] of entries) list.append(el("dt", name), el("dd", value));
  return list;
}

let dismissTimer;
export function report(error) {
  if (error.name === "AbortError") return;
  const notice = byId("notice");
  notice.textContent = error.message;
  notice.hidden = false;
  clearTimeout(dismissTimer);
  dismissTimer = setTimeout(() => { notice.hidden = true; }, 6000);
}
