package app.doubao.wedged.extensions

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private fun quoteJs(value: String): String = JsonPrimitive(value).toString()

private fun quoteJsArray(values: Collection<String>): String =
    JsonArray(values.map(::JsonPrimitive)).toString()

internal fun guardedScript(plan: ScriptPlan, api: String): String = """
(() => {
  if (!['http:', 'https:'].includes(location.protocol) ||
      location.hostname.endsWith('.ext.wedged.local') || location.hostname === 'devtools.wedged.local') return;
  const matches = p => {
    if (p === '<all_urls>') return true;
    const parts = p.match(/^(\*|https?):\/\/([^/]+)(\/.*)$/);
    if (!parts || (parts[1] !== '*' && parts[1]+':' !== location.protocol)) return false;
    const h = parts[2].toLowerCase();
    if (!(h === '*' || h === location.hostname || (h.startsWith('*.') &&
        (location.hostname === h.slice(2) || location.hostname.endsWith(h.slice(1)))))) return false;
    const path = parts[3].split('*').map(RegExp.escape).join('.*');
    return new RegExp('^'+path+'$').test(location.pathname+location.search);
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
): String {
    val pipe = if (plan == null) """
        const send=s=>document.dispatchEvent(new CustomEvent('wedged-out',{detail:s}));
        const listen=f=>document.addEventListener('wedged-in',e=>f(e.detail));
    """ else """
        const send=s=>globalThis.$name.postMessage(s);
        const listen=f=>{globalThis.$name.onmessage=e=>f(e.data)};
    """
    val api = """
      $pipe
      const uuid=()=>Array.from(crypto.getRandomValues(new Uint32Array(4)),x=>x.toString(16).padStart(8,'0')).join('');
      const token=uuid(), pending=new Map(), handlers=new Set(), changes=new Set(), valueChanges=new Map();
      let values={};
      const event=set=>({addListener:f=>set.add(f),removeListener:f=>set.delete(f),hasListener:f=>set.has(f)});
      const call=(op,data={},cb)=> {
        const id=uuid();
        const p=new Promise((resolve,reject)=>{
          pending.set(id,{resolve,reject});
          send(JSON.stringify({token,id,op,data}));
        });
        if(typeof cb==='function'){p.then(cb,()=>cb());return}
        return p;
      };
      const receive=s=>{
        const m=JSON.parse(s);
        if (m.event==='message') {
          if(!handlers.size && document.readyState==='loading'){
            document.addEventListener('DOMContentLoaded',()=>receive(s),{once:true});return;
          }
          let replied=false, waiting=false;
          const reply=v=>{if(!replied){replied=true;call('reply',{id:m.id,value:v})}};
          for(const f of handlers){
            const result=f(m.value,m.sender,reply);
            if(result===true)waiting=true;
            if(result?.then){waiting=true;result.then(reply,()=>reply(null))}
          }
          if(!waiting)reply(null);
        } else if(m.event==='values') {
          const old=values;
          values=m.value;
          for(const {key,listener} of valueChanges.values()) {
            if(JSON.stringify(old[key])!==JSON.stringify(values[key]))listener(key,old[key],values[key],m.remote);
          }
        } else if(m.event==='storage') {
          for(const f of changes)f(m.value,'local');
        } else {
          const p=pending.get(m.id);pending.delete(m.id);
          if(m.error)p?.reject(new Error(m.error));else p?.resolve(m.value);
        }
      };
      listen(receive);
      const area={
        get:(keys,cb)=>typeof keys==='function'?call('get',{},keys):call('get',{keys},cb),
        set:(items,cb)=>call('set',{items},cb),
        clear:cb=>call('clear',{},cb),
        remove:(keys,cb)=>call('remove',{keys},cb),
        onChanged:event(changes)
      };
      const base='${pkg.origin}/';
      const chrome={
        runtime:{id:'${pkg.id}',getURL:p=>new URL(p,base).href,
          getManifest:()=>({manifest_version:${pkg.manifestVersion},name:${quoteJs(pkg.name)},version:${quoteJs(pkg.version)}}),
          onMessage:event(handlers),sendMessage:(v,cb)=>call('send',{value:v},cb),
          onInstalled:event(new Set()),onStartup:event(new Set()),
          getPlatformInfo:cb=>{const info={os:'android'};return cb?cb(info):Promise.resolve(info)}},
        tabs:{query:(q,cb)=>call('query',q,cb),sendMessage:(tabId,value,cb)=>call('send',{tabId,value},cb),
          onActivated:event(new Set()),onUpdated:event(new Set()),onRemoved:event(new Set())},
        storage:{local:area,sync:area,onChanged:event(changes)},
        i18n:{getUILanguage:()=>navigator.language,getMessage:k=>k}
      };
      const browser=chrome;
      const cssFetch=(url)=>call('css',{url:String(url)}).then(r=>new Response(r.responseText,
        {status:r.status,headers:{'Content-Type':'text/css'}}));
      const oldFetch=globalThis.fetch.bind(globalThis);
      const loadResource=(url,init)=>{
        const u=new URL(url.url||url,location.href);
        return u.origin!==location.origin && (!init?.method || init.method==='GET') ?
          oldFetch(url,init).catch(()=>cssFetch(u.href)) : oldFetch(url,init);
      };
      call('ready');
    """
    if (plan == null) return """
        (()=>{$api
          Object.assign(globalThis.chrome ||= {},chrome);
          globalThis.browser=browser;
          globalThis.fetch=loadResource;
        })();
    """
    val grants = plan.grants
    return """
        $api
        const fetch=loadResource;
        Object.assign(globalThis.chrome ||= {},chrome);
        globalThis.browser=browser;
        values=JSON.parse(${quoteJs(storage)});
        const functions={
          GM_getValue:(key,d)=>Object.hasOwn(values,key)?values[key]:d,
          GM_setValue:(key,v)=>{const old=values[key];values[key]=v;
            for(const watch of valueChanges.values())if(watch.key===key)watch.listener(key,old,v,false);
            return call('gmSet',{key,v})},
          GM_deleteValue:key=>{const old=values[key];delete values[key];
            for(const watch of valueChanges.values())if(watch.key===key)watch.listener(key,old,undefined,false);
            return call('gmDelete',{key})},
          GM_listValues:()=>Object.keys(values),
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
        for(const grant of ${quoteJsArray(grants)}) {
          const key=grant.replace('GM.','GM_').replace('xmlHttpRequest','xmlhttpRequest');
          if(!Object.hasOwn(functions,key))continue;
          if(grant.startsWith('GM.'))GM[grant.slice(3)]=typeof functions[key]==='function'
            ?async(...args)=>functions[key](...args):functions[key];
          else globalThis[grant]=functions[key];
        }
    """
}
