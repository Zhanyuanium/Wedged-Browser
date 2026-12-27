// Run with bun test crates/wedged-extensions/tests/wv2.test.js
import { expect, test } from "bun:test";
import { runInNewContext } from "node:vm";

const shim = await Bun.file(new URL("../src/wv2.js", import.meta.url)).text();
const probe = await Bun.file(new URL("../src/probe.js", import.meta.url)).text();

function event() {
  const listeners = new Set();
  return {
    addListener: f => listeners.add(f),
    removeListener: f => listeners.delete(f),
    emit: data => listeners.forEach(f => f(data)),
  };
}

function fixture() {
  const messages = [];
  const incoming = event();
  const onConnect = event();
  const tabs = [{id: 31}, {id: 42}, {id: 54}, {id: 65, isPopup: true}];
  const webview = {
    addEventListener: (_, f) => incoming.addListener(f),
    removeEventListener: (_, f) => incoming.removeListener(f),
    postMessage(request) {
      messages.push(request);
      if (request.kind !== "wedged.route") return;
      let result;
      if (request.method === "tabs.query") result = tabs;
      if (request.method === "windows.getAll") result = [{tabs}];
      queueMicrotask(() => incoming.emit({data: {
        kind:"wedged.reply", requestId:request.requestId, result,
        popupTabIds:request.popupTabId ? [54] : [42,54],
      }}));
    },
  };
  const runtime = {
    id:"sample",
    onConnect,
    connect({name}) {
      const onMessage = event();
      const replies = event();
      const onDisconnect = event();
      onConnect.emit({
        name, onMessage, onDisconnect, postMessage:replies.emit,
        sender:{id:"sample", tab:{id:31}},
      });
      return {onMessage:replies, onDisconnect, postMessage:onMessage.emit};
    },
  };
  return {runtime, webview, messages};
}

function native() { throw Error("unexpected native shell call"); }
const sendMessage = id => id;
const connect = id => ({id});
const executeScript = ({target}) => target.tabId;
function api(runtime) {
  return {
    runtime, windows:{getAll:native}, action:{setBadgeText:native},
    tabs:{getCurrent:f=>f({id:42}),query:native,sendMessage,connect},
    scripting:{executeScript},
  };
}

test("popup filters itself and all registry popups and preserves native IPC", async () => {
  const {runtime,webview,messages} = fixture();
  const chrome = {...api(runtime),webview};
  const document = {currentScript:{src:"chrome-extension://sample/_wedged_wv2_shim_ui.js"}};
  runInNewContext(shim,{chrome,window:{chrome},document,crypto,setTimeout,clearTimeout});
  const tabs = await chrome.tabs.query({active:true,currentWindow:true});
  expect(tabs).toEqual([{id:31}]);
  const windows = await new Promise(resolve => chrome.windows.getAll({populate:true},resolve));
  expect(windows[0].tabs).toEqual(tabs);
  await chrome.action.setBadgeText({text:"1"});
  expect(chrome.tabs.sendMessage).toBe(sendMessage);
  expect(chrome.tabs.connect).toBe(connect);
  expect(chrome.scripting.executeScript).toBe(executeScript);
  expect(chrome.tabs.sendMessage(tabs[0].id)).toBe(31);
  expect(chrome.tabs.connect(tabs[0].id)).toEqual({id:31});
  expect(chrome.scripting.executeScript({target:{tabId:tabs[0].id}})).toBe(31);
  expect(messages.map(m=>m.method ?? m.kind)).toEqual([
    "wedged.probe","tabs.query","windows.getAll","action.setBadgeText",
  ]);
  expect(messages[0].tabId).toBe(42);
});

test("worker queues until the top-frame probe reports its real sender ID", async () => {
  const {runtime,webview,messages} = fixture();
  const chrome = api(runtime);
  runInNewContext(shim,{chrome,crypto,setTimeout,clearTimeout});
  const query = chrome.tabs.query({});
  await Promise.resolve();
  const window = {chrome:{runtime,webview}};
  window.top = window;
  runInNewContext(probe,{window,chrome:window.chrome});
  expect(await query).toEqual([{id:31}]);
  expect(messages[0]).toEqual({kind:"wedged.probe", extensionId:"sample",tabId:31,popup:false});
  expect(messages[1].method).toBe("tabs.query");
});
