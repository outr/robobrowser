package robobrowser.mirror

import com.sun.net.httpserver.HttpExchange
import fabric.*
import fabric.io.{JsonFormatter, JsonParser}
import robobrowser.{BrowserNetworkProxy, BrowserNetworkPolicy}
import org.jsoup.Jsoup
import org.jsoup.nodes.DataNode
import java.net.{URI, CookieManager, CookiePolicy, InetSocketAddress, Proxy}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*
import scala.io.Source

/** Local website execution with a resource gateway and an agent relay.
  * Every request to a site origin is first put to `admission` (R6: [[ExecutionAdmission]]), before the session is looked up, an origin waited for or
  * anything fetched: credentialed, anonymous (served credential-less, nothing of the profile reachable) or refused. With none, every request is served
  * as credentialed and the application must admit at its own boundary (the demo's and the tests' loopback). */
final class ExecutionGateway(address:String, profileDirectory:Option[java.nio.file.Path]=None, networkPolicy:BrowserNetworkPolicy=BrowserNetworkPolicy(),maxOrigins:Int=4096,maxUploadBytes:Long=64L*1024*1024, executionOrigins:Option[ExecutionOrigins]=None, admission:Option[ExecutionRequest=>ExecutionAdmission]=None) {
  private val publicOrigins=executionOrigins.getOrElse(ExecutionOrigins(ExecutionOriginAdapter.localhost(Option(URI.create(address).getPort).filter(_ > 0)),address))
  private val sites=publicOrigins.sites
  private def requestOrigin(e:HttpExchange,scheme:String=sites.scheme):String={
    val authority=Option(e.getRequestHeaders.getFirst("Host")).getOrElse("")
    val u=URI.create(scheme+"://"+authority)
    require(u.getHost!=null&&u.getUserInfo==null&&u.getRawAuthority==authority&&Option(u.getRawPath).forall(_.isEmpty)&&u.getRawQuery==null&&u.getRawFragment==null,"Invalid request host")
    scheme+"://"+u.getHost.toLowerCase+Option(u.getPort).filter(p=>p != -1&&p != (if(scheme=="https")443 else 80)).fold("")(p=>s":$p")
  }
  /** The upstream origin an open session's site key stands for, waiting up to `millis` for a key the bridge named but has not registered yet; none for a
    * session not open here or a key it never named. For an embedder telling what a request would reach before it is proxied. */
  def upstreamOf(session:String,key:String,millis:Long=0L):Option[String]=
    if(!key.matches("[a-f0-9]{12}"))None else Option(sessions.get(session)).flatMap(s=>if(millis<=0)Option(s.origins.get(key))else s.awaitOrigin(key,millis))
  private def registered(s:Session,u:URI):Option[String]=sites.identify(u).filter(_._2==s.id).flatMap((key,_)=>Option(s.origins.get(key)))
  require(maxUploadBytes>=1&&maxUploadBytes<=1024L*1024*1024,"Upload limit must be between one byte and one GiB")
  require(maxOrigins>=1&&maxOrigins<=16384,"Invalid execution origin budget")
  private val profiles=profileDirectory.map(new ExecutionProfiles(_))
  private class Session(val id:String,val profile:Option[ExecutionProfiles#Lease]) {
    val cookies=new ExecutionCookies(()=>startURL,()=>persist())
    val network=new BrowserNetworkProxy(networkPolicy)
    val transport=new Proxy(Proxy.Type.SOCKS,new InetSocketAddress("127.0.0.1",network.port))
    val http=new okhttp3.OkHttpClient.Builder().proxy(transport)
      .protocols(java.util.List.of(okhttp3.Protocol.HTTP_1_1))
      .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
      .eventListenerFactory(ExecutionHttp.events)
      .connectTimeout(15,java.util.concurrent.TimeUnit.SECONDS).readTimeout(30,java.util.concurrent.TimeUnit.SECONDS).build()
    val sockets=new ExecutionSockets(http,cookies)
    val fixtureHttp=http.newBuilder().proxy(Proxy.NO_PROXY).build()
    val origins=new ConcurrentHashMap[String,String]()
    val originKeys=new ConcurrentHashMap[String,String]()
    var fixture=false
    val agent=new ExecutionAgentRelay(if(profile.nonEmpty)new java.security.SecureRandom().nextLong(1L<<50)else 0L)
    val mode="local"
    var startURL=""
    var localURL=""
    private var profileReady=false
    // Storage checkpoints in files of their own beside the profile (2.5.9), each save writing only its origin's; a profile from before keeps them in
    // its `storage` field, moved there once here (and the field left out of the profile at its next save, `restoreProfile`).
    val storage=new ExecutionStorage(profile.fold[ExecutionStorageStore](new ExecutionStorageStore.Memory())(p=>
      new ExecutionStorageStore.Files(p.storageDirectory,p.data.get("storage"))))
    @volatile var fixtureLogin:Option[(String,String)]=None
    val media=new ExecutionMedia(url=>{
      val u=URI.create(url)
      val upstream=registered(this,u).getOrElse(throw new IllegalArgumentException("Unknown media origin"))
      (upstream+u.getRawPath+Option(u.getRawQuery).fold("")("?"+_),if(fixture&&upstream==address)Proxy.NO_PROXY else transport)
    },cookies)
    def persist():Unit=synchronized {
      if(profileReady)profile.foreach(_.save(obj("id"->str(id),"origins"->obj(origins.asScala.toList.map((k,v)=>k->str(v))*),"cookies"->cookies.snapshot,"url"->str(startURL))))
    }
    private val waiting=new AtomicInteger()
    /** The upstream of `key` once the bridge has registered it, waiting a bounded time: a page names a new origin's site before
      * its asynchronous registration arrives, so the site's first request may come first. */
    def awaitOrigin(key:String,millis:Long=10000):Option[String]=Option(origins.get(key)).orElse {
      if(waiting.incrementAndGet()>64){waiting.decrementAndGet();None}
      else try origins.synchronized {
        val end=System.currentTimeMillis()+millis
        while(!origins.containsKey(key)&&System.currentTimeMillis()<end)origins.wait(math.max(1L,end-System.currentTimeMillis()))
        Option(origins.get(key))
      }finally waiting.decrementAndGet()
    }
    def restoreProfile():Unit={
      profile.foreach {p=>
        val entries=p.data("origins").asObj.value
        require(entries.size<=maxOrigins,"Profile origin budget exceeded")
        entries.foreach {case(k,v)=>
          val u=URI.create(v.asString)
          require(k.matches("[a-f0-9]{12}")&&Set("http","https")(u.getScheme)&&u.getHost!=null&&u.getUserInfo==null,"Invalid stored origin")
          origins.put(k,v.asString);originKeys.putIfAbsent(v.asString,k);originKeys.putIfAbsent(ExecutionGateway.originOf(u),k)
        }
        cookies.restore(p.data("cookies"))
        startURL=p.data.get("url").map(_.asString).getOrElse("")
      }
      profileReady=true
      // a profile from before: its storage now in its own files, the profile written once without it
      if(profile.exists(_.data.get("storage").nonEmpty))persist()
    }
    def mapped(url:String):String={
      val u=URI.create(url);require(Set("http","https")(u.getScheme)&&u.getHost!=null&&u.getUserInfo==null,"HTTP(S) URL required")
      val upstream=ExecutionGateway.originOf(u)
      var added=false
      val key=origins.synchronized {
        Option(originKeys.get(upstream)).getOrElse {
          require(origins.size()<maxOrigins,"Experiment origin budget exceeded")
          // Deterministic, so the bridge names a new origin's mapped site at once (execution-bridge.js `map`) and registers it
          // asynchronously; a request reaching the site first waits for that registration (`awaitOrigin`). A collision with an
          // existing key falls back to a random one, which the bridge then learns from the registration's answer.
          val derived=ExecutionGateway.originKey(id,upstream)
          val k=if(origins.containsKey(derived))UUID.randomUUID().toString.replace("-","").take(12)else derived
          origins.put(k,upstream);originKeys.put(upstream,k);added=true;origins.notifyAll();k
        }
      }
      if(added)persist()
      sites.origin(key,id)+Option(u.getRawPath).filter(_.nonEmpty).getOrElse("/")+Option(u.getRawQuery).fold("")("?"+_)+Option(u.getRawFragment).fold("")("#"+_)
    }
  }
  /** The most a page's storage checkpoint may be (execution-storage.js says the same before it sends one). */
  private val StorageLimit=12*1024*1024
  private val sessions=new ConcurrentHashMap[String,Session]()
  private val writes=new ConcurrentHashMap[String,AtomicInteger]()
  private def resource(name:String):String={val s=Source.fromResource("robobrowser/mirror/"+name);try s.mkString finally s.close()}
  private def send(e:HttpExchange,status:Int,kind:String,body:Array[Byte]):Unit={
    e.getResponseHeaders.set("Content-Type",kind);e.getResponseHeaders.set("Cache-Control","no-store")
    e.getResponseHeaders.set("X-Content-Type-Options","nosniff")
    if(e.getRequestMethod=="HEAD"||status==204||status==304)e.sendResponseHeaders(status,-1)
    else{e.sendResponseHeaders(status,body.length);e.getResponseBody.write(body)}
  }
  private def json(e:HttpExchange,value:Json):Unit=send(e,200,"application/json",JsonFormatter.Compact(value).getBytes(UTF_8))
  def stop():Unit=sessions.values().asScala.toList.foreach(close)
  private def close(s:Session):Unit={
    sessions.remove(s.id,s)
    try {
      s.agent.close();s.sockets.close();s.media.close();s.http.dispatcher().cancelAll();s.http.connectionPool().evictAll();s.http.dispatcher().executorService().shutdown();writes.remove(s.id)
      s.network.close();s.persist()
    }finally s.profile.foreach(_.close())
  }
  def command(c:Json):Json=c("op").asString match {
    case "open" =>
      require(sessions.size()<3,"Close a session before opening another")
      val profile=c.get("profile").map(_.asString).filter(_.nonEmpty).map {name=>
        profiles.getOrElse(throw new IllegalArgumentException("Persistent profiles are not configured")).acquire(name)
      }
      val s=try {
        val id=profile.map(_.data("id").asString).getOrElse(UUID.randomUUID().toString.replace("-",""))
        require(id.matches("[a-f0-9]{32}"),"Invalid stored profile ID")
        new Session(id,profile)
      }catch{case e:Throwable=>profile.foreach(_.close());throw e}
      if(sessions.putIfAbsent(s.id,s)!=null){close(s);throw new IllegalArgumentException("Profile identity is already active")}
      try {
        s.restoreProfile()
        val url=c.get("url").map(_.asString).filter(_.nonEmpty).orElse(profile.flatMap(_.data.get("url")).map(_.asString).filter(_.nonEmpty)).getOrElse(address+"/fixture-execution?run="+s.id)
        s.fixture=url.startsWith(address+"/fixture-execution?")
        require(c.get("mode").forall(_.asString=="local"),"Only local execution is supported")
        val local=s.mapped(url);s.startURL=url;s.localURL=local;s.persist()
        describe(s)
      } catch{case e:Exception=>close(s);throw e}
    case "navigate" =>
      val s=session(c);require(s.mode=="local","Navigation requires the single local executor")
      val url=c("url").asString;val mapped=s.mapped(url)
      s.agent.detach(s.agent.state("epoch").asLong)
      s.synchronized {s.startURL=url;s.localURL=mapped;s.persist();describe(s)}
    case "location"|"resolveLocation" =>
      val s=session(c);val u=URI.create(c("url").asString)
      val upstream=registered(s,u).getOrElse(throw new IllegalArgumentException("Unregistered executing origin"))
      val original=upstream+Option(u.getRawPath).getOrElse("/")+Option(u.getRawQuery).fold("")("?"+_)+Option(u.getRawFragment).fold("")("#"+_)
      if(c("op").asString=="resolveLocation")obj((describe(s).asObj.value.toList.filterNot((k,_)=>Set("url","local")(k)):::List("url"->str(original),"local"->str(u.toString)))* )
      else s.agent.withDocument(c("epoch").asLong) {
        s.synchronized {s.localURL=u.toString;s.startURL=original;s.persist();describe(s)}
      }
    case "resume" => describe(session(c))
    case "close" => close(session(c));obj()
    case "agentAttach" => session(c).agent.attach()
    case "agentDetach" => session(c).agent.detach(c("epoch").asLong);obj()
    case "agentState" => session(c).agent.state
    case "agentExchange" => session(c).agent.exchange(c("epoch").asLong,c.get("ack").filter(_!=Null))
    case "agent" => session(c).agent.call(c("epoch").asLong,c("requestId").asString,c("command"))
    case "counts" => obj("writes"->num(Option(writes.get(c("id").asString)).fold(0)(_.get())),"networkDenied"->num(session(c).network.denied.get()))
    case _=>throw new IllegalArgumentException("Unknown execution operation")
  }
  private def describe(s:Session):Json=s.synchronized {obj("id"->str(s.id),"profile"->s.profile.map(p=>str(p.name)).getOrElse(Null),"mode"->str(s.mode),"url"->str(s.startURL),"local"->str(s.localURL),"tab"->Null,"parent"->str(publicOrigins.parent))}
  private def session(c:Json):Session=Option(sessions.get(c("id").asString)).getOrElse(throw new IllegalArgumentException("Execution session expired"))
  private val cssUrl="(?i)url\\(\\s*(['\"]?)([^'\")]*)\\1\\s*\\)".r
  private val cssImport="(?i)@import\\s+(['\"])([^'\"]*)\\1".r
  private def resolve(s:Session,base:String,target:String):String={
    if(target.trim.isEmpty||target.startsWith("#"))target
    else scala.util.Try(URI.create(base).resolve(target)).toOption match {
      case Some(u) if Set("http","https")(u.getScheme)=>s.mapped(u.toString)
      case _=>target
    }
  }
  private def link(s:Session,base:String,target:String):String={
    if(target.trim.isEmpty||target.startsWith("#"))target
    else scala.util.Try(URI.create(base).resolve(target)).toOption match {
      case Some(u) if Set("http","https")(u.getScheme)=>
        val origin=s"${u.getScheme}://${u.getRawAuthority}"
        if(s.originKeys.containsKey(origin))s.mapped(u.toString)
        else URI.create(s.mapped(base)).resolve("/__rb_execution/navigate?target="+ExecutionGateway.targetParam(u.toString)).toString
      case _=>target
    }
  }
  private val refreshValue="""(?is)^\s*(\d+(?:\.\d*)?)\s*(?:[;,]\s*(?:url\s*=\s*)?(['"]?)(.*?)\2\s*)?$""".r
  /** A refresh (`<meta http-equiv=refresh content>` or the `Refresh` header): its delay kept, its target the mapped site of where it sends the page (an
    * origin not met yet through the navigation route, as a link's); none where it would leave http(s) or cannot be read. */
  private def refresh(s:Session,base:String,value:String):Option[String]=value match {
    case refreshValue(delay,_,target) if target==null||target.trim.isEmpty=>Some(delay)
    case refreshValue(delay,_,target)=>scala.util.Try(URI.create(base).resolve(target.trim)).toOption.filter(u=>Set("http","https")(u.getScheme)).map(u=>delay+";url="+link(s,base,u.toString))
    case _=>None
  }
  private def css(s:Session,base:String,text:String):String={
    val urls=cssUrl.replaceAllIn(text,m=>java.util.regex.Matcher.quoteReplacement("url(\""+resolve(s,base,m.group(2))+"\")"))
    cssImport.replaceAllIn(urls,m=>java.util.regex.Matcher.quoteReplacement("@import \""+resolve(s,base,m.group(2))+"\""))
  }
  private def html(s:Session,url:String,bytes:Array[Byte],refreshHeader:Option[String]=None):String={
    val d=Jsoup.parse(new java.io.ByteArrayInputStream(bytes),null,url)
    // a `Refresh` header on a page: kept as the document's own meta refresh, since the rewritten page is written in by the storage script, which would
    // cancel a refresh the wrapper's header started (the request reached the target, the page never left)
    refreshHeader.foreach(v=>d.head().prependElement("meta").attr("http-equiv","refresh").attr("content",v))
    val hasBase=d.selectFirst("base[href]")!=null
    val base=Option(d.selectFirst("base[href]")).map(_.absUrl("href")).filter(_.nonEmpty).getOrElse(url)
    d.select("base,meta[http-equiv~=(?i)^content-security-policy$]").remove()
    // A refresh (an OAuth provider's "Redirecting…" page after its consent, sending the answer to a command's loopback listener) stays a refresh, to the
    // target's mapped site; one leaving http(s), or one that cannot be read, is removed (all were, and such a page then did nothing)
    for(n<-d.select("meta[http-equiv~=(?i)^refresh$]").asScala)refresh(s,base,n.attr("content")) match {
      case Some(v)=>n.attr("content",v)
      case None=>n.remove()
    }
    d.select("[integrity]").removeAttr("integrity")
    for(n<-d.getAllElements.asScala){
      val attributes=List("href","src","action","poster","formaction","data-src","srcset","imagesrcset").filter(n.hasAttr).map(a=>a->str(n.attr(a)))
      if(attributes.nonEmpty)n.attr("data-rb-original-urls",JsonFormatter.Compact(obj(attributes*)))
    }
    for(attr<-List("href","src","action","poster","formaction","data-src");n<-d.select(s"[$attr]").asScala)n.attr(attr,if(attr=="href"&&Set("a","area")(n.normalName()))link(s,base,n.attr(attr))else resolve(s,base,n.attr(attr)))
    for(attr<-List("srcset","imagesrcset");n<-d.select(s"[$attr]").asScala if !n.attr(attr).contains("data:")){
      n.attr(attr,n.attr(attr).split(",").map { item=>val parts=item.trim.split("\\s+",2);resolve(s,base,parts(0))+parts.drop(1).map(" "+_).mkString }.mkString(", "))
    }
    d.select("style").asScala.foreach(n=>{val value=css(s,base,n.data());n.empty();n.appendChild(new DataNode(value))})
    d.select("[style]").asScala.foreach(n=>n.attr("style",css(s,base,n.attr("style"))))
    // The document's script-visible cookies and how a key names a site travel with it, so `document.cookie` and a new origin's
    // mapping need no synchronous request (execution-bridge.js). The rewritten document is served no-store.
    val config=JsonFormatter.Compact(obj("session"->str(s.id),"upstream"->str(URI.create(url).resolve("/").toString.stripSuffix("/")),"parent"->str(publicOrigins.parent),"base"->str(base),"hasBase"->bool(hasBase),"origins"->obj(s.origins.asScala.toList.map{case(k,v)=>sites.origin(k,s.id)->str(v)}*),"cookies"->s.cookies.scriptCopy(url),"site"->siteTemplate(s.id),"budget"->num(math.max(0,maxOrigins-s.origins.size()))))
    // Configuration is JSON in an attribute, never interpolated into executable page code.
    d.head().prependElement("script").attr("src","/__rb_execution/bridge.js").attr("data-config",config)
    d.outputSettings().charset(UTF_8).prettyPrint(false)
    val page=JsonFormatter.Compact(str(d.outerHtml())).replace("<","\\u003c")
    s"""<!doctype html><html><head><meta charset="utf-8"><script id="rb-storage-document" type="application/json">$page</script><script src="/__rb_execution/storage.js"></script></head><body></body></html>"""
  }
  /** How this session's site origins are spelled around a key (`prefix + key + suffix`), when the adapter names them so; else
    * null, and the bridge asks the gateway for each new origin as before. */
  private def siteTemplate(id:String):Json=scala.util.Try {
    val (k1,k2)=("0123456789ab","ba9876543210")
    val o=sites.origin(k1,id);val i=o.indexOf(k1)
    require(i>=0&&o.indexOf(k1,i+1)<0)
    val (prefix,suffix)=(o.take(i),o.drop(i+k1.length))
    require(sites.origin(k2,id)==prefix+k2+suffix)
    obj("prefix"->str(prefix),"suffix"->str(suffix))
  }.getOrElse(Null)
  private def proxy(e:HttpExchange,s:Session,upstream:String,anonymous:Boolean=false):Unit={
    val path=e.getRequestURI.getRawPath
    if(anonymous&& !ExecutionAdmission.anonymousRoute(path))send(e,403,"text/plain","This request was admitted without the session's credentials; it cannot reach the browser profile.".getBytes(UTF_8))
    else if(path=="/__rb_execution/bridge.js")send(e,200,"text/javascript",("(()=>{"+resource("execution-sockets.js")+resource("execution-bridge.js")+"})();").getBytes(UTF_8))
    else if(path=="/__rb_execution/storage.js")send(e,200,"text/javascript",resource("execution-storage.js").getBytes(UTF_8))
    else if(path=="/__rb_execution/storage"){
      // Answered in the storage script's own terms, never as the gateway's 502 (a proxy failure): a stale revision is 409 with the current one, so the
      // page rebases its pending data; a checkpoint too large is 413; anything else the request got wrong is 400 (execution-storage.js).
      def refuse(status:Int,why:String):Unit=send(e,status,"application/json",JsonFormatter.Compact(obj("error"->str(why.take(500)))).getBytes(UTF_8))
      try {
        require(e.getRequestMethod=="POST","POST required")
        if(!Option(e.getRequestHeaders.getFirst("Origin")).contains(requestOrigin(e)))refuse(403,"Storage access requires the owning origin")
        else {
        val bytes=e.getRequestBody.readNBytes(StorageLimit+1)
        if(bytes.length>StorageLimit)refuse(413,"Storage request too large")
        else {
          val c=JsonParser(new String(bytes,UTF_8))
          json(e,if(c("op").asString=="read")s.storage.read(upstream)else {
            require(c("op").asString=="write","Unknown storage operation");s.storage.write(upstream,c)
          })
        }
        }
      }catch{
        case conflict:ExecutionStorageConflict=>send(e,409,"application/json",JsonFormatter.Compact(obj("error"->str(conflict.getMessage),"revision"->num(conflict.revision))).getBytes(UTF_8))
        case tooLarge:IllegalArgumentException if Option(tooLarge.getMessage).exists(m=>m.contains("exceeds")||m.contains("limit exceeded"))=>refuse(413,tooLarge.getMessage)
        // the profile could not be written: nothing acknowledged, the page keeps its data and tries again
        case io@(_:java.io.IOException|_:java.io.UncheckedIOException)=>refuse(503,"The profile could not be saved: "+Option(io.getMessage).getOrElse(io.getClass.getSimpleName))
        case bad:RuntimeException=>refuse(400,Option(bad.getMessage).getOrElse("Invalid storage request"))
      }
    }
    else if(path=="/__rb_execution/socket"){
      require(e.getRequestMethod=="POST","POST required")
      require(Option(e.getRequestHeaders.getFirst("Origin")).contains(requestOrigin(e)),"Socket access requires the owning origin")
      val bytes=e.getRequestBody.readNBytes(2*1024*1024+1);require(bytes.length<=2*1024*1024,"Socket operation too large")
      val answer=s.sockets.command(upstream,JsonParser(new String(bytes,UTF_8)))
      // An opened socket's handshake may have set cookies: the page's copy comes with the event (execution-sockets.js `heard`).
      if(answer.get("events").exists(_.asVector.exists(_("event")==str("open")))){
        val copy=JsonFormatter.Compact(s.cookies.scriptCopy(upstream+"/"))
        e.getResponseHeaders.set("X-RB-Cookies",if(copy.length<=8192)java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(copy.getBytes(UTF_8))else "stale")
      }
      json(e,answer)
    }
    else if(path=="/__rb_execution/cookies"){
      require(e.getRequestMethod=="POST","POST required")
      require(Option(e.getRequestHeaders.getFirst("Origin")).contains(requestOrigin(e)),"Cookie access requires the owning origin")
      val bytes=e.getRequestBody.readNBytes(65537);require(bytes.length<=65536,"Cookie operation too large")
      val c=JsonParser(new String(bytes,UTF_8))
      def at(suffix:String):String={require(suffix.startsWith("/")&& !suffix.startsWith("//")&& !suffix.contains('\\'),"Invalid cookie path");upstream+suffix}
      val url=at(c("path").asString)
      // A bridge from before the page kept its own copy writes one value; the copy's bridge sends its writes in order, batched.
      c.get("value").foreach(v=>s.cookies.scriptWrite(url,v.asString))
      val writes=c.get("writes").map(_.asVector).getOrElse(Vector.empty)
      require(writes.size<=64,"Too many cookie writes")
      s.cookies.scriptWrites(writes.map(w=>at(w("path").asString)->w("value").asString))
      val copy=s.cookies.scriptCopy(url)
      val unchanged=c.get("known").exists(_==copy("version"))
      json(e,obj(("value"->str(s.cookies.scriptRead(url)))::("version"->copy("version"))::(if(unchanged)Nil else List("cookies"->copy))*))
    }
    else if(path=="/__rb_execution/recover"){
      require(e.getRequestMethod=="POST","POST required")
      val bytes=e.getRequestBody.readNBytes(8193);require(bytes.length<=8192,"Media URL too large")
      json(e,s.media.begin(new String(bytes,UTF_8),Option(e.getRequestURI.getRawQuery).contains("probe=1")))
    }else if(path.startsWith("/__rb_execution/media/")){
      val id=path.stripPrefix("/__rb_execution/media/")
      if(id.endsWith(".stream")){
        require(e.getRequestMethod=="GET","GET required")
        val (in,cors)=s.media.open(id.stripSuffix(".stream"),requestOrigin(e))
        try{
          cors.foreach(v=>e.getResponseHeaders.set("Access-Control-Allow-Origin",if(v=="*"||v=="null")v else URI.create(s.mapped(v)).resolve("/").toString.stripSuffix("/")))
          e.getResponseHeaders.set("Content-Type","video/mp4");e.getResponseHeaders.set("Cache-Control","no-store")
          e.getResponseHeaders.set("X-Content-Type-Options","nosniff")
          e.sendResponseHeaders(200,0);ExecutionMediaBuffer.transfer(in,e.getResponseBody)
        }finally in.close()
      }else if(!id.endsWith(".mp4"))json(e,s.media.status(id))
      else {
        val origin=requestOrigin(e)
        val (bytes,cors)=s.media.bytes(id.stripSuffix(".mp4"),origin)
        cors.foreach(v=>e.getResponseHeaders.set("Access-Control-Allow-Origin",if(v=="*"||v=="null")v else URI.create(s.mapped(v)).resolve("/").toString.stripSuffix("/")))
        e.getResponseHeaders.set("Accept-Ranges","bytes")
        val range=Option(e.getRequestHeaders.getFirst("Range"))
        ExecutionRange.range(range,bytes.length) match {
          case Some((a,b))=>if(range.nonEmpty)e.getResponseHeaders.set("Content-Range",s"bytes $a-$b/${bytes.length}");send(e,if(range.nonEmpty)206 else 200,"video/mp4",java.util.Arrays.copyOfRange(bytes,a,b+1))
          case None=>e.getResponseHeaders.set("Content-Range",s"bytes */${bytes.length}");send(e,416,"text/plain",Array.emptyByteArray)
        }
      }
    }
    else if(path=="/__rb_execution/navigate"){
      require(Set("GET","HEAD")(e.getRequestMethod),"GET or HEAD required")
      val query=Option(e.getRequestURI.getRawQuery).getOrElse("")
      require(query.startsWith("target=")&&query.length<=16384,"Invalid navigation target")
      val target=ExecutionGateway.targetOf(query.stripPrefix("target="))
      e.getResponseHeaders.set("Location",s.mapped(target))
      e.getResponseHeaders.set("Cache-Control","no-store")
      e.sendResponseHeaders(302,-1)
    }
    else if(path=="/__rb_execution/origin"){
      require(e.getRequestMethod=="POST","POST required")
      require(Option(e.getRequestHeaders.getFirst("Origin")).contains(requestOrigin(e)),"Origin lookup requires the owning origin")
      val body=e.getRequestBody.readNBytes(8193);require(body.length<=8192,"Origin too large")
      val original=scala.util.Try(URI.create(new String(body,UTF_8))).toOption.flatMap(registered(s,_))
      json(e,obj("upstream"->original.map(str).getOrElse(Null)))
    }
    else if(path=="/__rb_execution/maps"){
      // The bridge's asynchronous registration of origins it has already named by their deterministic keys.
      require(e.getRequestMethod=="POST","POST required")
      require(Option(e.getRequestHeaders.getFirst("Origin")).contains(requestOrigin(e)),"Origin registration requires the owning origin")
      val body=e.getRequestBody.readNBytes(65537);require(body.length<=65536,"Registration too large")
      val list=JsonParser(new String(body,UTF_8)).asVector;require(list.size<=64,"Too many origins")
      json(e,arr(list.map {v=>
        val u=URI.create(v.asString)
        require(Set("http","https")(u.getScheme)&&Option(u.getRawPath).forall(p=>p.isEmpty||p=="/")&&u.getRawQuery==null&&u.getRawFragment==null,"An origin is required")
        val mapped=URI.create(s.mapped(ExecutionGateway.originOf(u)+"/"))
        obj("upstream"->str(ExecutionGateway.originOf(u)),"origin"->str(mapped.getScheme+"://"+mapped.getRawAuthority))
      }*))
    }
    else if(path=="/__rb_execution/map"){
      require(e.getRequestMethod=="POST","POST required")
      val body=e.getRequestBody.readNBytes(8193);require(body.length<=8192,"URL too large")
      val input=new String(body,UTF_8)
      val u=URI.create(input)
      val real=registered(s,u).map(_+Option(u.getRawPath).getOrElse("/")+Option(u.getRawQuery).fold("")("?"+_)+Option(u.getRawFragment).fold("")("#"+_)).getOrElse(input)
      val original=URI.create(real)
      json(e,obj("url"->str(s.mapped(real)),"upstream"->str(original.getScheme+"://"+original.getRawAuthority)))
    } else {
      val mappedURL=requestOrigin(e)+e.getRequestURI.toString
      (if(anonymous)None else s.media.cached(mappedURL)) match {case Some((bytes,cors))=>
        cors.foreach(v=>e.getResponseHeaders.set("Access-Control-Allow-Origin",if(v=="*"||v=="null")v else URI.create(s.mapped(v)).resolve("/").toString.stripSuffix("/")))
        e.getResponseHeaders.set("Accept-Ranges","bytes")
        val range=Option(e.getRequestHeaders.getFirst("Range"))
        ExecutionRange.range(range,bytes.length) match {
          case Some((a,b))=>if(range.nonEmpty)e.getResponseHeaders.set("Content-Range",s"bytes $a-$b/${bytes.length}");send(e,if(range.nonEmpty)206 else 200,"video/mp4",java.util.Arrays.copyOfRange(bytes,a,b+1))
          case None=>e.getResponseHeaders.set("Content-Range",s"bytes */${bytes.length}");send(e,416,"text/plain",Array.emptyByteArray)
        }
        return
        case None=>()
      }
      val credentialMode=if(path.startsWith("/__rb_execution/fetch/"))Some(path.stripPrefix("/__rb_execution/fetch/"))else None
      credentialMode.foreach(m=>require(Set("omit","same-origin","include")(m),"Invalid credential mode"))
      val requestPath=if(credentialMode.nonEmpty){
        val query=Option(e.getRequestURI.getRawQuery).getOrElse("")
        require(query.startsWith("target="),"Missing request target")
        val target=ExecutionGateway.targetOf(query.stripPrefix("target="))
        require(target.startsWith("/")&& !target.startsWith("//")&& !target.contains('\\'),"Invalid request target")
        require(!URI.create(target).getPath.startsWith("/__rb_execution/"),"Reserved request target")
        target
      }else e.getRequestURI.toString
      val url=upstream+requestPath
      val contentLength=Option(e.getRequestHeaders.getFirst("Content-Length")).map(_.toLong).getOrElse(-1L)
      require(contentLength>= -1,"Invalid upload length")
      if(contentLength>maxUploadBytes){send(e,413,"text/plain","Upload exceeds configured request limit".getBytes(UTF_8));return}
      // A public page cannot turn this gateway into access to host-local services. The
      // controlled fixture is the sole loopback exception. SOCKS policy pins checked IPs.
      val client=if(s.fixture&&upstream==address)s.fixtureHttp else s.http
      val request=new okhttp3.Request.Builder().url(url)
      val requestHeaders=new java.util.HashMap[String,java.util.List[String]]()
      def header(k:String,v:String):Unit={request.addHeader(k,v);requestHeaders.put(k,java.util.List.of(v))}
      val dropped=Set("host","cookie","connection","content-length","accept-encoding","authorization","proxy-authorization","origin","referer")
      // Preserve request mode and browser hints. Removing navigation metadata makes
      // some upstreams return an error document for an otherwise valid browser request.
      // Site/destination describe the proxy iframe, so do not forward those unchanged.
      val browserHeaders=Set("sec-fetch-mode","sec-fetch-user")
      e.getRequestHeaders.asScala.foreach{case(k,vs)=>
        val name=k.toLowerCase
        if(!dropped(name)&&(!name.startsWith("sec-")||browserHeaders(name)||name.startsWith("sec-ch-")))vs.asScala.foreach(v=>header(k,v))
      }
      header("Accept-Encoding","identity")
      // Map only origins belonging to this session. Never grant an unrelated caller an upstream origin.
      def realOrigin(v:String):Option[String]=scala.util.Try(URI.create(v)).toOption.flatMap {u=>
        registered(s,u)
      }
      Option(e.getRequestHeaders.getFirst("Origin")).flatMap(realOrigin).foreach(v=>header("Origin",v))
      Option(e.getRequestHeaders.getFirst("Referer")).foreach {v=>realOrigin(v).foreach(o=>{val u=URI.create(v);header("Referer",o+Option(u.getRawPath).getOrElse("/")+Option(u.getRawQuery).fold("")("?"+_))})}
      // A website's explicit API authorization is distinct from the control-service credential.
      // Forward it only for requests originating from this session's mapped browser pages.
      val mappedCaller=Option(e.getRequestHeaders.getFirst("Origin")).flatMap(realOrigin).nonEmpty||
        (Option(e.getRequestHeaders.getFirst("Sec-Fetch-Site")).contains("same-origin")&&Option(e.getRequestHeaders.getFirst("Referer")).flatMap(realOrigin).nonEmpty)
      if(mappedCaller&& !anonymous)Option(e.getRequestHeaders.getFirst("Authorization")).foreach(v=>header("Authorization",v))
      val sameOrigin=Option(e.getRequestHeaders.getFirst("Origin")).flatMap(realOrigin).contains(upstream)||
        Option(e.getRequestHeaders.getFirst("Sec-Fetch-Site")).contains("same-origin")
      // an anonymous request is asked of the site as the browser asked it: with no credentials, whatever mode the bridge named
      val credentials= !anonymous&&credentialMode.forall(m=>m=="include"||(m=="same-origin"&&sameOrigin))
      val cookie=if(credentials)s.cookies.header(url,e.getRequestMethod,Option(e.getRequestHeaders.getFirst("Sec-Fetch-Mode")).contains("navigate"))else ""
      if(cookie.nonEmpty)request.addHeader("Cookie",cookie)
      val method=e.getRequestMethod
      val hasBody=contentLength>0||e.getRequestHeaders.getFirst("Transfer-Encoding")!=null||Set("POST","PUT","PATCH","PROPPATCH","REPORT")(method)
      val payload=if(hasBody)new ExecutionUploadBody(e.getRequestBody,contentLength,maxUploadBytes)else null
      // a destination the network policy refuses is said in words (BrowserNetworkRefused), never the JDK's "SOCKS: Connection not allowed by ruleset"
      val response=try ExecutionHttp.execute(client,request.method(method,payload).build()) catch {
        case socks:java.net.SocketException if robobrowser.BrowserNetworkRefused.bySocks(socks)=>
          val u=URI.create(url)
          throw networkPolicy.refusal(u.getHost,if(u.getPort != -1)u.getPort else if(u.getScheme=="https")443 else 80).getOrElse(socks)
      }
      try {
      val status=response.code()
      val headers=response.headers().toMultimap.asScala.toMap
      if(credentials)s.cookies.put(URI.create(url),headers.asJava)
      val setsCookies=credentials&&headers.exists((k,vs)=>k!=null&&k.equalsIgnoreCase("set-cookie")&& !vs.isEmpty)
      def first(name:String):Option[String]=headers.find(_._1.equalsIgnoreCase(name)).flatMap(_._2.asScala.headOption)
      val kind=first("content-type").getOrElse("application/octet-stream")
      val attachment=first("content-disposition").exists(_.takeWhile(_!=';').trim.equalsIgnoreCase("attachment"))
      // an anonymous answer never carries the session's configuration (its origins, the page's cookie copy): HTML passes as it is, sandboxed below
      val isHtml=kind.toLowerCase.startsWith("text/html")
      val rewritten= !attachment&&((isHtml&& !anonymous)||kind.toLowerCase.startsWith("text/css"))
      val omit=Set("content-length","transfer-encoding","connection","set-cookie","content-security-policy","content-security-policy-report-only","x-frame-options","cross-origin-opener-policy","cross-origin-embedder-policy","cross-origin-resource-policy","strict-transport-security","content-encoding","location","access-control-allow-origin","clear-site-data","link","refresh")
      headers.foreach{case(k,vs)=>if(!omit(k.toLowerCase)||(!rewritten&&k.equalsIgnoreCase("content-encoding")))vs.asScala.foreach(v=>e.getResponseHeaders.add(k,v))}
      first("location").foreach {v=>
        val mapped=resolve(s,url,v)
        val redirect=credentialMode.fold(mapped){mode=>
          val u=URI.create(mapped)
          s"${u.getScheme}://${u.getRawAuthority}/__rb_execution/fetch/$mode?target="+ExecutionGateway.targetParam(Option(u.getRawPath).getOrElse("/")+Option(u.getRawQuery).fold("")("?"+_))
        }
        e.getResponseHeaders.set("Location",redirect)
      }
      // a `Refresh` header sends the page on as a meta refresh does: to the target's mapped site, never straight to the site itself
      if(!(rewritten&&isHtml))first("refresh").flatMap(refresh(s,url,_)).foreach(v=>e.getResponseHeaders.set("Refresh",v))
      first("access-control-allow-origin").foreach(v=>e.getResponseHeaders.set("Access-Control-Allow-Origin",if(v=="*"||v=="null")v else URI.create(s.mapped(v)).resolve("/").toString.stripSuffix("/")))
      // A response that set cookies carries the calling page's new script-visible copy (its own origin's, never another's), so its
      // document.cookie is current when the page sees the response, with no request of its own (execution-bridge.js `jar.heard`).
      if(setsCookies)Option(e.getRequestHeaders.getFirst("Origin")).flatMap(realOrigin).orElse(Option(e.getRequestHeaders.getFirst("Referer")).flatMap(realOrigin)).foreach {caller=>
        val copy=JsonFormatter.Compact(s.cookies.scriptCopy(caller+"/"))
        e.getResponseHeaders.set("X-RB-Cookies",if(copy.length<=8192)java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(copy.getBytes(UTF_8))else "stale")
        if(e.getResponseHeaders.containsKey("Access-Control-Allow-Origin"))e.getResponseHeaders.add("Access-Control-Expose-Headers","X-RB-Cookies")
      }
      e.getResponseHeaders.set("Referrer-Policy","same-origin")
      // Page scripts cannot frame or call the demo control origin; their capability only fetches site resources.
      e.getResponseHeaders.set("Content-Security-Policy",publicOrigins.sitePolicy(s.id)+(if(anonymous&&isHtml)"; sandbox" else ""))
      val in=Option(response.body()).map(_.byteStream()).getOrElse(java.io.InputStream.nullInputStream())
      try {
        if(rewritten){
          val decoded=first("content-encoding").map(_.toLowerCase) match {
            case None|Some("identity")=>in
            case Some("gzip")=>new java.util.zip.GZIPInputStream(in)
            case Some("deflate")=>new java.util.zip.InflaterInputStream(in)
            case _=>throw new IllegalArgumentException("Unsupported experiment document encoding")
          }
          val bytes=decoded.readNBytes(8*1024*1024+1);require(bytes.length<=8*1024*1024,"Experiment document limit")
          val text=if(kind.toLowerCase.startsWith("text/html"))html(s,url,bytes,first("refresh"))else css(s,url,new String(bytes,UTF_8))
          // A rewritten document carries this session's origins and the page's cookie copy: never cached.
          if(kind.toLowerCase.startsWith("text/html")){e.getResponseHeaders.remove("Expires");e.getResponseHeaders.remove("ETag");e.getResponseHeaders.remove("Last-Modified")}
          send(e,status,kind.takeWhile(_!=';')+"; charset=utf-8",text.getBytes(UTF_8))
        }else {
          e.getResponseHeaders.set("Content-Type",kind)
          if(kind.toLowerCase.startsWith("video/"))e.getResponseHeaders.set("Cache-Control","no-store")
          if(e.getRequestMethod=="HEAD"||Set(204,304)(status))e.sendResponseHeaders(status,-1)
          else {e.sendResponseHeaders(status,0);in.transferTo(e.getResponseBody)}
        }
      }finally{in.close()}
      }finally response.close()
    }
  }
  /** Called before demo routes: a website origin must never fall through to /api or /control. */
  def route(e:HttpExchange):Boolean={
    val uri=scala.util.Try(URI.create(requestOrigin(e))).toOption
    val controller=URI.create(publicOrigins.parent)
    val isController=scala.util.Try(requestOrigin(e,controller.getScheme)).toOption.contains(publicOrigins.parent)
    if(!isController){
      try {
        val (key,id)=uri.flatMap(sites.identify).getOrElse(throw new IllegalArgumentException("Unknown execution origin"))
        // R6: admitted before anything else (the session looked up, an origin waited for, a byte fetched); a hook that fails refuses
        val decided=admission.fold(ExecutionAdmission.Credentialed) {hook=>
          val request=ExecutionRequest.of(e,id,key,uri.fold("")(_.toString))
          scala.util.Try(hook(request)).getOrElse(ExecutionAdmission.Refused(403,"Not admitted."))
        }
        decided match {
          case ExecutionAdmission.Refused(status,reason)=>
            send(e,if(status>=400&&status<=599)status else 403,"text/plain",Option(reason).getOrElse("Not admitted.").take(500).getBytes(UTF_8))
          case admitted=>
            val s=Option(sessions.get(id)).getOrElse(throw new IllegalArgumentException("Execution session expired"))
            val upstream=s.awaitOrigin(key).getOrElse(throw new IllegalArgumentException("Unknown upstream origin"))
            proxy(e,s,upstream,anonymous=admitted==ExecutionAdmission.Anonymous)
        }
      }catch{
        case refused:robobrowser.BrowserNetworkRefused=>
          if(e.getResponseCode<0){e.getResponseHeaders.set("Content-Security-Policy","sandbox; default-src 'none'; style-src 'unsafe-inline'");send(e,403,"text/html; charset=utf-8",refused.page)}else e.close()
        case ex:Exception=>if(e.getResponseCode<0)send(e,502,"text/plain",Option(ex.getMessage).getOrElse("Proxy failed").take(500).getBytes(UTF_8))else e.close()
      }
      true
    }else e.getRequestURI.getPath match {
      case "/"|"/execution"=>
        e.getResponseHeaders.set("Content-Security-Policy",publicOrigins.shellPolicy)
        send(e,200,"text/html; charset=utf-8",resource("execution.html").getBytes(UTF_8));true
      case "/execution.js"=>send(e,200,"text/javascript",resource("execution.js").getBytes(UTF_8));true
      case "/fixture-execution"=>
        val mode=Option(e.getRequestHeaders.getFirst("Sec-Fetch-Mode")).filter(Set("navigate","cors","same-origin","no-cors")).getOrElse("missing")
        val html=resource("execution-fixture.html").replace("<body>",s"<body data-request-mode=\"$mode\">")
        send(e,200,"text/html; charset=utf-8",html.getBytes(UTF_8));true
      case "/fixture-execution.js"=>send(e,200,"text/javascript",resource("execution-fixture.js").getBytes(UTF_8));true
      case p if p.startsWith("/fixture-execution-auth/")=>
        val run=Option(e.getRequestURI.getRawQuery).getOrElse("").stripPrefix("run=")
        val s=Option(sessions.get(run)).getOrElse(throw new IllegalArgumentException("Unknown fixture run"))
        p.stripPrefix("/fixture-execution-auth/") match {
          case "login"=>
            require(e.getRequestMethod=="POST","POST required")
            val username=new String(e.getRequestBody.readNBytes(128),UTF_8)
            val id=UUID.randomUUID().toString;s.fixtureLogin=Some(id->username)
            e.getResponseHeaders.add("Set-Cookie",s"fixtureLogin=$id; Path=/; HttpOnly; SameSite=Lax")
            e.getResponseHeaders.add("Set-Cookie","fixtureCSRF=visible; Path=/; SameSite=Lax")
            json(e,obj("ok"->bool(true)))
          case "me"=>
            val cookie=Option(e.getRequestHeaders.getFirst("Cookie")).getOrElse("")
            val user=s.fixtureLogin.filter((id,_)=>cookie.split("; ").contains("fixtureLogin="+id)).map(_._2)
            json(e,obj("user"->user.map(str).getOrElse(Null),"scriptCookie"->bool(cookie.split("; ").contains("fromScript=written")),"cookie"->str(cookie)))
          case "logout"=>
            require(e.getRequestMethod=="POST","POST required");s.fixtureLogin=None
            e.getResponseHeaders.add("Set-Cookie","fixtureLogin=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax")
            json(e,obj("ok"->bool(true)))
          case _=>throw new IllegalArgumentException("Unknown fixture auth action")
        };true
      case "/fixture-execution-action"=>
        require(e.getRequestMethod=="POST","POST required")
        val run=Option(e.getRequestURI.getRawQuery).getOrElse("").stripPrefix("run=")
        require(run.matches("[a-f0-9]{32}")&&sessions.containsKey(run),"Unknown fixture run")
        val count=writes.computeIfAbsent(run,_=>new AtomicInteger()).incrementAndGet()
        json(e,obj("writes"->num(count)));true
      case _=>false
    }
  }
}

object ExecutionGateway {
  /** A `target=` parameter's value: percent-encoded as `encodeURIComponent` does (a space `%20`, never `+`), so it reads back the same through a front
    * door that decodes the query and writes it again, `%2B` coming back as `+` (an address with `scope=email+openid` arrived as `email openid` and
    * its navigation failed "Illegal character in query"). */
  def targetParam(value:String):String=java.net.URLEncoder.encode(value,java.nio.charset.StandardCharsets.UTF_8).replace("+","%20")
  /** A `target=` parameter read back: percent escapes only, a `+` kept as a `+` (`targetParam` and the bridge's `encodeURIComponent` never write a
    * space as `+`). */
  def targetOf(raw:String):String=java.net.URLDecoder.decode(raw.replace("+","%2B"),java.nio.charset.StandardCharsets.UTF_8)
  /** An origin as a browser's `URL.origin` spells it: lower-case scheme and host, the default port left out. */
  def originOf(u:URI):String={
    val scheme=u.getScheme.toLowerCase(java.util.Locale.ROOT)
    require(Set("http","https")(scheme)&&u.getHost!=null&&u.getUserInfo==null,"HTTP(S) origin required")
    scheme+"://"+u.getHost.toLowerCase(java.util.Locale.ROOT)+Option(u.getPort).filter(p=>p != -1&&p != (if(scheme=="https")443 else 80)).fold("")(p=>s":$p")
  }
  /** A session's key for an upstream origin: the first 12 hex digits of SHA-256(session + "\n" + origin), which the bridge computes
    * alike. Not a secret: every key of a session is in each of its documents already; registration is still the gateway's. */
  def originKey(session:String,origin:String):String=
    java.security.MessageDigest.getInstance("SHA-256").digest((session+"\n"+origin).getBytes(UTF_8)).take(6).map(b=>f"${b&0xff}%02x").mkString
}
