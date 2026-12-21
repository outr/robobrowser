package spec

import fabric.*
import fabric.io.JsonFormatter
import robobrowser.BrowserHost
import robobrowser.mirror.{ExecutionGateway,ExecutionServer}
import java.net.{Socket,URI}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files,Path}

/** `document.cookie` from the page's own copy and new origins named without asking: no synchronous request on either path.
  * Seed, reads, ordered writes, a fetch's Set-Cookie, HttpOnly hidden and never replaced, path and expiry, a reload's seed, and a
  * site whose first request arrives before its asynchronous registration. */
object ExecutionCookieCopyAcceptance {
  def main(args:Array[String]):Unit={
    val front=BrowserHost.start().sync();val server=new ExecutionServer(0)
    val out=Path.of("target/execution-cookie-copy");Files.createDirectories(out)
    val checks=scala.collection.mutable.ListBuffer.empty[String]
    def check(name:String)(test: => Boolean):Unit={require(test,name);checks+=name;println("PASS "+name)}
    def until(name:String)(test: => Boolean):Unit={val end=System.nanoTime()+20000000000L;var ok=false;while(!ok&&System.nanoTime()<end){ok=scala.util.Try(test).getOrElse(false);if(!ok)Thread.sleep(50)};check(name)(ok)}
    def report(status:String,error:Option[String]=None):Unit=Files.writeString(out.resolve("result.json"),JsonFormatter.Default(obj("status"->str(status),"checks"->arr(checks.toList.map(str)*),"error"->error.map(str).getOrElse(Null))))
    def q(s:String)=JsonFormatter.Compact(str(s))
    try{
      server.start()
      val view=front.open(server.address+"/execution#"+server.token).sync()
      def js(s:String)=view.evaluate(s).sync()
      def local(s:String)=js("local('eval',{code:"+q(s)+"})")
      until("Shell ready")(js("typeof api==='function'").asBoolean)
      js("open('')")
      until("Local document attached")(js("agentEpoch!==null").asBoolean&&local("!!window.executionFixture").asBoolean)
      val id=js("session.id").asString
      val port=URI.create(server.address).getPort
      def entries(part:String):Vector[String]=local(s"performance.getEntriesByType('resource').filter(e=>e.name.includes(${q(part)})).map(e=>e.initiatorType)").asVector.map(_.asString)
      def auth(action:String,options:String="")=local("fetch('/fixture-execution-auth/"+action+"?run="+id+"'"+options+").then(r=>r.json())")
      def cookie=local("document.cookie").asString

      check("The document starts with its copy: a read makes no request")(cookie.isEmpty&&entries("/__rb_execution/cookies").isEmpty)
      check("A fetch's Set-Cookie is in the copy when the page sees the response")(local("fetch('/fixture-execution-auth/login?run="+id+"',{method:'POST',body:'copy-user'}).then(()=>document.cookie)").asString.contains("fixtureCSRF=visible"))
      check("…with no request of its own")(entries("/__rb_execution/cookies").isEmpty)
      check("HttpOnly cookies are never in the copy")(!cookie.contains("fixtureLogin")&&auth("me")("user").asString=="copy-user")
      val exchanges=entries("/__rb_execution/cookies").size
      val started=System.nanoTime()
      local("for(let i=0;i<2000;i++)document.cookie;true")
      check("2000 reads make no request")(entries("/__rb_execution/cookies").size==exchanges)
      println(s"2000 reads: ${(System.nanoTime()-started)/1000000} ms (one eval round trip included)")
      check("No synchronous cookie request was ever made")(entries("/__rb_execution/cookies").forall(_=="fetch"))

      check("A write is read back at once")(local("document.cookie='order=1; Path=/';document.cookie='order=2; Path=/';document.cookie='order=3; Path=/';document.cookie").asString.contains("order=3"))
      val seen=auth("me")("cookie").asString
      check("A fetch started after writes waits for them, applied in order")(seen.contains("order=3")&& !seen.contains("order=1")&& !seen.contains("order=2"))
      local("document.cookie='fixtureLogin=forged; Path=/';true")
      check("A script write cannot replace an HttpOnly cookie")(auth("me")("user").asString=="copy-user")
      until("The jar's answer takes back a write it refused")(!cookie.contains("fixtureLogin"))
      check("A cookie for another path is kept but not read here")(!local("document.cookie='deep=1; Path=/elsewhere';document.cookie").asString.contains("deep="))
      check("HttpOnly and Secure-on-HTTP writes are refused at once")(!local("document.cookie='h=1; HttpOnly';document.cookie='s=1; Secure';document.cookie='__Host-x=1; Path=/';document.cookie").asString.matches(".*\\b(h|s|__Host-x)=1.*"))
      check("A deletion is read at once")(!local("document.cookie='order=; Max-Age=0; Path=/';document.cookie").asString.contains("order="))
      check("The deletion reaches the jar")(!auth("me")("cookie").asString.contains("order="))
      check("A short-lived cookie is read")(local("document.cookie='brief=1; Max-Age=1';document.cookie").asString.contains("brief=1"))
      Thread.sleep(1500)
      check("It expires in the page")(!cookie.contains("brief="))
      check("It expires in the jar")(!auth("me")("cookie").asString.contains("brief="))
      local("document.cookie='seeded=yes; Path=/';true")
      check("The write is in the jar before the reload")(auth("me")("cookie").asString.contains("seeded=yes"))

      val oldEpoch=js("agentEpoch")
      view.send("Page.reload").sync()
      until("Reload attaches a new document")(js("session?.id").asString==id&&js("agentEpoch!==null").asBoolean&&js("agentEpoch")!=oldEpoch&&local("!!window.executionFixture").asBoolean)
      val reloaded=cookie
      check("The reloaded document's copy came with it")(reloaded.contains("seeded=yes")&&reloaded.contains("fixtureCSRF=visible")&& !reloaded.contains("fixtureLogin"))
      check("Reading it made no request")(entries("/__rb_execution/cookies").isEmpty)

      val expected="http://"+ExecutionGateway.originKey(id,"https://example.org")+"."+id+".localhost:"+port
      val physical=local("const a=document.createElement('a');a.href='https://example.org/rb-map?x=1';[a.getAttribute('href'),a.outerHTML]")
      check("A new origin is named by its key at once, the page still seeing its own URL")(physical.asVector(0).asString=="https://example.org/rb-map?x=1"&&physical.asVector(1).asString.contains(expected+"/rb-map?x=1"))
      check("No synchronous map request")(entries("/__rb_execution/map").forall(_=="fetch"))
      until("It is registered asynchronously")(entries("/__rb_execution/maps").nonEmpty&&entries("/__rb_execution/maps").forall(_=="fetch"))

      // A site's first request may arrive before its registration: the gateway holds it until the bridge registers the origin.
      val host=ExecutionGateway.originKey(id,"https://example.net")+"."+id+".localhost:"+port
      val pending=java.util.concurrent.CompletableFuture.supplyAsync(()=>{
        val socket=new Socket("127.0.0.1",port)
        try{
          val body=("http://"+host).getBytes(UTF_8)
          socket.getOutputStream.write((s"POST /__rb_execution/origin HTTP/1.1\r\nHost: $host\r\nOrigin: http://$host\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n").getBytes(UTF_8)++body)
          new String(socket.getInputStream.readAllBytes(),UTF_8)
        }finally socket.close()
      })
      Thread.sleep(700)
      check("The unregistered site's request waits")(!pending.isDone)
      local("const a=document.createElement('a');a.href='https://example.net/';true")
      val answer=pending.get(10,java.util.concurrent.TimeUnit.SECONDS)
      println("Held request answered: "+answer.replace("\r\n"," | "))
      check("…and is answered once the page registers its origin")(answer.startsWith("HTTP/1.1 200")&&fabric.io.JsonParser(answer.substring(answer.indexOf("\r\n\r\n")+4))("upstream").asString=="https://example.net")
      js("close()");report("passed")
    }catch{case e:Throwable=>report("failed",Some(e.toString));throw e}
    finally{server.stop();front.stop().sync()}
  }
}
