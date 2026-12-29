package app.doubao.wedged.extensions

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private fun quoteJs(value: String): String = JsonPrimitive(value).toString()

private fun quoteJsArray(values: Collection<String>): String =
    JsonArray(values.map(::JsonPrimitive)).toString()

internal fun guardedScript(plan: ScriptPlan, api: String): String = """
(() => {
  let page=location;
  if (${plan.matchAboutBlank} && self!==top && /^about:(blank|srcdoc)(#|$)/.test(location.href)){
    if(globalThis.origin==='null')return;
    try{page=new URL(parent.location.href)}
    catch{page=new URL(globalThis.origin)}
    if(page.origin!==globalThis.origin)page=new URL(globalThis.origin);
  }
  if (!['http:', 'https:'].includes(page.protocol) ||
      page.hostname.endsWith('.wedged.local')) return;
  const matches = p => {
    if (p === '<all_urls>') return true;
    const parts = p.match(/^(\*|https?):\/\/([^/]+)(\/.*)$/);
    if (!parts || (parts[1] !== '*' && parts[1]+':' !== page.protocol)) return false;
    const h = parts[2].toLowerCase();
    if (!(h === '*' || h === page.hostname || (h.startsWith('*.') &&
        (page.hostname === h.slice(2) || page.hostname.endsWith(h.slice(1)))))) return false;
    const path = parts[3].split('*').map(RegExp.escape).join('.*');
    return new RegExp('^'+path+'$').test(page.pathname+page.search);
  };
  const user = ${quoteJsArray(plan.userMatches)};
  if (!${quoteJsArray(plan.matches)}.some(matches) || ${quoteJsArray(plan.excludes)}.some(matches) ||
      (user.length && !user.some(matches))) return;
  $api
  const run=()=>{
    ${plan.code}
  };
  switch (${quoteJs(plan.timing)}) {
    case 'document_start': run(); break;
    case 'document_end': document.addEventListener('DOMContentLoaded',run,{once:true}); break;
    default: document.addEventListener('DOMContentLoaded',()=>requestIdleCallback(run,{timeout:500}),{once:true});
  }
})();
"""

/** Only extension-owned popup and background documents have a page-world compatibility facade. */
internal fun auxiliaryRelay(name: String) = """
(() => {
  const port=globalThis.$name;
  port.onmessage=e=>document.dispatchEvent(new CustomEvent('wedged-in',{detail:e.data}));
  document.addEventListener('wedged-out',e=>{if(typeof e.detail==='string')port.postMessage(e.detail)});
})();
"""

internal fun runtimeApi(
    pkg: ExtensionPackage,
    name: String,
    plan: ScriptPlan?,
    storage: String,
    background: Boolean = false,
): String {
    val pipe = if (plan == null) """
        const send=s=>document.dispatchEvent(new CustomEvent('wedged-out',{detail:s}));
        const listen=f=>document.addEventListener('wedged-in',e=>f(e.detail));
    """ else """
        const send=s=>globalThis.$name.postMessage(s);
        const listen=f=>{globalThis.$name.onmessage=e=>f(e.data)};
    """
    // The first matching plan owns the listener in this frame/world. Later plans reuse it.
    val api = """
      const runtimeKey=Symbol.for('wedged.runtime.${pkg.id}');
      const shared=globalThis[runtimeKey]??=(()=>{
        $pipe
        const auxiliary=${plan == null},background=$background;
        const base='${pkg.origin}/',extensionId='${pkg.id}';
        const manifestText=JSON.stringify({...JSON.parse(${quoteJs(pkg.manifest.toString())}),manifest_version:${pkg.manifestVersion}});
        const messages=JSON.parse(${quoteJs(pkg.messages.toString())});
        const granted=${quoteJsArray(pkg.permissions.filterNot(::isHostPattern))},hosts=${quoteJsArray(pkg.hosts)};
        let values=JSON.parse(${quoteJs(storage)});
        $BRIDGE_SCRIPT
        $API_SCRIPT
        return {chrome,call,uuid,valueChanges,get values(){return values}};
      })();
    """
    if (plan == null) return "(()=>{$api})();"
    val aliases = plan.grants.filter { it.matches(Regex("GM_[a-zA-Z0-9_]+")) }.joinToString("\n") {
        "const $it=functions[${quoteJs(it.replace("xmlHttpRequest", "xmlhttpRequest"))}];"
    }
    return """
        $api
        const {chrome,call,uuid,valueChanges}=shared,browser=chrome,fetch=globalThis.fetch;
        const functions={
          GM_getValue:(key,d)=>Object.hasOwn(shared.values,key)?shared.values[key]:d,
          GM_setValue:(key,v)=>{const old=shared.values[key];shared.values[key]=v;
            for(const watch of valueChanges.values())if(watch.key===key)watch.listener(key,old,v,false);
            return call('gmSet',{key,v})},
          GM_deleteValue:key=>{const old=shared.values[key];delete shared.values[key];
            for(const watch of valueChanges.values())if(watch.key===key)watch.listener(key,old,undefined,false);
            return call('gmDelete',{key})},
          GM_listValues:()=>Object.keys(shared.values),
          GM_addValueChangeListener:(key,listener)=>{const id=uuid();valueChanges.set(id,{key,listener});return id},
          GM_removeValueChangeListener:id=>valueChanges.delete(id),
          GM_addStyle:css=>{const s=document.createElement('style');s.textContent=css;
            const add=()=>{(document.head||document.documentElement).append(s)};
            if(document.documentElement)add();else document.addEventListener('DOMContentLoaded',add,{once:true});
            return s},
          GM_addElement:(tag,attrs)=>{const e=document.createElement(tag);Object.assign(e,attrs);
            document.documentElement.append(e);return e},
          GM_openInTab:url=>call('tab',{url:new URL(url,location.href).href}),
          GM_log:console.log.bind(console),
          GM_info:{script:{name:${quoteJs(pkg.name)},version:${quoteJs(pkg.version)}}},
          GM_xmlhttpRequest:d=>call('xhr',{...d,url:new URL(d.url,location.href).href}).then(r=>{
            d.onload?.(r);return r
          },e=>{d.onerror?.(e);throw e})
        };
        const GM={};
        for(const grant of ${quoteJsArray(plan.grants)}){
          const key=grant.replace('GM.','GM_').replace('xmlHttpRequest','xmlhttpRequest');
          if(grant.startsWith('GM.')&&Object.hasOwn(functions,key))
            GM[grant.slice(3)]=typeof functions[key]==='function'?async(...args)=>functions[key](...args):functions[key];
        }
        $aliases
    """
}

private const val BRIDGE_SCRIPT = """
  const uuid=()=>Array.from(crypto.getRandomValues(new Uint32Array(4)),x=>x.toString(16).padStart(8,'0')).join('');
  const token=uuid(), pending=new Map(), channels=new Map(), valueChanges=new Map();
  let lastError;
  function event(change){
    const listeners=new Set();
    return {
      addListener(f){listeners.add(f);change?.()},
      removeListener(f){listeners.delete(f);change?.()},
      hasListener:f=>listeners.has(f), hasListeners:()=>listeners.size>0,
      emit(...args){for(const f of [...listeners]){try{f(...args)}catch(e){console.error(e)}}},
      listeners
    };
  }
  function finish(p,cb,expectResponse=false){
    if(typeof cb!=='function')return p;
    const fail=error=>{
      const previous=lastError;
      lastError={message:error.message||String(error)};
      try{cb(undefined)}finally{lastError=previous}
    };
    p.then(v=>v===undefined&&expectResponse?fail(Error('No response')):cb(v),fail);
  }
  const result=(v,cb)=>finish(Promise.resolve(v),cb);
  const deny=cb=>finish(Promise.reject(Error('Unsupported extension operation')),cb);
  function call(op,data={},cb){
    const id=uuid();
    const promise=new Promise((resolve,reject)=>{
      const payload=JSON.stringify({token,id,op,data,href:location.href});
      if(payload.length>$MAX_MESSAGE_CHARS)throw Error('Extension message too large');
      const timer=setTimeout(()=>{pending.delete(id);reject(Error('Extension request timed out'))},40000);
      pending.set(id,{resolve,reject,timer});
      try{send(payload)}catch(e){clearTimeout(timer);pending.delete(id);reject(e)}
    });
    return finish(promise,cb,op==='send');
  }
  function announce(){
    call('listening',{message:onMessage.hasListeners(),connect:onConnect.hasListeners()}).catch(()=>{});
  }
  const onMessage=event(announce),onConnect=event(announce);
  function dispatchMessage(m){
    let answered=false,waiting=0;
    function answer(handled,value){
      if(answered)return;
      answered=true;
      call('reply',{id:m.id,handled,value}).catch(()=>{});
    }
    for(const fn of [...onMessage.listeners]){
      let open=true;
      const respond=v=>{if(open)answer(true,v)};
      try{
        const returned=fn(m.value,m.sender,respond);
        if(returned===true){waiting++;continue}
        if(typeof returned?.then==='function'){
          waiting++;
          Promise.resolve(returned).then(respond,()=>{if(--waiting===0)answer(false)});
          continue;
        }
      }catch(e){console.error(e)}
      open=false;
    }
    if(!waiting)answer(false);
  }
  function makePort(channel,name,sender,ready=Promise.resolve()){
    const port={name,sender,onMessage:event(),onDisconnect:event(),
      postMessage(value){
        if(!channels.has(channel))throw Error('Port disconnected');
        ready.then(()=>call('portMessage',{channel,value})).catch(()=>closePort(channel));
      },
      disconnect(){
        if(channels.delete(channel))ready.then(()=>call('disconnect',{channel})).catch(()=>{});
      }
    };
    channels.set(channel,port);
    ready.catch(()=>closePort(channel));
    return port;
  }
  function closePort(channel){
    const port=channels.get(channel);
    if(channels.delete(channel))port.onDisconnect.emit(port);
  }
  const styles=new Map();
  function receive(s){
    const m=JSON.parse(s);
    switch(m.event){
      case 'message': dispatchMessage(m);break;
      case 'connect': onConnect.emit(makePort(m.channel,m.name,m.sender));break;
      case 'portMessage': {
        const port=channels.get(m.channel);
        port?.onMessage.emit(m.value,port);break;
      }
      case 'disconnect': closePort(m.channel);break;
      case 'activated': tabs.onActivated.emit({tabId:m.tabId,windowId:1});break;
      case 'removed': tabs.onRemoved.emit(m.tabId,{windowId:1,isWindowClosing:false});break;
      case 'updated': tabs.onUpdated.emit(m.tab.id,m.changes,m.tab);break;
      case 'insertCSS': {
        const style=document.createElement('style');
        style.textContent=m.css;
        styles.get(m.css)?.remove();styles.set(m.css,style);
        (document.head||document.documentElement).append(style);
        break;
      }
      case 'removeCSS': styles.get(m.css)?.remove();styles.delete(m.css);break;
      case 'alarm': alarms.onAlarm.emit(m.value);break;
      case 'values': {
        const old=values;values=m.value;
        for(const {key,listener} of valueChanges.values()){
          if(JSON.stringify(old[key])!==JSON.stringify(values[key]))listener(key,old[key],values[key],m.remote);
        }
        break;
      }
      case 'storage':
        storage[m.area]?.onChanged.emit(m.value);
        storage.onChanged.emit(m.value,m.area);
        break;
      default: {
        const p=pending.get(m.id);
        if(!p)return;
        pending.delete(m.id);clearTimeout(p.timer);
        if(m.error)p.reject(Error(m.error));else p.resolve(m.value);
      }
    }
  }
  const runtime={
    id:extensionId,getURL:p=>new URL(p,base).href,getManifest:()=>JSON.parse(manifestText),
    get lastError(){return lastError},
    onMessage,onConnect,onInstalled:event(),onStartup:event(),
    sendMessage(value,options,cb){
      return call('send',{value},typeof options==='function'?options:cb);
    },
    connect(info={}){
      const name=info.name||'',channel=uuid();
      return makePort(channel,name,undefined,call('connect',{name,channel}));
    },
    getPlatformInfo:cb=>result({os:'android'},cb),
    setUninstallURL:(url,cb)=>result(undefined,cb)
  };
  function area(area){
    return {
      get:(keys,cb)=>typeof keys==='function'?call('get',{area},keys):call('get',{area,keys},cb),
      set:(items,cb)=>call('set',{area,items},cb),
      clear:cb=>call('clear',{area},cb),
      remove:(keys,cb)=>call('remove',{area,keys},cb),
      onChanged:event()
    };
  }
  const storage={
    local:area('local'),sync:Object.assign(area('sync'),{
      QUOTA_BYTES:102400,QUOTA_BYTES_PER_ITEM:8192,MAX_ITEMS:512
    }),onChanged:event()
  };
  if(auxiliary)storage.session=area('session');
  const originalFetch=globalThis.fetch.bind(globalThis);
  function loadResource(input,init){
    const u=new URL(input.url||input,location.href);
    const method=(init?.method||input.method||'GET').toUpperCase();
    const signal=init?.signal||input.signal;
    if(!['http:','https:'].includes(u.protocol)||method!=='GET'||u.origin===location.origin)
      return originalFetch(input,init);
    return originalFetch(input,init).catch(async error=>{
      if(signal?.aborted)throw error;
      const r=await call('extFetch',{url:u.href,redirect:init?.redirect||input.redirect||'follow'});
      if(signal?.aborted)throw error;
      const body=r.base64!=null?Uint8Array.from(atob(r.base64),c=>c.charCodeAt(0)):r.responseText;
      const response=new Response(body,{status:r.status,headers:{'Content-Type':r.contentType}});
      Object.defineProperties(response,{url:{value:r.finalUrl},redirected:{value:r.finalUrl!==u.href}});
      return response;
    });
  }
"""

private const val API_SCRIPT = """
  const i18n={
    getUILanguage:()=>navigator.language,
    getMessage(key,substitutions=[]){
      if(key==='@@extension_id')return extensionId;
      if(key==='@@ui_locale')return navigator.language.replaceAll('-','_');
      const entry=messages[String(key).toLowerCase()];
      if(typeof entry?.message!=='string')return '';
      const args=Array.isArray(substitutions)?substitutions:[substitutions];
      const substitute=(_,index)=>index==='${'$'}'?'${'$'}':String(args[Number(index)-1]??'');
      const placeholders=entry.placeholders||{};
      return entry.message.replace(/\${'$'}(\${'$'}|[1-9]|[a-z0-9_]+\${'$'})/gi,(_,part)=>{
        if(part.length===1)return substitute(_,part);
        const name=part.slice(0,-1).toLowerCase();
        const id=Object.keys(placeholders).find(k=>k.toLowerCase()===name);
        return String(placeholders[id]?.content??'').replace(/\${'$'}(\${'$'}|[1-9])/g,substitute);
      });
    }
  };
  const extension={
    inIncognitoContext:false,isAllowedFileSchemeAccess:cb=>result(false,cb),
    isAllowedIncognitoAccess:cb=>result(false,cb)
  };
  const tabs={
    query:(q,cb)=>call('query',q||{},cb),get:(tabId,cb)=>call('getTab',{tabId},cb),
    sendMessage(tabId,value,options,cb){
      if(typeof options==='function'){cb=options;options=undefined}
      return call('send',{tabId,value,options},cb);
    },
    create:(properties,cb)=>call('createTab',properties,cb),
    update(tabId,properties,cb){
      if(typeof tabId==='object'){cb=properties;properties=tabId;tabId=undefined}
      return call('updateTab',{...properties,tabId},cb);
    },
    onUpdated:event(),onActivated:event(),onRemoved:event()
  };
  // Only packaged, declaratively bound scripts can be awakened. Never evaluate extension-supplied source.
  function execute(details,cb,legacy=false){
    const func=details.func?.toString().replace(/\s/g,'');
    const readUrl=func==='()=>window.location.href'||func==='()=>location.href';
    const target=details.target;
    if(!target||(!readUrl&&!details.files))return deny(cb);
    const promise=call('script',{target,files:details.files,readUrl});
    return finish(legacy?promise.then(list=>list.map(x=>x.result)):promise,cb);
  }
  const scripting={
    executeScript:execute,
    insertCSS:(d,cb)=>call('insertCSS',d,cb),
    removeCSS:(d,cb)=>call('removeCSS',d,cb)
  };
  for(const method of ['executeScript','insertCSS','removeCSS']){
    tabs[method]=(tabId,d,cb)=>{
      if(typeof tabId==='object'){cb=d;d=tabId;tabId=undefined}
      const target={tabId,allFrames:d.allFrames,frameIds:d.frameId==null?undefined:[d.frameId]};
      const files=d.file?[d.file]:undefined;
      return method==='executeScript'?execute({target,files},cb,true):scripting[method]({target,files,css:d.code},cb);
    };
  }
  const windowInfo=(options={})=>options.populate?
    tabs.query({currentWindow:true}).then(tabs=>({id:1,type:'normal',focused:true,incognito:false,tabs})):
    Promise.resolve({id:1,type:'normal',focused:true,incognito:false});
  const current=(options,cb)=>finish(windowInfo(options),typeof options==='function'?options:cb);
  const windows={
    getCurrent:current,getLastFocused:current,
    getAll:(options,cb)=>finish(windowInfo(options).then(w=>
      options?.windowTypes&&!options.windowTypes.includes('normal')?[]:[w]),typeof options==='function'?options:cb),
    create:(data,cb)=>finish(Promise.all([data.url].flat().map(url=>tabs.create({url,active:data.focused!==false})))
      .then(tabs=>({id:1,type:'normal',focused:true,tabs})),cb),
    update:(id,options,cb)=>id===1?current({},cb):deny(cb)
  };
  const alarms={
    onAlarm:event(),
    create(name,info,cb){
      if(typeof name!=='string'){cb=info;info=name;name=''}
      return call('alarm',{method:'create',name,info},cb);
    },
    getAll:cb=>call('alarm',{method:'getAll'},cb),
    clearAll:cb=>call('alarm',{method:'clearAll'},cb)
  };
  for(const method of ['get','clear']){
    alarms[method]=(name,cb)=>call('alarm',{method,name:typeof name==='string'?name:''},typeof name==='function'?name:cb);
  }
  const permissions={
    getAll:cb=>result({permissions:[...granted],origins:[...hosts]},cb),
    contains:(p,cb)=>result((p.permissions||[]).every(x=>granted.includes(x))&&
      (p.origins||[]).every(origin=>hosts.some(pattern=>covers(pattern,origin))),cb),
    request:(p,cb)=>result(false,cb),remove:(p,cb)=>result(false,cb),
    onAdded:event(),onRemoved:event()
  };
  function covers(pattern,origin){
    if(pattern===origin)return true;
    const match=s=>s.match(/^(\*|https?):\/\/([^/]+)\//i);
    const req=match(origin);
    if(!req)return false;
    if(pattern==='<all_urls>')return true;
    const grant=match(pattern);
    if(!grant||(grant[1]!=='*'&&grant[1]!==req[1]))return false;
    const h=grant[2].toLowerCase(),requested=req[2].toLowerCase();
    return h==='*'||h===requested||(h.startsWith('*.')&&(requested===h.slice(2)||requested.endsWith(h.slice(1))));
  }
  const action={onClicked:event()};
  for(const method of ['setIcon','setBadgeText','setBadgeBackgroundColor','setTitle','enable','disable']){
    action[method]=(details,cb)=>result(undefined,typeof details==='function'?details:cb);
  }
  const commands={onCommand:event(),getAll:cb=>result(
    Object.entries(runtime.getManifest().commands||{}).map(([name,cmd])=>({
      name,description:cmd.description||'',shortcut:cmd.suggested_key?.default||''
    })),cb)};
  const menuItems=new Map();
  const contextMenus={
    onClicked:event(),
    create(item,cb){
      const id=item.id??uuid();
      if(!granted.includes('contextMenus')){if(cb)deny(cb);return}
      menuItems.set(id,item);result(undefined,cb);return id;
    },
    update(id,item,cb){
      if(!menuItems.has(id))return deny(cb);
      menuItems.set(id,{...menuItems.get(id),...item});return result(undefined,cb);
    },
    remove(id,cb){menuItems.delete(id);return result(undefined,cb)},
    removeAll(cb){menuItems.clear();return result(undefined,cb)}
  };
  const fontSettings={getFontList:cb=>result(
    ['serif','sans-serif','monospace','cursive','fantasy','system-ui','Roboto']
      .map(fontId=>({fontId,displayName:fontId})),cb)};
  const chrome=Object.assign(globalThis.chrome ||= {},{runtime,storage,i18n,extension});
  if(auxiliary)Object.assign(chrome,{alarms,permissions,tabs,windows,action,browserAction:action,
    scripting,commands,contextMenus,fontSettings});
  globalThis.browser=chrome;
  globalThis.fetch=loadResource;
  listen(receive);
  call('ready').catch(()=>{});
  if(background){
    let fired=false;
    const start=()=>{
      if(fired||!runtime.onInstalled.hasListeners()&&!runtime.onStartup.hasListeners())return;
      fired=true;
      call('lifecycle').then(state=>{
        if(state.startup)runtime.onStartup.emit();
        if(state.installation)runtime.onInstalled.emit(state.installation);
      });
    };
    for(const e of [runtime.onInstalled,runtime.onStartup]){
      const add=e.addListener;
      e.addListener=f=>{add(f);queueMicrotask(start)};
    }
  }
  // Register after document-start scripts so their final pagehide messages can be sent.
  addEventListener('load',()=>addEventListener('pagehide',e=>{
    if(!e.persisted)send(JSON.stringify({token,id:uuid(),op:'gone',data:{},href:location.href}));
  }),{once:true});
  addEventListener('pageshow',e=>{
    if(e.persisted){call('ready').catch(()=>{});announce()}
  });
"""
