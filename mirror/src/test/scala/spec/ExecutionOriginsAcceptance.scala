package spec

import com.sun.net.httpserver.{HttpServer,HttpsServer,HttpsConfigurator}
import fabric.*
import fabric.io.{JsonFormatter,JsonParser}
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import javax.net.ssl.{SSLContext,KeyManagerFactory}
import robobrowser.{BrowserHost,BrowserConfig}
import robobrowser.mirror.{ExecutionGateway,ExecutionOrigins,ExecutionOriginAdapter}
import scala.sys.process.*

/** Isolated TLS and DNS fixture; certificate bypass is confined to this test browser. */
object ExecutionOriginsAcceptance {
  def main(args:Array[String]):Unit={
    val dir=Files.createTempDirectory("rb-origin-tls-")
    val store=dir.resolve("test.p12")
    require(Process(Seq("keytool","-genkeypair","-alias","test","-keyalg","RSA","-keystore",store.toString,"-storetype","PKCS12","-storepass","test-password","-keypass","test-password","-dname","CN=*.rb.test","-validity","1","-ext","SAN=dns:*.rb.test")).! == 0)
    val ks=java.security.KeyStore.getInstance("PKCS12");val in=Files.newInputStream(store)
    try ks.load(in,"test-password".toCharArray)finally in.close()
    val km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm);km.init(ks,"test-password".toCharArray)
    val ssl=SSLContext.getInstance("TLS");ssl.init(km.getKeyManagers,null,null)
    val workers=Executors.newVirtualThreadPerTaskExecutor()
    val upstream=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);upstream.setExecutor(workers)
    val address=s"http://127.0.0.1:${upstream.getAddress.getPort}"
    upstream.createContext("/",e=>try {
      val html=if(e.getRequestURI.getPath=="/child") "<html><body><button id='child-button'>Child</button></body></html>" else "<html><body><iframe src='/child'></iframe><input id='entry'><button id='increment' onclick='this.textContent=Number(this.textContent)+1'>0</button><script>window.fixtureLoaded=true</script></body></html>"
      val body=html.getBytes("UTF-8")
      e.getResponseHeaders.set("Content-Type","text/html");e.sendResponseHeaders(200,body.length);e.getResponseBody.write(body)
    }finally e.close())
    val tls=HttpsServer.create(new InetSocketAddress("127.0.0.1",0),0);tls.setHttpsConfigurator(new HttpsConfigurator(ssl));tls.setExecutor(workers)
    val parent=s"https://shell.rb.test:${tls.getAddress.getPort}"
    val origins=ExecutionOrigins(ExecutionOriginAdapter.singleLabel("rb.test","https",Some(tls.getAddress.getPort)),parent,Seq(s"https://app.rb.test:${tls.getAddress.getPort}"))
    val gateway=new ExecutionGateway(address,Some(dir.resolve("profiles")),executionOrigins=Some(origins))
    tls.createContext("/",e=>try {
      if(e.getRequestHeaders.getFirst("Host")==s"app.rb.test:${tls.getAddress.getPort}"){
        val body=s"<html><body><iframe src='$parent/execution#test'></iframe></body></html>".getBytes("UTF-8")
        e.getResponseHeaders.set("Content-Type","text/html");e.sendResponseHeaders(200,body.length);e.getResponseBody.write(body)
      }else if(!gateway.route(e)){
        require(e.getRequestURI.getPath=="/execution/api"&&e.getRequestHeaders.getFirst("Host")==java.net.URI.create(parent).getRawAuthority)
        val c=JsonParser(new String(e.getRequestBody.readAllBytes(),"UTF-8"))
        val body=JsonFormatter.Compact(obj("ok"->bool(true),"result"->gateway.command(c))).getBytes("UTF-8")
        e.getResponseHeaders.set("Content-Type","application/json");e.sendResponseHeaders(200,body.length);e.getResponseBody.write(body)
      }
    }catch{case ex:Exception=>if(e.getResponseCode<0){val body=JsonFormatter.Compact(obj("ok"->bool(false),"error"->str(ex.toString))).getBytes("UTF-8");e.sendResponseHeaders(400,body.length);e.getResponseBody.write(body)}}finally e.close())
    upstream.start();tls.start()
    val front=BrowserHost.start(BrowserConfig(ignoreCertificateErrors=true,extraArgs=List("--host-resolver-rules=MAP *.rb.test 127.0.0.1","--no-proxy-server"))).sync()
    val checks=scala.collection.mutable.ListBuffer.empty[String]
    def check(name:String)(f: => Boolean):Unit={require(f,name);checks+=name;println("PASS "+name)}
    def until(name:String)(f: => Boolean):Unit={val end=System.nanoTime()+15000000000L;var ok=false;while(!ok&&System.nanoTime()<end){ok=scala.util.Try(f).getOrElse(false);if(!ok)Thread.sleep(50)};check(name)(ok)}
    try {
      val page=front.open(parent+"/execution#test").sync()
      def js(s:String)=page.evaluate(s).sync()
      until("HTTPS shell loads")(js("typeof open==='function' && typeof agentCommand==='function'").asBoolean)
      js("open('"+address+"/fixture-execution?test=1')")
      until("Single-label HTTPS document connects")(js("agentEpoch!==null").asBoolean)
      check("Native page script executes in secure context")(js("agentCommand({op:'eval',code:'window.fixtureLoaded && isSecureContext'})").asBoolean)
      check("Agent reaches native input")(js("agentCommand({op:'type',selector:'#entry',value:'typed over TLS'}).then(()=>agentCommand({op:'eval',code:document.body ? \"document.querySelector('#entry').value\" : ''}))").asString=="typed over TLS")
      check("Mapped physical location uses configured HTTPS domain")(js("agentCommand({op:'eval',code:'location.href'})").asString.startsWith("https://"))
      check("Native event handler works")(js("agentCommand({op:'click',selector:'#increment'}).then(()=>agentCommand({op:'eval',code:\"document.querySelector('#increment').textContent\"}))").asString=="1")
      js("agentCommand({op:'eval',code:\"localStorage.setItem('r1','synced'); true\"})")
      js("local('storageFlush')")
      check("HTTPS storage checkpoint acknowledged")(js("local('storageStatus').then(s=>!s.pending)").asBoolean)
      until("Nested frame connects on the configured domain")(js("agentCommand({op:'frames'}).then(f=>f.length===1&&f[0].connected)").asBoolean)
      js("close()")
      val embedded=front.open(s"https://app.rb.test:${tls.getAddress.getPort}/").sync()
      embedded.enableFrames().sync()
      var shellFrame=""
      until("Application ancestor may embed the trusted shell"){
        shellFrame=embedded.frames.sync().find(f=>scala.util.Try(embedded.evaluateInFrame(f.id,"typeof api==='function' ? location.origin : ''").sync().asString==parent).getOrElse(false)).map(_.id).getOrElse("")
        shellFrame.nonEmpty
      }
      embedded.evaluateInFrame(shellFrame,"open('"+address+"/fixture-execution?embedded=1')").sync()
      try until("Executing page accepts the full application-shell ancestor chain")(embedded.evaluateInFrame(shellFrame,"agentEpoch!==null").sync().asBoolean)
      catch {case e:Exception=>
        println("Embedded shell state: "+embedded.evaluateInFrame(shellFrame,"({error:$('error').textContent,status:$('status').textContent,session,src:frame.src})").sync())
        for(f<-embedded.frames.sync())println("Frame: "+scala.util.Try(embedded.evaluateInFrame(f.id,"({url:location.href,text:document.body?.innerText})").sync()))
        throw e
      }
      check("Agent control works inside the application ancestor")(embedded.evaluateInFrame(shellFrame,"agentCommand({op:'read'}).then(r=>r.elements.some(e=>e.selector==='#entry'))").sync().asBoolean)
      embedded.evaluateInFrame(shellFrame,"close()").sync()
      val out=java.nio.file.Path.of("target/execution-origins");Files.createDirectories(out)
      Files.writeString(out.resolve("result.json"),JsonFormatter.Default(obj("status"->str("passed"),"checks"->arr(checks.toList.map(str)*))))
    }finally {front.stop().sync();gateway.stop();tls.stop(0);upstream.stop(0);workers.shutdownNow();val paths=Files.walk(dir);try paths.sorted(java.util.Comparator.reverseOrder()).forEach(Files.deleteIfExists(_))finally paths.close()}
  }
}
