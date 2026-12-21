package spec

import fabric.*
import fabric.io.JsonFormatter
import okhttp3.mockwebserver.{Dispatcher,MockResponse,MockWebServer,RecordedRequest}
import robobrowser.{BrowserHost,BrowserNetworkPolicy}
import robobrowser.mirror.ExecutionServer
import java.nio.file.{Files,Path}

/** New windows and downloads handed to the embedding shell (2.5.6, mirror/README.md "New windows and downloads handed to the shell"): once the shell asks
  * (`openPolicy`), a `target=_blank` or named link (pressed by a real mouse, by script, by a middle click), `window.open` (an address, opened blank and then
  * navigated, `noopener`), a GET form with a target, a same-origin `download` link (in the document or never attached to it) and a frame's new window are
  * each sent to the shell as `{event:'open'}` with the page's original address and its mapped one, and the browser opens nothing; a link to the same
  * context, a cross-origin `download` link and everything with the policy off are the browser's as before. */
object ExecutionDelegateAcceptance {
  def main(args:Array[String]):Unit={
    val site=new MockWebServer();site.start(java.net.InetAddress.getByName("127.0.0.1"),0)
    val other=new MockWebServer();other.start(java.net.InetAddress.getByName("127.0.0.1"),0)
    val base="http://127.0.0.1:"+site.getPort;val elsewhere="http://127.0.0.1:"+other.getPort
    val page=s"""<!doctype html><title>Opener</title><body>
      |<a id="blank" href="/signed" target="_blank">New window</a>
      |<a id="named" href="/named?x=1" target="results">Named window</a>
      |<a id="plain" href="/plain">Same context</a>
      |<a id="dl" href="/files/report.bin" download>Download</a>
      |<a id="xdl" href="$elsewhere/x.bin" download>Cross-origin download</a>
      |<button id="winopen" onclick="window.opened=window.open('/opened?a=b')">window.open</button>
      |<button id="winblank" onclick="const w=window.open('');w.location='/later';window.blankHandle=w">blank then navigated</button>
      |<button id="noopener" onclick="window.noopenerResult=window.open('/np','_blank','noopener')">noopener</button>
      |<button id="detached" onclick="const a=document.createElement('a');a.href='/files/detached.bin';a.download='d.bin';a.click()">detached download</button>
      |<form id="f" method="get" action="/search" target="_blank"><input name="q" value="hello world"><button id="go">Search</button></form>
      |<iframe id="inner" name="inner" src="/inner" style="width:300px;height:80px"></iframe>
      |</body>""".stripMargin
    site.setDispatcher(new Dispatcher {override def dispatch(r:RecordedRequest):MockResponse=r.getPath match {
      case "/" => new MockResponse().setHeader("Content-Type","text/html").setBody(page)
      case "/inner" => new MockResponse().setHeader("Content-Type","text/html").setBody("""<!doctype html><title>Inner</title><a id="innerblank" href="/fromframe" target="_blank">From the frame</a>""")
      case p => new MockResponse().setHeader("Content-Type","text/html").setBody(s"<!doctype html><title>Page $p</title>")
    }})
    other.setDispatcher(new Dispatcher {override def dispatch(r:RecordedRequest)=new MockResponse().setHeader("Content-Type","text/html").setBody("<!doctype html><title>Other</title>")})
    val front=BrowserHost.start().sync()
    val server=new ExecutionServer(0,networkPolicy=BrowserNetworkPolicy(allowedHosts=List("127.0.0.1"),allowedPorts=List(site.getPort,other.getPort),allowPrivateNetworks=true))
    val out=Path.of("target/execution-delegate");Files.createDirectories(out);val checks=scala.collection.mutable.ListBuffer.empty[String]
    def check(name:String)(test: => Boolean):Unit={require(test,name);checks+=name;println("PASS "+name)}
    def until(name:String)(test: => Boolean):Unit={val end=System.nanoTime()+20000000000L;var ok=false;while(!ok&&System.nanoTime()<end){ok=scala.util.Try(test).getOrElse(false);if(!ok)Thread.sleep(100)};check(name)(ok)}
    def report(status:String,error:Option[String]=None):Unit=Files.writeString(out.resolve("result.json"),JsonFormatter.Default(obj("status"->str(status),"checks"->arr(checks.toList.map(str)*),"error"->error.map(str).getOrElse(Null))))
    def q(s:String)=JsonFormatter.Compact(str(s))
    try {
      server.start();val main=front.open(server.address+"/execution?delegate#"+server.token).sync()
      def js(code:String)=main.evaluate(code).sync()
      def local(code:String)=js("local('eval',{code:"+q(code)+"})")
      until("Shell ready")(js("typeof api==='function'").asBoolean)
      js("open("+q(base+"/")+")")
      until("Opener page connected")(js("agentEpoch!==null").asBoolean&&local("!!document.querySelector('#blank')").asBoolean)
      val id=js("session.id").asString
      val tabs=front.tabs.sync().map(_.id).toSet
      def opens:Vector[Json]=js("opens").asVector
      def last:Json=opens.last
      def mappedOf(j:Json,path:String):Boolean={val u=java.net.URI.create(j("local").asString);u.getHost.endsWith("."+id+".localhost")&&u.getRawPath+Option(u.getRawQuery).fold("")("?"+_)==path}
      def press(selector:String,button:String="left"):Unit={
        val frame=js("frame.getBoundingClientRect().toJSON()");val r=local(s"document.querySelector(${q(selector)}).getBoundingClientRect().toJSON()")
        val x=frame("x").asDouble+r("x").asDouble+4;val y=frame("y").asDouble+r("y").asDouble+4
        for(kind<-List("mousePressed","mouseReleased"))main.send("Input.dispatchMouseEvent",obj("type"->str(kind),"button"->str(button),"clickCount"->num(1),"x"->num(x),"y"->num(y))).sync()
      }

      press("#blank")
      until("A target=_blank link pressed by the mouse is handed to the shell")(opens.size==1&&last("kind").asString=="window"&&last("url").asString==base+"/signed"&&mappedOf(last,"/signed"))
      check("…with the page asking named by its mapped address")(java.net.URI.create(last("from").asString).getHost.endsWith("."+id+".localhost"))
      local("document.querySelector('#named').click();true")
      until("A named target clicked by script is a window too")(opens.size==2&&last("kind").asString=="window"&&last("url").asString==base+"/named?x=1")
      local("document.querySelector('#dl').click();true")
      until("A same-origin download link is a download")(opens.size==3&&last("kind").asString=="download"&&last("url").asString==base+"/files/report.bin"&&mappedOf(last,"/files/report.bin"))
      local("document.querySelector('#winopen').click();true")
      until("window.open of an address is a window")(opens.size==4&&last("url").asString==base+"/opened?a=b")
      check("…answering a stand-in, never the opener's own window")(local("!!window.opened&&window.opened!==window&&window.opened.closed===false").asBoolean)
      local("document.querySelector('#winblank').click();true")
      until("A window opened blank and then navigated is handed over at its address")(opens.size==5&&last("url").asString==base+"/later")
      local("document.querySelector('#noopener').click();true")
      until("window.open with noopener is handed over and answers null")(opens.size==6&&last("url").asString==base+"/np"&&local("window.noopenerResult===null").asBoolean)
      local("document.querySelector('#detached').click();true")
      until("A download link never in the document is a download (the Navigation API)")(opens.size==7&&last("kind").asString=="download"&&last("url").asString==base+"/files/detached.bin")
      local("document.querySelector('#go').click();true")
      until("A GET form with a target is a window at its answer's address")(opens.size==8&&last("url").asString==base+"/search?q=hello+world")
      press("#plain","middle")
      until("A middle click on a plain link is a window")(opens.size==9&&last("url").asString==base+"/plain")
      until("The frame's bridge connected")(js("agentCommand({op:'frames'}).then(f=>f.length===1&&f[0].connected)").asBoolean)
      js("agentCommand({op:'frames'}).then(f=>window.frameHandle=f[0])")
      js("agentCommand({op:'frameCommand',frameId:frameHandle.id,frameEpoch:frameHandle.epoch,command:{op:'click',selector:'#innerblank'}})")
      until("A frame's new window goes up to the shell")(opens.size==10&&last("url").asString==base+"/fromframe")
      check("The browser opened no window for any of them")(front.tabs.sync().map(_.id).toSet==tabs)
      check("The page stayed where it was")(local("document.title").asString=="Opener")

      // with the policy off, everything is the browser's again
      js("port.postMessage({op:'openPolicy',delegate:false});true");Thread.sleep(300)
      local("document.querySelector('#blank').click();true")
      until("With the policy off a target=_blank link opens a window of the browser's")(front.tabs.sync().exists(t=> !tabs(t.id)))
      check("…and is not handed over")(opens.size==10)
      front.tabs.sync().filterNot(t=>tabs(t.id)).foreach(t=>scala.util.Try(t.close().sync()))
      js("port.postMessage({op:'openPolicy',delegate:true});true");Thread.sleep(300)

      local("document.querySelector('#xdl').click();true")
      Thread.sleep(800)
      check("A cross-origin download link is not a download here (the browser navigates instead)")(opens.size==10)
      until("…the frame went to it as the browser would")(js("session.url").asString.startsWith(elsewhere))
      js("open("+q(base+"/")+")")
      until("Opener page again")(local("document.title").asString=="Opener")
      local("document.querySelector('#plain').click();true")
      until("A plain link is followed in place")(local("document.title").asString=="Page /plain")
      check("…and not handed over")(opens.size==10)
      check("No page errors")(js("local('state')")("metrics")("errors").asVector.isEmpty)
      js("close()");report("passed")
    }catch{case e:Throwable=>report("failed",Some(e.toString));throw e}
    finally{server.stop();front.stop().sync();site.shutdown();other.shutdown()}
  }
}
