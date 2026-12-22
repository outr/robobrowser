(() => {
  'use strict';
  const config=JSON.parse(document.currentScript.dataset.config);
  const originalFetch=window.fetch.bind(window),originalOpen=XMLHttpRequest.prototype.open;
  const ownOrigin=location.origin, upstream=new URL(config.upstream), mappings=new Map([[upstream.origin,ownOrigin]]);
  const reverseOrigins=new Map(Object.entries(config.origins||{})),aliases=new Map();
  for(const [proxy,real] of reverseOrigins)mappings.set(real,proxy);
  function realURL(value){try{if(aliases.has(value))return aliases.get(value);const u=new URL(value);if(u.pathname.startsWith('/__rb_execution/fetch/')){const target=u.searchParams.get('target');if(target?.startsWith('/'))return realURL(u.origin+target);}const origin=reverseOrigins.get(u.origin);return origin?origin+u.pathname+u.search+u.hash:value;}catch{return value;}}
  let port=null,replaying=false,allowPageFocus=true;
  const capturedShadowRoots=new WeakMap(),nativeAttachShadow=Element.prototype.attachShadow;
  Element.prototype.attachShadow=function(options){const root=nativeAttachShadow.call(this,options);capturedShadowRoots.set(this,root);return root;};
  const nativeFocus=HTMLElement.prototype.focus;
  HTMLElement.prototype.focus=function(options){if(allowPageFocus)return nativeFocus.call(this,options);};
  for(const event of ['pointerdown','keydown'])document.addEventListener(event,e=>{if(e.isTrusted)allowPageFocus=true;},true);
  const metrics={moves:0,maxInputDelayMs:0,errors:[],media:[]};
  const effectiveBase=()=>config.hasBase?config.base:realURL(location.href);
  installExecutionSockets({origin:ownOrigin,base:effectiveBase,fetch:originalFetch,heard:value=>jar.heard(value)});
  // A new origin's key is SHA-256(session + "\n" + origin), its first 12 hex digits, as ExecutionGateway.originKey computes it:
  // the page names the mapped site at once and registers the origin asynchronously (the gateway holds the site's first request
  // until then). Only where the gateway says how its sites are spelled (config.site) and within its origin budget; else, and on a
  // key collision, it asks.
  const sha256=(()=>{
    const K=new Uint32Array(64),H=new Uint32Array(8);let n=0;
    for(let c=2;n<64;c++){let prime=true;for(let d=2;d*d<=c;d++)if(c%d===0){prime=false;break;}if(!prime)continue;if(n<8)H[n]=((Math.sqrt(c)%1)*4294967296)>>>0;K[n++]=((Math.cbrt(c)%1)*4294967296)>>>0;}
    const r=(x,k)=>(x>>>k)|(x<<(32-k));
    return text=>{
      const bytes=new TextEncoder().encode(text),length=bytes.length,words=new Uint32Array(((length+72)>>6)<<4),W=new Uint32Array(64),h=H.slice();
      for(let i=0;i<length;i++)words[i>>2]|=bytes[i]<<(24-(i&3)*8);
      words[length>>2]|=0x80<<(24-(length&3)*8);words[words.length-1]=length*8;
      for(let j=0;j<words.length;j+=16){
        for(let t=0;t<64;t++)W[t]=t<16?words[j+t]:(W[t-16]+(r(W[t-15],7)^r(W[t-15],18)^(W[t-15]>>>3))+W[t-7]+(r(W[t-2],17)^r(W[t-2],19)^(W[t-2]>>>10)))|0;
        let [a,b,c,d,e,f,g,k]=h;
        for(let t=0;t<64;t++){
          const t1=(k+(r(e,6)^r(e,11)^r(e,25))+((e&f)^(~e&g))+K[t]+W[t])|0,t2=((r(a,2)^r(a,13)^r(a,22))+((a&b)^(a&c)^(b&c)))|0;
          k=g;g=f;f=e;e=(d+t1)|0;d=c;c=b;b=a;a=(t1+t2)|0;
        }
        [a,b,c,d,e,f,g,k].forEach((v,i)=>h[i]=(h[i]+v)|0);
      }
      return [...h].map(v=>v.toString(16).padStart(8,'0')).join('');
    };
  })();
  const registering=new Set();let registration=null;
  function register(real){
    registering.add(real);
    registration??=Promise.resolve().then(()=>{
      const list=[...registering].slice(0,64);list.forEach(o=>registering.delete(o));registration=null;if(registering.size)register([...registering][0]);
      return originalFetch(ownOrigin+'/__rb_execution/maps',{method:'POST',body:JSON.stringify(list),credentials:'same-origin'}).then(r=>r.ok?r.json():[]).then(result=>{
        for(const m of result)if(mappings.get(m.upstream)!==m.origin){reverseOrigins.delete(mappings.get(m.upstream));mappings.set(m.upstream,m.origin);reverseOrigins.set(m.origin,m.upstream);}
      }).catch(()=>{});
    });
  }
  // The session's origin budget as this document was served: past it, the gateway is asked, and refuses at once.
  let budget=Number(config.budget)||0;
  function derived(real){
    if(!config.site||budget<=0)return null;budget--;
    const site=config.site.prefix+sha256(config.session+'\n'+real).slice(0,12)+config.site.suffix;
    if(reverseOrigins.has(site))return null;
    mappings.set(real,site);reverseOrigins.set(site,real);register(real);return site;
  }
  function map(value){
    let u;try{u=new URL(String(value),effectiveBase());}catch{return String(value);}
    if(!['http:','https:'].includes(u.protocol)||reverseOrigins.has(u.origin))return String(value);
    let origin=mappings.get(u.origin)||derived(u.origin);
    if(!origin){
      // Registration failures must not silently fall back to a direct frontend request.
      const r=new XMLHttpRequest();originalOpen.call(r,'POST',ownOrigin+'/__rb_execution/map',false);r.send(u.origin+'/');
      if(r.status!==200)throw Error('Unable to map upstream origin');const result=JSON.parse(r.responseText);origin=new URL(result.url).origin;mappings.set(result.upstream,origin);reverseOrigins.set(origin,result.upstream);
    }
    return origin+u.pathname+u.search+u.hash;
  }
  // The gateway validates unknown origins against this session's live registry, including
  // origins discovered by redirects after this document's initial configuration was emitted.
  function isMappedOrigin(origin){
    if(reverseOrigins.has(origin))return true;
    try{
      const r=new XMLHttpRequest();originalOpen.call(r,'POST',ownOrigin+'/__rb_execution/origin',false);r.send(origin);
      if(r.status!==200)return false;const real=JSON.parse(r.responseText).upstream;
      if(!real)return false;reverseOrigins.set(origin,real);mappings.set(real,origin);return true;
    }catch{return false;}
  }
  // Keep auxiliary windows inside this session's mapped origins. They inherit the iframe sandbox.
  const nativeWindowOpen=window.open.bind(window),nativePostMessage=window.postMessage,nativeOpener=window.opener;
  const childWindows=new Map(),windowFacades=new WeakMap();let childRequestId=0;
  function releaseChild(child){
    child.port?.close();child.port=null;child.epoch=null;
    for(const request of child.pending.values()){clearTimeout(request.timer);request.reject(Object.assign(Error('Popup document changed; outcome unknown'),{unknown:true}));}
    child.pending.clear();
  }
  function liveChildren(){for(const [id,child] of childWindows)if(child.window.closed||(child.element&&!child.element.isConnected)){releaseChild(child);childWindows.delete(id);}return [...childWindows.values()];}
  // New browsing contexts handed to the embedding shell (2.5.6, mirror/README.md "New windows and downloads handed to the shell"): once the controller
  // asks for it (`openPolicy`), a window the page opens (window.open, a link or form with a target naming a new context, a modified or middle click)
  // and a download link of this origin are not opened by the browser but sent to the controller as `{event:'open', kind:'window'|'download', url,
  // local, from}`: the page's original address, its mapped one and the page asking. A context the browser opened itself would hold none of the
  // application's admission (a partitioned cookie is the frame's) and be served anonymously. No opener reference is kept (a delegated window is a
  // context of the application's, as `noopener` makes it); `window.open` answers a stand-in whose location may still be set (opened blank, then
  // navigated), or null under `noopener`. What a page makes itself (a Blob, a `data:` address) and `_self`/`_parent`/`_top` are left to the browser.
  let delegateOpens=false;
  function newContext(name){
    const n=String(name??'').trim(),l=n.toLowerCase();
    if(!n||l==='_self'||l==='_parent'||l==='_top')return false;
    if(l==='_blank')return true;
    if(n===window.name)return false;
    return ![...document.querySelectorAll('iframe,frame')].some(f=>f.name===n);
  }
  function openTarget(value,base){
    let u;try{u=new URL(String(value),base);}catch{return null;}
    if(reverseOrigins.has(u.origin)&&u.pathname==='/__rb_execution/navigate'){try{u=new URL(u.searchParams.get('target'));}catch{return null;}}
    if(!['http:','https:'].includes(u.protocol))return null;
    const url=realURL(u.href);let local;
    try{local=map(url);if(!reverseOrigins.has(new URL(local).origin))return null;}catch{return null;}
    return {url,local};
  }
  function delegate(kind,value,base){
    if(!delegateOpens||!port)return false;
    const t=openTarget(value,base);if(!t)return false;
    port.postMessage({event:'open',kind,url:t.url,local:t.local,from:location.href});return true;
  }
  // whether an address is this document's own origin, read through the gateway's navigation route (an origin the document did not know yet is
  // linked through it, on this origin)
  function isOwnOrigin(value){const t=openTarget(value,location.href);try{return !!t&&new URL(t.local).origin===location.origin;}catch{return false;}}
  function delegatedWindow(first){
    let href=String(first||''),closed=false;
    const go=v=>{if(!closed){href=String(v);delegate('window',v,effectiveBase());}};
    const loc={get href(){return href||'about:blank';},set href(v){go(v);},assign:go,replace:go,reload(){},toString(){return loc.href;}};
    return {get closed(){return closed;},close(){closed=true;},focus(){},blur(){},postMessage(){},get location(){return loc;},set location(v){go(v);},opener:null,name:''};
  }
  function anchorOf(e){for(const n of e.composedPath())if(n instanceof Element&&n.matches('a[href],area[href]'))return n;return null;}
  function clicked(e,middle){
    if(!delegateOpens||e.defaultPrevented)return;
    const a=anchorOf(e);if(!a)return;const href=a.href;
    if(!href||/^(blob|data|javascript|about):/i.test(href))return;
    // a browser ignores `download` across origins (it navigates instead), so only this origin's is a download
    const download=a.hasAttribute('download')&&isOwnOrigin(href);
    if(!download&&!(middle||e.ctrlKey||e.metaKey||e.shiftKey||newContext(a.target)))return;
    if(delegate(download?'download':'window',href,location.href))e.preventDefault();
  }
  addEventListener('click',e=>{if(e.button===0)clicked(e,false);});
  addEventListener('auxclick',e=>{if(e.button===1)clicked(e,true);});
  addEventListener('submit',e=>{
    if(!delegateOpens||e.defaultPrevented||!(e.target instanceof HTMLFormElement))return;
    const f=e.target,s=e.submitter;
    if(!newContext(s?.hasAttribute('formtarget')?s.formTarget:f.target))return;
    // a GET form's answer is an address; a POST's body cannot be handed over, so it is left to the browser
    if(String((s?.hasAttribute('formmethod')?s.formMethod:f.method)||'get').toLowerCase()!=='get')return;
    let u;try{u=new URL((s?.hasAttribute('formaction')?s.formAction:f.action)||location.href,location.href);}catch{return;}
    let data;try{data=new FormData(f,s||undefined);}catch{data=new FormData(f);}
    const q=new URLSearchParams();for(const [k,v] of data)if(typeof v==='string')q.append(k,v);
    u.search=q.toString();
    if(delegate('window',u.href,location.href))e.preventDefault();
  });
  window.open=function(url,target,features){
    const name=target===undefined?'_blank':String(target);
    if(delegateOpens&&port&&(name===''||newContext(name))){
      const noopener=/(^|[\s,])(noopener|noreferrer)(?=$|[\s,=])/i.test(String(features??''));
      const first=url==null?'':String(url);
      if(first===''||first==='about:blank')return noopener?null:delegatedWindow('');
      if(delegate('window',first,effectiveBase()))return noopener?null:delegatedWindow(first);
    }
    if(liveChildren().filter(c=>c.kind==='window').length>=16)return null;
    const opened=nativeWindowOpen(url?map(url):url,target,features);
    if(!opened||opened===window||opened===parent||opened===top)return opened;
    if(opened&&opened!==window&&!liveChildren().some(child=>child.window===opened)){
      const id=crypto.randomUUID();childWindows.set(id,{id,kind:'window',window:opened,epoch:null,url:url?String(url):'about:blank',pending:new Map(),port:null});
    }
    return opened?windowFacade(opened):opened;
  };
  function childCommand(data){
    const child=liveChildren().find(c=>c.id===(data.op==='frameCommand'?data.frameId:data.windowId)&&c.kind===(data.op==='frameCommand'?'frame':'window'));
    if(!child?.port||!child.epoch||child.epoch!==(data.op==='frameCommand'?data.frameEpoch:data.windowEpoch))throw Error('Popup document unavailable or stale');
    if(!data.command||!['state','read','click','type','scroll','eval','files','frames','frameCommand','windows','windowCommand','storageFlush','storageStatus'].includes(data.command.op))throw Error('Unsupported popup operation');
    return new Promise((resolve,reject)=>{
      const id=++childRequestId,timer=setTimeout(()=>{child.pending.delete(id);reject(Object.assign(Error('Popup command timed out; outcome unknown'),{unknown:true}));},4000);
      child.pending.set(id,{resolve,reject,timer});child.port.postMessage({...data.command,id});
    });
  }
  function messageTarget(value){return typeof value==='string'&&value!=='*'&&value!=='/'?new URL(map(value)).origin:value;}
  function postTo(target,data,options,transfer){
    if(options&&typeof options==='object')return nativePostMessage.call(target,data,{...options,targetOrigin:messageTarget(options.targetOrigin)});
    return nativePostMessage.call(target,data,messageTarget(options),transfer);
  }
  const nativeMessageOrigin=Object.getOwnPropertyDescriptor(MessageEvent.prototype,'origin');
  Object.defineProperty(MessageEvent.prototype,'origin',{...nativeMessageOrigin,get(){const value=nativeMessageOrigin.get.call(this);try{return value&&value!=='null'?new URL(realURL(value)).origin:value;}catch{return value;}}});
  function windowFacade(target){
    if(windowFacades.has(target))return windowFacades.get(target);
    const facade=new Proxy(target,{
      get(actual,key){
        if(key==='postMessage')return (data,options,transfer)=>postTo(actual,data,options,transfer);
        if(key==='location'){
          const location=actual.location;
          return new Proxy(location,{
            get(loc,name){const value=Reflect.get(loc,name,loc);if(name==='href')return realURL(value);if(typeof value==='function'&&['assign','replace'].includes(name))return url=>value.call(loc,map(url));return typeof value==='function'?value.bind(loc):value;},
            set(loc,name,value){return Reflect.set(loc,name,name==='href'?map(value):value,loc);}
          });
        }
        const value=Reflect.get(actual,key,actual);
        if(value===actual)return facade;
        return typeof value==='function'&&['close','focus','blur'].includes(key)?value.bind(actual):value;
      },
      set(actual,key,value){return Reflect.set(actual,key,key==='location'?map(value):value,actual);}
    });
    windowFacades.set(target,facade);return facade;
  }
  const nativeMessageSource=Object.getOwnPropertyDescriptor(MessageEvent.prototype,'source');
  Object.defineProperty(MessageEvent.prototype,'source',{...nativeMessageSource,get(){const source=nativeMessageSource.get.call(this);return windowFacades.get(source)||source;}});
  if(nativeOpener){
    let opener=nativeOpener;const facade=windowFacade(opener);
    Object.defineProperty(window,'opener',{configurable:true,get(){return opener?facade:null;},set(value){if(value===null)opener=null;}});
  }
  // Location is unforgeable; intercept cancelable document navigation at the browser boundary.
  window.navigation?.addEventListener('navigate',event=>{
    // a download this page starts that no click above saw (an anchor never in the document, clicked by script): handed to the controller too
    const downloading=event.downloadRequest!==null&&event.downloadRequest!==undefined;
    if(downloading&&delegateOpens&&event.cancelable&&!/^(blob|data):/i.test(event.destination.url)&&
       isOwnOrigin(event.destination.url)&&
       delegate('download',event.destination.url,location.href)){event.preventDefault();return;}
    if(!event.cancelable||event.formData||downloading||event.navigationType==='traverse')return;
    const target=map(event.destination.url);
    // A document navigation started after a cookie write waits for it, so the site sees the cookie.
    const waits=!event.destination.sameDocument&&jar.pending();
    if(target===event.destination.url&&!waits)return;
    event.preventDefault();
    const go=()=>event.navigationType==='replace'?location.replace(target):location.assign(target);
    if(waits)jar.settled().then(go);else queueMicrotask(go);
  });
  for(const name of ['pushState','replaceState']){
    const original=history[name];history[name]=function(state,title,url){return arguments.length<3?original.call(this,state,title):original.call(this,state,title,url==null?url:map(url));};
  }
  // document.cookie is served from a copy kept here, never a synchronous request. The gateway seeds it with the document
  // (config.cookies: this origin's script-visible cookies at every path, never HttpOnly) and answers every exchange with its
  // own copy, which replaces ours with the writes it has not yet applied laid over it. A write applies here at once (the
  // gateway's rules, as far as a page can know them; what only the jar knows, an HttpOnly cookie of that name or a public
  // suffix, is corrected by its answer) and goes to the gateway in order, one exchange at a time; a bridged fetch, an
  // asynchronous XHR or a navigation started after it waits for it. A bridged response that set cookies carries this origin's
  // new copy (X-RB-Cookies), taken before the page sees the response; an opaque or redirected one, focus, a page shown again
  // and every 10 s while read and visible ask the gateway, asynchronously.
  const jar=(()=>{
    const https=upstream.protocol==='https:',host=upstream.hostname,MaxDate=253402300799999;
    let base=config.cookies?.list||[],version=config.cookies?.version||null,copy=base,read=false;
    const unsent=[],sent=[];let busy=null,wanted=false,waiters=[];
    const docPath=()=>location.pathname||'/';
    const pathMatch=(cookie,path)=>path===cookie||(path.startsWith(cookie)&&(cookie.endsWith('/')||path[cookie.length]==='/'));
    const domainMatch=(domain,hostOnly)=>hostOnly?host===domain:host===domain||(host.endsWith('.'+domain)&&!/^[0-9.]+$/.test(host)&&!host.includes(':'));
    function apply(list,write){
      const line=write.value;if(line.length>4096)return list;
      const parts=line.split(';'),first=parts[0],eq=first.indexOf('=');if(eq<0)return list;
      const name=first.slice(0,eq).trim(),value=first.slice(eq+1).trim();if(!name)return list;
      let domain=null,path=null,maxAge=null,expires=null,secure=false,httpOnly=false,sameSite=null;
      for(const part of parts.slice(1)){
        const i=part.indexOf('='),key=(i<0?part:part.slice(0,i)).trim().toLowerCase(),v=i<0?'':part.slice(i+1).trim();
        if(key==='domain'&&v)domain=v.replace(/^\./,'').toLowerCase();
        else if(key==='path')path=v.startsWith('/')?v:null;
        else if(key==='max-age'&&/^-?[0-9]+$/.test(v))maxAge=Number(v);
        else if(key==='expires'){const t=Date.parse(v);if(!Number.isNaN(t))expires=t;}
        else if(key==='secure')secure=true;
        else if(key==='httponly')httpOnly=true;
        else if(key==='samesite')sameSite=v.toLowerCase();
        else if(key==='partitioned')return list;
      }
      const hostOnly=domain===null;if(!hostOnly&&!domainMatch(domain,false))return list;
      if(path===null){const p=write.path.split('?')[0],slash=p.lastIndexOf('/');path=slash>0?p.slice(0,slash):'/';}
      if(httpOnly||(secure&&!https)||(sameSite==='none'&&!secure)||(name.startsWith('__Secure-')&&!secure)||
        (name.startsWith('__Host-')&&!(secure&&hostOnly&&path==='/'))||name.startsWith('__Http-')||name.startsWith('__Host-Http-'))return list;
      const e=maxAge!==null?(maxAge<=0?0:Date.now()+maxAge*1000):expires!==null?expires:MaxDate;
      const d=hostOnly?host:domain,same=c=>c.d===d&&c.p===path&&c.n===name,at=list.findIndex(same);
      if(e<=Date.now())return at<0?list:list.filter((_,i)=>i!==at);
      const cookie={n:name,v:value,d,h:hostOnly,p:path,s:secure,e};
      return at<0?[...list,cookie]:list.map((c,i)=>i===at?cookie:c);
    }
    const derive=()=>{copy=[...sent,...unsent].reduce(apply,base);};
    function settle(){if(!unsent.length&&!sent.length){const w=waiters;waiters=[];w.forEach(f=>f());}}
    function pump(){
      if(busy||(!unsent.length&&!wanted))return;
      const batch=unsent.splice(0,64);wanted=false;sent.push(...batch);
      busy=originalFetch(ownOrigin+'/__rb_execution/cookies',{method:'POST',credentials:'same-origin',body:JSON.stringify({path:location.pathname+location.search,writes:batch.map(w=>({path:w.path,value:w.value})),known:version})})
        .then(r=>{if(!r.ok)throw Error('Cookie synchronization failed');return r.json();})
        .then(answer=>{if(answer.cookies){base=answer.cookies.list;version=answer.cookies.version;}})
        .catch(()=>{})
        .finally(()=>{sent.splice(0,batch.length);derive();busy=null;settle();pump();});
    }
    let soon=null;
    // Gathered: one exchange (a digest when nothing changed) for a burst of causes.
    const refresh=()=>{wanted=true;soon??=setTimeout(()=>{soon=null;pump();},30);};
    addEventListener('focus',refresh);addEventListener('pageshow',e=>{if(e.persisted)refresh();});
    document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible')refresh();});
    setInterval(()=>{if(read&&document.visibilityState==='visible')refresh();},10000);
    // Writes still waiting when the document goes are sent with keepalive.
    addEventListener('pagehide',()=>{if(!unsent.length)return;const batch=unsent.splice(0);try{originalFetch(ownOrigin+'/__rb_execution/cookies',{method:'POST',credentials:'same-origin',keepalive:true,body:JSON.stringify({path:location.pathname+location.search,writes:batch})});}catch{}});
    return {
      get(){
        read=true;const now=Date.now(),path=docPath();
        return copy.map((c,i)=>[c,i]).filter(([c])=>c.e>now&&pathMatch(c.p,path)).sort((a,b)=>b[0].p.length-a[0].p.length||a[1]-b[1]).map(([c])=>c.n+'='+c.v).join('; ');
      },
      set(value){const write={path:location.pathname+location.search,value:String(value)};copy=apply(copy,write);unsent.push(write);queueMicrotask(pump);},
      pending:()=>unsent.length>0||sent.length>0,
      heard(value){
        if(!value)return;if(value==='stale'){refresh();return;}
        try{const c=JSON.parse(new TextDecoder().decode(Uint8Array.from(atob(value.replace(/-/g,'+').replace(/_/g,'/')),ch=>ch.charCodeAt(0))));if(c.version!==version){base=c.list;version=c.version;derive();}}catch{refresh();}
      },
      settled:()=>new Promise(resolve=>{waiters.push(resolve);settle();}),
      refresh
    };
  })();
  Object.defineProperty(Document.prototype,'cookie',{configurable:true,get(){return this===document?jar.get():'';},set(value){if(this===document)jar.set(value);}});
  function requestURL(value,credentials){
    const mapped=map(value);const u=new URL(mapped,effectiveBase());
    if(!reverseOrigins.has(u.origin))return mapped;
    return u.origin+'/__rb_execution/fetch/'+credentials+'?target='+encodeURIComponent(u.pathname+u.search);
  }
  const responseURL=Object.getOwnPropertyDescriptor(Response.prototype,'url');
  Object.defineProperty(Response.prototype,'url',{...responseURL,get(){return realURL(responseURL.get.call(this));}});
  window.fetch=(input,init)=>{
    const credentials=init?.credentials??(input instanceof Request?input.credentials:'same-origin');
    if(!['omit','same-origin','include'].includes(credentials))return originalFetch(input,init);
    if(input instanceof Request)input=new Request(requestURL(input.url,credentials),input);
    else input=requestURL(input,credentials);
    const go=()=>originalFetch(input,init).then(response=>{
      if(credentials!=='omit'){if(response.type==='opaque'||response.redirected)jar.refresh();else jar.heard(response.headers.get('x-rb-cookies'));}
      return response;
    });
    return jar.pending()?jar.settled().then(go):go();
  };
  const xhrRequests=new WeakMap(),nativeSend=XMLHttpRequest.prototype.send,nativeHeader=XMLHttpRequest.prototype.setRequestHeader,nativeMime=XMLHttpRequest.prototype.overrideMimeType;
  const nativeAbort=XMLHttpRequest.prototype.abort,nativeAddListener=EventTarget.prototype.addEventListener,xhrOpens=new WeakMap();let xhrAborted=new WeakSet(),xhrOpenCount=0;
  XMLHttpRequest.prototype.open=function(method,url,...rest){
    xhrOpens.set(this,++xhrOpenCount);xhrAborted.delete(this);
    xhrRequests.set(this,{method,url,rest,headers:[]});return originalOpen.call(this,method,map(url),...rest);
  };
  XMLHttpRequest.prototype.setRequestHeader=function(name,value){const result=nativeHeader.call(this,name,value);xhrRequests.get(this)?.headers.push([name,value]);return result;};
  XMLHttpRequest.prototype.overrideMimeType=function(mime){const result=nativeMime.call(this,mime);const info=xhrRequests.get(this);if(info)info.mime=mime;return result;};
  XMLHttpRequest.prototype.send=function(body){
    const info=xhrRequests.get(this);
    if(info){
      const withCredentials=this.withCredentials,timeout=this.timeout,responseType=this.responseType;
      originalOpen.call(this,info.method,requestURL(info.url,withCredentials?'include':'same-origin'),...info.rest);
      this.withCredentials=withCredentials;this.timeout=timeout;this.responseType=responseType;
      for(const [name,value] of info.headers)nativeHeader.call(this,name,value);
      if(info.mime)nativeMime.call(this,info.mime);xhrRequests.delete(this);
      // getAllResponseHeaders lists only what the page may read, without the console's "unsafe header" noise.
      nativeAddListener.call(this,'readystatechange',function(){if(this.readyState===2)jar.heard(/^x-rb-cookies:\s*(.*)$/im.exec(this.getAllResponseHeaders())?.[1]?.trim());});
      if(info.rest[0]!==false&&jar.pending()){
        const x=this,opened=xhrOpens.get(this);
        jar.settled().then(()=>{if(x.readyState===XMLHttpRequest.OPENED&&xhrOpens.get(x)===opened&&!xhrAborted.has(x))nativeSend.call(x,body);});
        return;
      }
    }
    return nativeSend.call(this,body);
  };
  XMLHttpRequest.prototype.abort=function(){xhrAborted.add(this);return nativeAbort.call(this);};
  const xhrURL=Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype,'responseURL');
  Object.defineProperty(XMLHttpRequest.prototype,'responseURL',{...xhrURL,get(){return realURL(xhrURL.get.call(this));}});
  const originalAttribute=Element.prototype.setAttribute,originalGet=Element.prototype.getAttribute;
  const urlAttributes=new Set(['src','href','action','poster','formaction','data-src','srcset','imagesrcset']);
  const attributes=new WeakMap();
  function records(n){
    let values=attributes.get(n);if(values)return values;values=new Map();attributes.set(n,values);
    try{for(const [name,value] of Object.entries(JSON.parse(originalGet.call(n,'data-rb-original-urls')||'{}')))values.set(name,{value,mapped:originalGet.call(n,name)});}catch{}
    return values;
  }
  function setURL(n,name,value,mapped){records(n).set(name,{value:String(value),mapped});originalAttribute.call(n,name,mapped);}
  Element.prototype.getAttribute=function(name){const key=String(name).toLowerCase(),physical=originalGet.call(this,name);if(!urlAttributes.has(key))return physical;const saved=records(this).get(key);return saved&&saved.mapped===physical?saved.value:physical;};
  Element.prototype.setAttribute=function(name,value){const key=String(name).toLowerCase();if(urlAttributes.has(key)&&!key.endsWith('srcset'))setURL(this,key,value,map(value));else originalAttribute.call(this,name,value);};
  for(const [type,property] of [[HTMLImageElement,'src'],[HTMLScriptElement,'src'],[HTMLLinkElement,'href'],[HTMLAnchorElement,'href'],[HTMLIFrameElement,'src'],[HTMLMediaElement,'src'],[HTMLVideoElement,'poster'],[HTMLSourceElement,'src'],[HTMLFormElement,'action'],[HTMLButtonElement,'formAction'],[HTMLInputElement,'formAction'],[HTMLAreaElement,'href']]){
    const d=Object.getOwnPropertyDescriptor(type.prototype,property);if(d?.set)Object.defineProperty(type.prototype,property,{...d,get(){const raw=this.getAttribute(property);if(raw===null)return realURL(d.get.call(this));try{return new URL(raw,effectiveBase()).href;}catch{return raw;}},set(value){setURL(this,property.toLowerCase(),value,map(value));}});
  }
  const nativeCurrentSrc=Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype,'currentSrc');
  Object.defineProperty(HTMLMediaElement.prototype,'currentSrc',{...nativeCurrentSrc,get(){return realURL(nativeCurrentSrc.get.call(this));}});
  // URL rewriting is intentionally bounded. Origin-sensitive APIs, workers and service workers
  // require additional design; this experiment does not claim a transparent browser environment.
  const selector=n=>{
    if(!(n instanceof Element))return null;
    if(n.id)return '#'+CSS.escape(n.id);
    const parts=[];while(n&&n!==document.documentElement){const p=n.parentElement;if(!p)return null;parts.unshift(n.localName+':nth-child('+([...p.children].indexOf(n)+1)+')');n=p;}
    return 'html>'+parts.join('>');
  };
  function selectorPath(n){
    const root=n.getRootNode();if(!(root instanceof ShadowRoot))return [selector(n)];
    const indices=[];let current=n;
    while(current!==root){const parent=current.parentNode;if(!parent?.children)return null;indices.unshift([...parent.children].indexOf(current));current=parent;}
    const outer=selectorPath(root.host);return outer?[...outer,indices]:null;
  }
  function target(data){
    if(data.selectorPath===undefined)return document.querySelector(data.selector);
    const path=data.selectorPath;if(!Array.isArray(path)||path.length<1||path.length>16)throw Error('Invalid shadow selector path');
    let root=document,n=null;
    for(let i=0;i<path.length;i++){
      const part=path[i];
      if(typeof part==='string'&&part.length<=4096)n=root.querySelector(part);
      else if(Array.isArray(part)&&part.length>0&&part.length<=64&&part.every(x=>Number.isInteger(x)&&x>=0&&x<100000)){
        n=root;for(const index of part){n=n?.children?.[index];if(!n)break;}
      }else throw Error('Invalid shadow selector segment');
      if(!n)return null;
      if(i<path.length-1){root=capturedShadowRoots.get(n)||n.shadowRoot;if(!root)return null;}
    }
    return n;
  }
  // A password, card, code or secret field, and any hidden one: never read back to an agent and never typed into by one.
  const secret=n=>{const t=(n.type||'').toLowerCase();return t==='password'||t==='hidden'||(!/^(button|submit|reset|image|checkbox|radio|file)$/.test(t)&&/cc-|card|cvv|cvc|csc|ssn|passw|secret|token|one-time-code/.test(((n.name||'')+' '+(n.id||'')+' '+(n.getAttribute('autocomplete')||'')).toLowerCase()));};
  function controls(){
    const result=[],stack=[document.documentElement];let visited=0;
    while(stack.length&&result.length<200&&visited++<10000){
      const n=stack.pop();if(!n)continue;
      if(n.matches('a,button,input,textarea,select,[role=button]'))result.push(n);
      const shadow=capturedShadowRoots.get(n)||n.shadowRoot;
      const children=[...n.children,...(shadow?[...shadow.children]:[])];
      for(let i=children.length-1;i>=0;i--)stack.push(children[i]);
    }
    return result;
  }
  document.addEventListener('pointermove',e=>{metrics.moves++;metrics.maxInputDelayMs=Math.max(metrics.maxInputDelayMs,Math.max(0,performance.now()-e.timeStamp));},true);
  document.addEventListener('click',e=>{
    if(!replaying&&port)port.postMessage({event:'click',selector:selector(e.target),trusted:e.isTrusted});
  },true);
  const recovering=new WeakMap(),playIntent=new WeakMap();
  const nativePlay=HTMLMediaElement.prototype.play,nativePause=HTMLMediaElement.prototype.pause;
  HTMLMediaElement.prototype.play=function(){playIntent.set(this,true);return nativePlay.call(this);};
  HTMLMediaElement.prototype.pause=function(){playIntent.set(this,false);return nativePause.call(this);};
  document.addEventListener('pause',e=>{if(e.target instanceof HTMLMediaElement&&!e.target.error)playIntent.set(e.target,false);},true);
  const progressiveMedia=new Map();
  function retireMedia(){for(const [n,life] of progressiveMedia)if(!n.isConnected||originalGet.call(n,'src')!==life.url)life.close();}
  setInterval(retireMedia,1000);
  new MutationObserver(retireMedia).observe(document,{subtree:true,childList:true,attributes:true,attributeFilter:['src']});
  function mediaEvent(target,event,signal,action){return new Promise((resolve,reject)=>{
    const clear=()=>{target.removeEventListener(event,done);target.removeEventListener('error',failed);signal.removeEventListener('abort',aborted);};
    const done=()=>{clear();resolve();},failed=()=>{clear();reject(Error('Progressive media decoder failed'));},aborted=()=>{clear();reject(new DOMException('Media retired','AbortError'));};
    target.addEventListener(event,done,{once:true});target.addEventListener('error',failed,{once:true});signal.addEventListener('abort',aborted,{once:true});
    if(signal.aborted){aborted();return;}try{action?.();}catch(e){clear();reject(e);}
  });}
  async function playProgressive(n,result,state,originalSource,url,time,rate){
    const controller=new AbortController(),signal=controller.signal;
    const response=await originalFetch(result.streamURL,{credentials:'omit',signal});
    if(!response.ok||!response.body)throw Error('Progressive media response unavailable');
    if(!n.isConnected||nativeCurrentSrc.get.call(n)!==url||recovering.get(n)!==state){controller.abort();return false;}
    const media=new MediaSource(),objectURL=URL.createObjectURL(media);
    let reader=null,closed=false;
    const life={url:objectURL,close(){if(closed)return;closed=true;controller.abort();reader?.cancel().catch(()=>{});URL.revokeObjectURL(objectURL);aliases.delete(objectURL);if(progressiveMedia.get(n)===life)progressiveMedia.delete(n);}};
    progressiveMedia.get(n)?.close();progressiveMedia.set(n,life);
    try{
      const opened=mediaEvent(media,'sourceopen',signal);
      aliases.set(objectURL,realURL(url));state.outputURL=objectURL;state.path='progressive';state.status='streaming';
      setURL(n,'src',originalSource??realURL(url),objectURL);n.load();n.playbackRate=rate;
      if(time)n.addEventListener('loadedmetadata',()=>{if(!closed)n.currentTime=time;},{once:true});
      const playing=(playIntent.get(n)??n.autoplay)?nativePlay.call(n):Promise.resolve();playing.catch(()=>{});
      await opened;
      const buffer=media.addSourceBuffer(result.mime);media.duration=result.duration;
      reader=response.body.getReader();
      for(;;){const {value,done}=await reader.read();if(done)break;await mediaEvent(buffer,'updateend',signal,()=>buffer.appendBuffer(value));}
      if(closed)throw new DOMException('Media retired','AbortError');
      if(media.readyState==='open')media.endOfStream();await playing;return true;
    }catch(error){life.close();throw error;}
  }
  function recoverMedia(n,event,probe=false){
    if(!(n instanceof HTMLVideoElement)||(!probe&&n.error?.code!==4)||!/^https?:/.test(nativeCurrentSrc.get.call(n)))return;
    const url=nativeCurrentSrc.get.call(n),originalSource=n.getAttribute('src');if(!isMappedOrigin(new URL(url).origin))return;
    const prior=recovering.get(n);
    if((prior?.url===url&&((prior.status!=='failed'&&(probe||prior.status!=='inspection-unavailable'))||prior.notifying))||aliases.has(url))return;
    if(!probe)event.stopImmediatePropagation();
    const state={url,status:'converting'};recovering.set(n,state);metrics.media.push(state);if(metrics.media.length>8)metrics.media.shift();
    const time=n.currentTime,rate=n.playbackRate,started=performance.now();
    n.requestVideoFrameCallback?.(()=>{if(recovering.get(n)===state)state.firstFrameMs=performance.now()-started;});
    (async()=>{
      let r=await originalFetch('/__rb_execution/recover'+(probe?'?probe=1':''),{method:'POST',body:url});if(!r.ok)throw Error(await r.text());let result=await r.json();state.confirmed=!!result.mime;
      const deadline=performance.now()+90000;
      async function status(){await new Promise(resolve=>setTimeout(resolve,100));r=await originalFetch('/__rb_execution/media/'+result.id);if(!r.ok)throw Error(await r.text());result=await r.json();Object.assign(state,{phase:result.phase,fetchMs:result.fetchMs,conversionMs:result.conversionMs,confirmed:!!result.mime});}
      while(result.status==='converting'&&performance.now()<deadline)await status();
      if(result.status==='not-needed'){state.status='not-needed';const index=metrics.media.indexOf(state);if(index>=0)metrics.media.splice(index,1);if(!probe)n.dispatchEvent(new Event('error'));return;}
      if(!n.isConnected||nativeCurrentSrc.get.call(n)!==url||recovering.get(n)!==state){state.status='superseded';return;}
      let progressive=false;
      const corsAllowed=new URL(result.url).origin===ownOrigin||(!result.credentialed&&(result.cors==='*'||result.cors===upstream.origin));
      if(result.status==='streaming'&&corsAllowed&&typeof MediaSource!=='undefined'&&MediaSource.isTypeSupported(result.mime)){
        try{progressive=await playProgressive(n,result,state,originalSource,url,time,rate);}
        catch(error){if(error.name==='AbortError'){state.status='superseded';return;}state.progressiveError=String(error);}
      }
      while(['converting','streaming'].includes(result.status)&&performance.now()<deadline)await status();
      Object.assign(state,{phase:result.phase,fetchMs:result.fetchMs,conversionMs:result.conversionMs});
      if(result.status!=='ready')throw Error(result.error||'Media recovery timed out');
      const physical=nativeCurrentSrc.get.call(n)||originalGet.call(n,'src');
      if(!n.isConnected||(physical!==url&&physical!==state.outputURL)||recovering.get(n)!==state){state.status='superseded';return;}
      if(!progressive){
        state.path='completed-file';aliases.set(result.url,realURL(url));state.outputURL=result.url;
        setURL(n,'src',originalSource??realURL(url),result.url);n.load();n.playbackRate=rate;
        if(time)n.addEventListener('loadedmetadata',()=>{n.currentTime=time;},{once:true});
        if(playIntent.get(n)??n.autoplay)await nativePlay.call(n);
      }
      state.status=recovering.get(n)===state?'recovered':'superseded';
    })().catch(error=>{const current=nativeCurrentSrc.get.call(n)||originalGet.call(n,'src');if(!n.isConnected||(current!==url&&current!==state.outputURL)||recovering.get(n)!==state){state.status='superseded';return;}state.error=String(error);
      // Missing video dimensions can simply mean playable audio. Failed optional inspection
      // must not fabricate a native media error; retain the reason for diagnostics instead.
      // A later real media error can still retry, and confirmed conversion failures stay visible.
      if(probe&&!state.confirmed&&!state.outputURL&&!n.error){state.status='inspection-unavailable';return;}
      state.status='failed';metrics.errors.push(String(error));state.notifying=true;try{n.dispatchEvent(new Event('error'));}finally{state.notifying=false;}});
  }
  document.addEventListener('error',e=>recoverMedia(e.target,e),true);
  document.addEventListener('loadedmetadata',e=>{const n=e.target;if(n instanceof HTMLVideoElement&&n.videoWidth===0&&!n.error)recoverMedia(n,e,true);},true);
  addEventListener('error',e=>{metrics.errors.push(String(e.message).slice(0,300));if(metrics.errors.length>20)metrics.errors.shift();});
  addEventListener('message',e=>{
    const physicalSource=nativeMessageSource.get.call(e);
    let child=liveChildren().find(c=>c.window===physicalSource);
    if(!child&&e.data?.type==='rb-execution-ready'&&e.data.session===config.session){
      const element=[...document.querySelectorAll('iframe')].find(n=>n.contentWindow===physicalSource);
      if(element&&liveChildren().filter(c=>c.kind==='frame').length<64){const id=crypto.randomUUID();child={id,kind:'frame',element,window:physicalSource,epoch:null,url:'',pending:new Map(),port:null};childWindows.set(id,child);}
    }
    const physicalOrigin=nativeMessageOrigin.get.call(e);
    if(child&&e.data?.type==='rb-execution-ready'&&e.data.session===config.session){
      if(!(()=>{try{return new URL(e.data.url).origin===physicalOrigin&&isMappedOrigin(physicalOrigin);}catch{return false;}})())return;
      releaseChild(child);child.url=realURL(e.data.url);
      const channel=new MessageChannel(),epoch=crypto.randomUUID();child.port=channel.port1;
      channel.port1.onmessage=event=>{
        if(child.port!==channel.port1)return;
        const d=event.data;
        if(d.event==='connected'){child.epoch=epoch;child.port.postMessage({op:'focusPolicy',allow:allowPageFocus});child.port.postMessage({op:'openPolicy',delegate:delegateOpens});return;}
        if(d.event==='leaving'){releaseChild(child);return;}
        // a frame's storage state goes up as this document's controller hears its own, marked as a frame's
        if(d.event==='storage'){port?.postMessage({...storageOf(d),frame:true});return;}
        // a frame's new window or download goes up to this document's controller as it is
        if(d.event==='open'){if(delegateOpens&&port&&['window','download'].includes(d.kind))port.postMessage({event:'open',kind:d.kind,url:String(d.url),local:String(d.local),from:String(d.from)});return;}
        const request=child.pending.get(d.id);if(request){clearTimeout(request.timer);child.pending.delete(d.id);d.ok?request.resolve(d.result):request.reject(Object.assign(Error(d.error),{unknown:!!d.unknown}));}
      };
      channel.port1.start();nativePostMessage.call(child.window,{type:'rb-execution-connect',session:config.session},physicalOrigin,[channel.port2]);return;
    }
    if(parent!==window&&physicalSource===parent&&e.origin===config.parent&&e.data?.type==='rb-execution-reconnect'&&e.data.session===config.session){ready();return;}
    if(e.data?.type!=='rb-execution-connect'||e.data.session!==config.session||!e.ports[0])return;
    const controller=parent!==window?parent:nativeOpener;
    const validOrigin=physicalOrigin===config.parent||(()=>{try{return isMappedOrigin(physicalOrigin);}catch{return false;}})();
    if(!controller||physicalSource!==controller||!validOrigin||e.data?.type!=='rb-execution-connect'||e.data.session!==config.session||!e.ports[0])return;
    port?.close();port=e.ports[0];
    const replyPort=port;
    port.onmessage=async event=>{
      const {id,op,code,selector:css}=event.data;
      try{
        let result;
        if(op==='focusPolicy'){allowPageFocus=!!event.data.allow;for(const child of liveChildren())child.port?.postMessage({op:'focusPolicy',allow:allowPageFocus});result=true;}
        else if(op==='openPolicy'){delegateOpens=!!event.data.delegate;for(const child of liveChildren())child.port?.postMessage({op:'openPolicy',delegate:delegateOpens});result=true;}
        else if(op==='storageFlush'){const depth=Number(event.data.depth)||0;if(depth>16)throw Error('Storage frame traversal limit exceeded');for(const child of liveChildren().filter(c=>c.port&&c.epoch)){await childCommand(child.kind==='frame'?{op:'frameCommand',frameId:child.id,frameEpoch:child.epoch,command:{op:'storageFlush',depth:depth+1}}:{op:'windowCommand',windowId:child.id,windowEpoch:child.epoch,command:{op:'storageFlush',depth:depth+1}});}await window.__rbStorageSync?.flush();result=window.__rbStorageSync?.status()||{pending:false};}
        else if(op==='storageStatus')result=window.__rbStorageSync?.status()||{pending:false};
        else if(op==='state')result={localURL:location.href,url:config.upstream+location.pathname+location.search+location.hash,title:document.title,metrics,storage:window.__rbStorageSync?.status(),fixture:window.executionFixture?.state()??null};
        else if(op==='read')result={url:config.upstream+location.pathname+location.search,title:document.title,text:(document.body?.innerText||'').slice(0,30000),elements:controls().map(n=>({selector:n.getRootNode()===document?selector(n):null,...(n.getRootNode()===document?{}:{selectorPath:selectorPath(n)}),tag:n.localName,text:(n.innerText||n.getAttribute('aria-label')||'').slice(0,200),value:secret(n)?null:n.value??null,...(n.type==='file'?{files:[...n.files].map(f=>({name:f.name,size:f.size,type:f.type}))}:{})}))};
        else if(op==='type'){const n=target(event.data);if(!n||!n.matches('input,textarea'))throw Error('Editable element not found');if(secret(n))throw Error('A password, card or secret field is never typed into');n.focus();const setter=Object.getOwnPropertyDescriptor(n instanceof HTMLTextAreaElement?HTMLTextAreaElement.prototype:HTMLInputElement.prototype,'value').set;setter.call(n,String(event.data.value??''));n.dispatchEvent(new InputEvent('input',{bubbles:true,composed:true,inputType:'insertText',data:String(event.data.value??'')}));n.dispatchEvent(new Event('change',{bubbles:true}));result=true;}
        else if(op==='frames')result=liveChildren().filter(c=>c.kind==='frame').map(c=>({id:c.id,epoch:c.epoch,url:c.url,selector:selector(c.element),connected:!!c.epoch}));
        else if(op==='windows')result=liveChildren().filter(c=>c.kind==='window').map(c=>({id:c.id,epoch:c.epoch,url:c.url,connected:!!c.epoch}));
        else if(op==='windowCommand'||op==='frameCommand')result=await childCommand(event.data);
        else if(op==='files'){
          const n=target(event.data),files=event.data.files;
          if(!n?.matches('input[type=file]')||n.disabled)throw Error('Enabled file input not found');
          if(!Array.isArray(files)||files.length>10||(!n.multiple&&files.length>1))throw Error('Invalid file count');
          let total=0;const transfer=new DataTransfer();
          for(const file of files){
            if(typeof file.name!=='string'||!file.name||file.name.length>255||/[\\/\x00]/.test(file.name)||typeof file.base64!=='string')throw Error('Invalid file metadata');
            const binary=atob(file.base64);total+=binary.length;if(total>524288)throw Error('Agent files exceed 512 KiB');
            transfer.items.add(new File([Uint8Array.from(binary,c=>c.charCodeAt(0))],file.name,{type:String(file.type||'application/octet-stream')}));
          }
          n.files=transfer.files;n.dispatchEvent(new Event('input',{bubbles:true,composed:true}));n.dispatchEvent(new Event('change',{bubbles:true}));
          result=[...n.files].map(f=>({name:f.name,size:f.size,type:f.type}));
        }
        else if(op==='scroll'){scrollTo({left:Number(event.data.x)||0,top:Number(event.data.y)||0,behavior:'instant'});result={x:scrollX,y:scrollY};}
        else if(op==='eval')result=await (0,eval)(code);
        else if(op==='click'){const n=target(event.data);if(!n)throw Error('Local element not found');replaying=true;try{n.click();}finally{replaying=false;}result=true;}
        else throw Error('Unknown local operation');
        replyPort.postMessage({id,ok:true,result:result??null});
      }catch(error){replyPort.postMessage({id,ok:false,error:String(error),unknown:!!error.unknown});}
    };port.start();port.postMessage({event:'connected'});storageTold();
  });
  // The storage script's state (execution-storage.js), told to the controller as it connects and whenever it changes: whether the profile's storage
  // was restored, whether a checkpoint is pending or failed. Never anything stored, only the state and its words, so the controller can say it quietly.
  function storageOf(x){return {event:'storage',restored:x?.restored!==false,syncing:x?.syncing!==false,pending:!!x?.pending,error:x?.error?String(x.error).slice(0,300):null};}
  function storageTold(){const s=window.__rbStorageSync?.status();if(s&&port)port.postMessage(storageOf(s));}
  addEventListener('robobrowser-storage',e=>{if(port)port.postMessage(storageOf(e.detail));});
  const ready=()=>{const controller=parent!==window?parent:nativeOpener;if(controller)nativePostMessage.call(controller,{type:'rb-execution-ready',session:config.session,url:location.href},'*');};
  addEventListener('pagehide',()=>{for(const life of progressiveMedia.values())life.close();for(const child of liveChildren()){releaseChild(child);if(child.kind==='window')child.window.close();}childWindows.clear();port?.postMessage({event:'leaving'});port?.close();port=null;});
  addEventListener('pageshow',e=>{if(e.persisted)ready();});
  ready();
})();
