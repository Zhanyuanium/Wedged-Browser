import { text as ui } from "./ui.js";
import { byId, detail, el, group, icon, pairs, report } from "./ui.js";

const highlightConfig = {
  showInfo: true,
  contentColor: { r: 75, g: 145, b: 255, a: 0.4 },
  paddingColor: { r: 117, g: 208, b: 130, a: 0.45 },
  borderColor: { r: 255, g: 211, b: 96, a: 0.65 },
  marginColor: { r: 255, g: 145, b: 60, a: 0.4 },
};

function children(node) {
  const items = [...(node.shadowRoots ?? []), ...(node.children ?? [])];
  if (node.contentDocument) items.push(node.contentDocument);
  if (node.templateContent) items.push(node.templateContent);
  return items;
}

function attributes(node) {
  const entries = [];
  for (let i = 0; i < node.attributes?.length; i += 2) {
    entries.push([node.attributes[i], node.attributes[i + 1]]);
  }
  return entries;
}

function preview(value) {
  return value.length > 90 ? value.slice(0, 90) + "…" : value;
}

function label(node) {
  const button = el("button");
  if (node.nodeType === 1) {
    button.append(el("span", "<" + node.localName, "tag"));
    for (const [name, value] of attributes(node)) {
      button.append(el("span", " " + name, "key"), el("span", '="' + preview(value) + '"', "attr"));
    }
    button.append(el("span", ">", "tag"));
  } else {
    button.append(el("span", node.nodeName, "tag"));
  }
  const text = node.nodeValue || node.children?.find(child => child.nodeType === 3)?.nodeValue;
  if (text) button.append(el("span", " " + preview(text.trim()), "preview"));
  return button;
}

export function elements(call, on) {
  const tree = byId("tree");
  const styles = byId("styles");
  const query = byId("query");
  const nodes = new Map();
  const expanded = new Set();
  const dirty = new Map();
  let root, selected, matches, visible;
  let documentVersion = 0;
  let filterVersion = 0;
  let filterTimer, frame, refreshTimer, detailsTimer;

  function index(node, parentId) {
    node.parentId = parentId;
    nodes.set(node.nodeId, node);
    for (const child of children(node)) index(child, node.nodeId);
  }

  function remove(node) {
    nodes.delete(node.nodeId);
    expanded.delete(node.nodeId);
    for (const child of children(node)) remove(child);
  }

  function nodeLabel(node) {
    const button = label(node);
    button.onclick = () => select(node);
    return button;
  }

  function branch(node) {
    const id = node.nodeId;
    const container = el("div", null, "branch");
    container.id = "branch-" + id;
    const row = el("div", null, "node");
    row.classList.toggle("selected", selected === id);
    row.classList.toggle("match", !!matches?.has(id));
    const items = children(node);
    const open = visible != null || expanded.has(id);
    const toggle = el(items.length ? "button" : "span", null, "toggle");
    if (items.length) {
      toggle.append(icon("arrow"));
      toggle.disabled = !!visible;
      toggle.setAttribute("aria-label", open ? "Collapse" : "Expand");
      toggle.setAttribute("aria-expanded", String(open));
      toggle.onclick = () => {
        if (open) expanded.delete(id);
        else expanded.add(id);
        container.replaceWith(branch(node));
      };
    }
    row.append(toggle, nodeLabel(node));
    container.append(row);
    if (open) for (const child of items) {
      if (!visible || visible.has(child.nodeId)) container.append(branch(child));
    }
    return container;
  }

  function draw() {
    dirty.clear();
    if (!root || byId("elements").hidden) return;
    tree.replaceChildren(visible && !visible.size ? el("p", ui("find.noMatches"), "empty") : branch(root));
  }

  function updateBranches() {
    frame = null;
    for (const [id, structural] of dirty) {
      const node = nodes.get(id);
      const container = byId("branch-" + id);
      if (!node || !container) continue;
      if (structural) container.replaceWith(branch(node));
      else container.firstElementChild.lastElementChild.replaceWith(nodeLabel(node));
    }
    dirty.clear();
  }

  async function filter() {
    const version = ++filterVersion;
    const text = query.value.trim();
    if (!text || !root) {
      matches = visible = null;
      byId("matches").textContent = "";
    } else {
      // A text search need not be a valid CSS selector.
      const result = await call("DOM.querySelectorAll", { nodeId: root.nodeId, selector: text }).catch(() => null);
      if (version !== filterVersion) return;
      matches = new Set(result?.nodeIds ?? []);
      const needle = text.toLowerCase();
      for (const node of nodes.values()) {
        if ([node.nodeName, node.nodeValue, ...(node.attributes ?? [])]
          .some(value => value?.toLowerCase().includes(needle))) matches.add(node.nodeId);
      }
      visible = new Set();
      for (let id of matches) {
        while (id && !visible.has(id)) {
          visible.add(id);
          id = nodes.get(id)?.parentId;
        }
      }
      byId("matches").textContent = String(matches.size);
    }
    draw();
  }

  function hideHighlight() {
    if (selected) call("Overlay.hideHighlight").catch(report);
  }

  function deselect() {
    hideHighlight();
    tree.querySelector(".selected")?.classList.remove("selected");
    selected = null;
    styles.hidden = true;
    styles.replaceChildren();
  }

  function showDetails(node) {
    const nodeId = node.nodeId;
    const scroll = styles.scrollTop;
    detail(styles, node.localName || node.nodeName, deselect);
    const attrs = attributes(node);
    if (attrs.length) styles.append(group("Attributes", pairs(attrs)));
    if (node.nodeType === 1) {
      const computed = el("div", ui("common.loading"));
      styles.append(group("Computed styles", computed));
      call("CSS.getComputedStyleForNode", { nodeId }).then(({ computedStyle }) => {
        computed.replaceChildren(pairs(computedStyle.map(({ name, value }) => [name, value])));
        if (computed.isConnected) styles.scrollTop = scroll;
      }).catch(error => { computed.textContent = error.message; });
    }
    const html = el("pre", ui("common.loading"));
    styles.append(group("OuterHTML", html));
    call("DOM.getOuterHTML", { nodeId }).then(({ outerHTML }) => {
      html.textContent = outerHTML;
    }).catch(error => { html.textContent = error.message; });
  }

  function select(node) {
    tree.querySelector(".selected")?.classList.remove("selected");
    selected = node.nodeId;
    byId("branch-" + selected)?.firstElementChild.classList.add("selected");
    styles.scrollTop = 0;
    call("Overlay.highlightNode", { nodeId: selected, highlightConfig }).catch(report);
    showDetails(node);
  }

  function changed(id, structural = true) {
    if (selected && !nodes.has(selected)) deselect();
    if (byId("elements").hidden) return;
    if (selected && (id === selected || nodes.get(id)?.parentId === selected)) {
      clearTimeout(detailsTimer);
      detailsTimer = setTimeout(() => {
        if (nodes.has(selected)) showDetails(nodes.get(selected));
      }, 180);
    }
    if (query.value.trim()) {
      if (!filterTimer) filterTimer = setTimeout(() => { filterTimer = null; filter(); }, 150);
    } else {
      dirty.set(id, structural || dirty.get(id));
      if (!frame) frame = requestAnimationFrame(updateBranches);
    }
  }

  async function start() {
    const version = ++documentVersion;
    ++filterVersion;
    root = null;
    nodes.clear();
    expanded.clear();
    tree.replaceChildren();
    deselect();
    try {
      const result = await call("DOM.getDocument", { depth: -1, pierce: true });
      if (version !== documentVersion) return;
      root = result.root;
      index(root);
      expanded.add(root.nodeId);
      for (const child of children(root)) {
        expanded.add(child.nodeId);
        for (const item of children(child)) if (item.localName === "body") expanded.add(item.nodeId);
      }
      filter();
    } catch (error) {
      if (version === documentVersion) report(error);
    }
  }

  function refreshDocument() {
    clearTimeout(refreshTimer);
    refreshTimer = setTimeout(start, 80);
  }

  on("DOM.documentUpdated", refreshDocument);
  on("DOM.shadowRootPushed", ({ hostId, root }) => {
    const host = nodes.get(hostId);
    if (!host || nodes.has(root.nodeId)) return;
    (host.shadowRoots ??= []).push(root);
    index(root, hostId);
    changed(hostId);
  });
  on("DOM.shadowRootPopped", ({ hostId, rootId }) => {
    const host = nodes.get(hostId);
    if (!host || !nodes.has(rootId)) return;
    host.shadowRoots = (host.shadowRoots ?? []).filter(item => item.nodeId !== rootId);
    remove(nodes.get(rootId));
    changed(hostId);
  });
  on("DOM.setChildNodes", ({ parentId, nodes: items }) => {
    const parent = nodes.get(parentId);
    if (!parent) return;
    const open = [...expanded];
    for (const child of parent.children ?? []) remove(child);
    parent.children = items;
    for (const child of items) index(child, parentId);
    for (const id of open) if (nodes.has(id)) expanded.add(id);
    changed(parentId);
  });
  on("DOM.childNodeInserted", ({ parentNodeId, previousNodeId, node }) => {
    const parent = nodes.get(parentNodeId);
    if (!parent || nodes.has(node.nodeId)) return;
    const items = parent.children ??= [];
    const position = items.findIndex(item => item.nodeId === previousNodeId) + 1;
    items.splice(position, 0, node);
    index(node, parentNodeId);
    changed(parentNodeId);
  });
  on("DOM.childNodeRemoved", ({ parentNodeId, nodeId }) => {
    const parent = nodes.get(parentNodeId);
    if (!parent || !nodes.has(nodeId)) return;
    parent.children = (parent.children ?? []).filter(item => item.nodeId !== nodeId);
    remove(nodes.get(nodeId));
    changed(parentNodeId);
  });
  function attribute({ nodeId, name, value }) {
    const node = nodes.get(nodeId);
    if (!node) return;
    const entries = new Map(attributes(node));
    if (value == null) entries.delete(name);
    else entries.set(name, value);
    node.attributes = [...entries].flat();
    changed(nodeId, false);
  }
  on("DOM.attributeModified", attribute);
  on("DOM.attributeRemoved", attribute);
  on("DOM.characterDataModified", ({ nodeId, characterData }) => {
    const node = nodes.get(nodeId);
    if (!node) return;
    node.nodeValue = characterData;
    changed(nodeId, false);
    if (node.parentId) changed(node.parentId, false);
  });
  query.oninput = () => {
    clearTimeout(filterTimer);
    ++filterVersion;
    filterTimer = setTimeout(() => { filterTimer = null; filter(); }, 150);
  };
  byId("sync").onclick = start;
  function refresh() {
    filter();
    if (nodes.has(selected)) select(nodes.get(selected));
  }
  return { start, refresh, hideHighlight };
}
