package robobrowser.mirror

import fabric.*
import fabric.io.{JsonFormatter,JsonParser}
import java.net.{URI,InetSocketAddress}
import com.sun.net.httpserver.HttpServer
import java.util.concurrent.Executors
import org.scalatest.funsuite.AnyFunSuite

class ExecutionOriginsSpec extends AnyFunSuite {
  private val key="a"*12
  private val session="b"*32
  test("single-label HTTPS, default ports, custom ports and strict inverse mapping") {
    val sites=ExecutionOriginAdapter.singleLabel("browse.example.com")
    val origin=s"https://$key-$session.browse.example.com"
    assert(sites.origin(key,session)==origin)
    assert(sites.identify(URI.create(origin+"/path?q=1#x")).contains(key->session))
    assert(sites.identify(URI.create(origin+":443/")).contains(key->session))
    for(bad<-Seq(origin.replace("https:","http:"),origin+":8443",origin+".evil",origin.replace("https://","https://user@"),origin.replace(key,"a"*11)))assert(sites.identify(URI.create(bad)).isEmpty,bad)
    assert(ExecutionOriginAdapter.singleLabel("browse.example.com","https",Some(8443)).origin(key,session)==origin+":8443")
    assert(ExecutionOriginAdapter.singleLabel("browse.example.com","https",Some(443)).origin(key,session)==origin)
    assert(ExecutionOriginAdapter.localhost(Some(8898)).origin(key,session)==s"http://$key.$session.localhost:8898")
  }
  test("parent and app ancestors are explicit and cannot inject CSP") {
    val origins=ExecutionOrigins(ExecutionOriginAdapter.singleLabel("browse.example.com"),"https://shell.example.com:9443",Seq("https://app.example.com"))
    assert(origins.sitePolicy(session).contains("https://shell.example.com:9443 https://app.example.com https://*.browse.example.com"))
    assert(origins.shellPolicy.contains("frame-ancestors https://app.example.com;"))
    intercept[IllegalArgumentException](origins.copy(extraFrameAncestors=Seq("https://app.example.com/path")))
    intercept[IllegalArgumentException](origins.copy(extraFrameAncestors=Seq("https://app.example.com; script-src *")))
    intercept[IllegalArgumentException](origins.copy(parent="https://shell.example.com:443"))
  }
  test("custom reversible adapters work without built-in host layouts") {
    val sites=new ExecutionOriginAdapter {
      val scheme="https";val port=None
      def host(k:String,s:String)=s"$s.$k.custom.test"
      def decode(h:String)=h.split("\\.").toList match {case s::k::"custom"::"test"::Nil=>Some(k->s);case _=>None}
      val frameSources=Seq("https://*.custom.test")
    }
    assert(sites.identify(URI.create(sites.origin(key,session))).contains(key->session))
  }
  test("persisted origin identities survive a restart and public-domain change") {
    val directory=java.nio.file.Files.createTempDirectory("rb-origin-profile-")
    val old=new ExecutionGateway("http://127.0.0.1:8898",Some(directory))
    val opened=try old.command(obj("op"->str("open"),"profile"->str("workspace"),"url"->str("https://example.com/path?q=1#x")))finally old.stop()
    val config=ExecutionOrigins(ExecutionOriginAdapter.singleLabel("browse.example.com"),"https://shell.example.com")
    val next=new ExecutionGateway("http://127.0.0.1:9000",Some(directory),executionOrigins=Some(config))
    try {
      val resumed=next.command(obj("op"->str("open"),"profile"->str("workspace")))
      assert(resumed("id")==opened("id"));assert(resumed("url")==opened("url"))
      val oldKey=URI.create(opened("local").asString).getHost.takeWhile(_!='.')
      assert(resumed("local").asString==config.sites.origin(oldKey,resumed("id").asString)+"/path?q=1#x")
    }finally {
      next.stop()
      val paths=java.nio.file.Files.walk(directory)
      try paths.sorted(java.util.Comparator.reverseOrder()).forEach(java.nio.file.Files.deleteIfExists(_))finally paths.close()
    }
  }
  test("HTTPS public origins behind HTTP transport govern routing, bridge, CSP and storage ownership") {
    val server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0)
    val workers=Executors.newVirtualThreadPerTaskExecutor();server.setExecutor(workers)
    val backend=s"http://127.0.0.1:${server.getAddress.getPort}"
    val origins=ExecutionOrigins(ExecutionOriginAdapter.singleLabel("browse.example.com"),"http://shell.example.com:443",Seq("https://app.example.com"))
    val gateway=new ExecutionGateway(backend,executionOrigins=Some(origins))
    val client=new okhttp3.OkHttpClient.Builder().build()
    server.createContext("/",e=>try {
      if(e.getRequestHeaders.getFirst("Host")==URI.create(backend).getRawAuthority){
        val body="<html><body><button>Native</button><img src='/asset.png'></body></html>".getBytes(java.nio.charset.StandardCharsets.UTF_8)
        e.getResponseHeaders.set("Content-Type","text/html");e.sendResponseHeaders(200,body.length);e.getResponseBody.write(body)
      }else if(!gateway.route(e))e.sendResponseHeaders(404,-1)
    }finally e.close())
    server.start()
    def request(origin:String,path:String="/",body:Option[String]=None,caller:Option[String]=None):(Int,String,String)={
      val b=new okhttp3.Request.Builder().url(backend+path).header("Host",URI.create(origin).getRawAuthority)
      caller.foreach(b.header("Origin",_));body.foreach(v=>b.post(okhttp3.RequestBody.create(v,okhttp3.MediaType.get("text/plain"))))
      val r=client.newCall(b.build()).execute();try(r.code(),r.body().string(),Option(r.header("Content-Security-Policy")).getOrElse(""))finally r.close()
    }
    try {
      val opened=gateway.command(obj("op"->str("open"),"url"->str(backend+"/fixture-execution?test=1")))
      val local=opened("local").asString;val origin=URI.create(local).resolve("/").toString.stripSuffix("/")
      val id=opened("id").asString
      assert(opened("parent").asString==origins.parent)
      assert(!URI.create(local).getRawAuthority.contains(":"))
      val (status,html,csp)=request(origin,"/fixture-execution?test=1")
      assert(status==200);assert(JsonParser(org.jsoup.Jsoup.parse(html).getElementById("rb-storage-document").data()).asString.contains("https://"));assert(!html.contains(".localhost"));assert(csp==origins.sitePolicy(id))
      assert(request(origins.parent)._3==origins.shellPolicy)
      assert(request("https://unknown.browse.example.com","/execution.js")._1==502)
      assert(request(origin+":8443","/execution.js")._1==502)
      val read=Some("{\"op\":\"read\"}")
      assert(request(origin,"/__rb_execution/storage",read,Some(origin))._1==200)
      assert(request(origin+":443","/__rb_execution/storage",read,Some(origin))._1==200)
      assert(request(origin,"/__rb_execution/storage",read,Some(origin.replace("https:","http:")))._1==403)
      assert(request(origin,"/__rb_execution/cookies",Some("{\"path\":\"/\"}"),Some(origin))._1==200)
      val resolved=gateway.command(obj("op"->str("resolveLocation"),"id"->str(id),"url"->str(local)))
      assert(resolved("url")==opened("url"))
      val next=gateway.command(obj("op"->str("navigate"),"id"->str(id),"url"->str("https://another.example.org/path")))("local").asString
      val nextOrigin=URI.create(next).resolve("/").toString.stripSuffix("/")
      val lookup=request(origin,"/__rb_execution/origin",Some(nextOrigin),Some(origin))
      assert(lookup._1==200&&JsonParser(lookup._2)("upstream").asString=="https://another.example.org")
      val other=gateway.command(obj("op"->str("open"),"url"->str("https://another.example.org")))
      val otherLocal=other("local").asString
      assert(JsonParser(request(origin,"/__rb_execution/origin",Some(otherLocal),Some(origin))._2)("upstream")==Null)
      intercept[IllegalArgumentException](gateway.command(obj("op"->str("resolveLocation"),"id"->str(id),"url"->str(otherLocal))))
      assert(JsonParser(request(origin,"/__rb_execution/map",Some(next),Some(origin))._2)("url").asString==next)
    }finally{gateway.stop();server.stop(0);workers.shutdownNow();client.dispatcher().executorService().shutdown();client.connectionPool().evictAll()}
  }
}
