package spec

import fabric.*
import fabric.io.JsonFormatter
import okhttp3.mockwebserver.{Dispatcher,MockResponse,MockWebServer,RecordedRequest}
import robobrowser.{BrowserHost,BrowserNetworkPolicy}
import robobrowser.mirror.ExecutionServer
import java.nio.file.{Files,Path}

/** A consent page shaped like an OAuth provider's (a command-line sign-in's "Allow"), whose answer goes back to a listener on another origin (the command's
  * loopback `redirect_uri`) in every way a provider sends it there: a form POST answered 302, a form POST answered by a page with a `<meta http-equiv=refresh>`
  * or a `Refresh` header, a script's fetch then `location.href=`, `location.replace`, a script-built form submitted, a form whose submit names `_self`.
  * Each must land on the listener's own mapped site with its code. */
object ExecutionConsentRedirectAcceptance {
  def main(args:Array[String]):Unit={
    val accounts=new MockWebServer();accounts.start(java.net.InetAddress.getByName("127.0.0.1"),0)
    val listener=new MockWebServer();listener.start(java.net.InetAddress.getByName("127.0.0.1"),0)
    val base="http://127.0.0.1:"+accounts.getPort
    val callback="http://localhost:"+listener.getPort
    // a second listener the page has never named (its origin unregistered, so the refresh goes through the gateway's navigate), answered in Google's
    // shape: an escaped code and a `+` in the scope, which a front door that decodes and writes the query again keeps only if `+` is never a space
    val fresh=new MockWebServer();fresh.start(java.net.InetAddress.getByName("127.0.0.1"),0)
    def backFresh(code:String)=s"http://localhost:${fresh.getPort}/?state=st&code=4%2F0A$code&scope=email+openid"
    val got=new java.util.concurrent.CopyOnWriteArrayList[String]()
    def q(s:String)=JsonFormatter.Compact(str(s))
    def back(code:String)=s"$callback/?state=st&code=$code&scope=email"
    accounts.setDispatcher(new Dispatcher {override def dispatch(r:RecordedRequest):MockResponse={
      val path=r.getPath
      val html=new MockResponse().setHeader("Content-Type","text/html; charset=utf-8")
      if(r.getMethod=="POST"&&path.startsWith("/approval/302"))new MockResponse().setResponseCode(302).setHeader("Location",back("c302"))
      else if(r.getMethod=="POST"&&path.startsWith("/approval/meta"))html.setBody(s"""<!doctype html><title>Redirecting</title><meta http-equiv="refresh" content="0;url=${back("cmeta").replace("&","&amp;")}">Redirecting…""")
      else if(r.getMethod=="POST"&&path.startsWith("/approval/google"))html.setBody(s"""<!doctype html><title>Redirecting</title><meta http-equiv="refresh" content="0;url=${backFresh("cgoogle").replace("&","&amp;")}">Redirecting…""")
      else if(r.getMethod=="POST"&&path.startsWith("/approval/header"))html.setHeader("Refresh","0; url="+back("cheader")).setBody("<!doctype html><title>Redirecting</title>Redirecting…")
      else if(r.getMethod=="POST"&&path.startsWith("/approval/script"))html.setBody(s"""<!doctype html><title>Redirecting</title><script>location.replace(${q(back("cscript"))})</script>""")
      else if(r.getMethod=="POST"&&path.startsWith("/approval/json"))new MockResponse().setHeader("Content-Type","application/json").setBody(JsonFormatter.Compact(obj("redirect"->str(back("cxhr")))))
      else html.setBody(s"""<!doctype html><title>Consent</title>
        |<form id="f302" method="post" action="/approval/302"><input type="hidden" name="approve" value="1"><button id="allow302">Allow</button></form>
        |<form id="fmeta" method="post" action="/approval/meta"><button id="allowMeta">Allow</button></form>
        |<form id="fgoogle" method="post" action="/approval/google"><button id="allowGoogle">Allow</button></form>
        |<form id="fheader" method="post" action="/approval/header"><button id="allowHeader">Allow</button></form>
        |<form id="fscript" method="post" action="/approval/script"><button id="allowScript">Allow</button></form>
        |<form id="fself" method="post" action="/approval/302" target="_self"><button id="allowSelf">Allow</button></form>
        |<button id="allowXhr" onclick="fetch('/approval/json',{method:'POST',body:'a=1'}).then(r=>r.json()).then(j=>{location.href=j.redirect})">Allow</button>
        |<button id="allowBuilt" onclick="const f=document.createElement('form');f.method='post';f.action='$base/approval/302';document.body.appendChild(f);f.submit()">Allow</button>
        |<button id="allowAssign" onclick="window.location='${back("cassign")}'">Allow</button>
        |""".stripMargin)
    }})
    val listening=new Dispatcher {override def dispatch(r:RecordedRequest):MockResponse={
      val code=Option(r.getRequestUrl.queryParameter("code")).getOrElse("").stripPrefix("4/0A")
      if(code.nonEmpty&&Option(r.getRequestUrl.queryParameter("scope")).forall(s=>s=="email openid"||s=="email"))got.add(code)
      new MockResponse().setHeader("Content-Type","text/html").setBody(s"<title>Listener $code</title>Signed in.")
    }}
    listener.setDispatcher(listening);fresh.setDispatcher(listening)
    val host=BrowserHost.start().sync();val front=BrowserHost.start().sync()
    val server=new ExecutionServer(0,networkPolicy=BrowserNetworkPolicy(allowedHosts=List("127.0.0.1","localhost"),allowedPorts=List(accounts.getPort,listener.getPort,fresh.getPort),allowPrivateNetworks=true))
    val out=Path.of("target/execution-consent");Files.createDirectories(out);val checks=scala.collection.mutable.ListBuffer.empty[String]
    def check(name:String)(test: => Boolean):Unit={require(test,name);checks+=name;println("PASS "+name)}
    def waited(test: => Boolean,seconds:Int=20):Boolean={val end=System.nanoTime()+seconds*1000000000L;var ok=false;while(!ok&&System.nanoTime()<end){ok=scala.util.Try(test).getOrElse(false);if(!ok)Thread.sleep(100)};ok}
    def until(name:String)(test: => Boolean):Unit=check(name)(waited(test))
    val failures=scala.collection.mutable.ListBuffer.empty[String]
    def soft(name:String)(test: => Boolean):Unit=if(waited(test,10)){checks+=name;println("PASS "+name)}else{failures+=name;println("FAIL "+name)}
    def report(status:String,error:Option[String]=None):Unit=Files.writeString(out.resolve("result.json"),JsonFormatter.Default(obj("status"->str(status),"checks"->arr(checks.toList.map(str)*),"error"->error.map(str).getOrElse(Null))))
    try {
      server.start();val page=front.open(server.address+"/execution#"+server.token).sync()
      def js(code:String)=page.evaluate(code).sync()
      def local(code:String)=js("local('eval',{code:"+q(code)+"})")
      until("Consent shell ready")(js("typeof api==='function'").asBoolean)
      val variants=List("allow302"->"c302","allowMeta"->"cmeta","allowGoogle"->"cgoogle","allowHeader"->"cheader","allowScript"->"cscript","allowSelf"->"c302","allowXhr"->"cxhr","allowBuilt"->"c302","allowAssign"->"cassign")
      js("open("+q(base+"/consent")+")")
      for((button,code)<-variants){
        until(s"Consent page ready for $button")(js("agentEpoch!==null").asBoolean&&local("document.title==='Consent'").asBoolean)
        val before=got.size()
        // the agent's click: the button's own handler and its form's submission, as a press makes them
        js(s"agentCommand({op:'click',selector:'#$button'})")
        soft(s"$button: the answer reaches the listener with its code ($code)")(got.size()>before&&got.get(got.size()-1)==code)
        soft(s"$button: the frame shows the listener's page on its own mapped site")(js("agentEpoch!==null").asBoolean&&local(s"document.title==='Listener $code'").asBoolean)
        if(failures.nonEmpty&&failures.last.startsWith(button))println(s"  $button: frame ${scala.util.Try(js("frame.src").asString)} · page ${scala.util.Try(local("location.href+' | '+document.title").asString)} · listener got ${got}")
        js("open("+q(base+"/consent")+")")
      }
      require(failures.isEmpty,"Failed: "+failures.mkString("; "))
      js("close()");report("passed")
    }catch{case e:Throwable=>report("failed",Some(e.toString));throw e}
    finally{server.stop();front.stop().sync();host.stop().sync();accounts.shutdown();listener.shutdown();fresh.shutdown()}
  }
}
