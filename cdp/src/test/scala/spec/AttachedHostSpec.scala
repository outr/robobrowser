package spec

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import robobrowser.{Browser, BrowserConfig, BrowserHost, BrowserLauncher, BrowserTransport}

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket}
import java.nio.file.Files
import java.util.concurrent.{CompletionStage, TimeUnit}

/** A host attached to a Chrome somebody else started (`BrowserHost.attach`: a remote browser in a container, reached over a socket of the caller's):
  * its pages listed with nothing attached, one of them read, navigated and pressed through a session of its own, and the browser still running, its page
  * as it was left, once the host has let go. */
class AttachedHostSpec extends AnyWordSpec with Matchers {
  private def get(port: Int, path: String): String = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path")).build(),
    HttpResponse.BodyHandlers.ofString()).body()

  private def connect(port: Int)(text: String => Unit, closed: () => Unit): BrowserTransport = {
    val at = "\"webSocketDebuggerUrl\":\\s*\"([^\"]+)\"".r.findFirstMatchIn(get(port, "/json/version")).get.group(1)
    val listener = new WebSocket.Listener {
      private val whole = new StringBuilder
      override def onOpen(ws: WebSocket): Unit = ws.request(1)
      override def onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] = {
        whole.append(data); if (last) { val m = whole.toString; whole.clear(); text(m) }
        ws.request(1); null
      }
      override def onClose(ws: WebSocket, code: Int, reason: String): CompletionStage[?] = { closed(); null }
    }
    val ws = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI.create(at), listener).get(10, TimeUnit.SECONDS)
    new BrowserTransport {
      def send(m: String): Unit = { ws.sendText(m, true).get(10, TimeUnit.SECONDS); () }
      def close(): Unit = ws.abort()
    }
  }

  "BrowserHost.attach" should {
    "drive a page of a running browser and leave the browser running" in {
      val config = BrowserConfig(userDataDir = Files.createTempDirectory("robobrowser-attached-").toFile, noSandbox = true, disableDevSHMUsage = true, disableGPU = true)
      val (browser, process) = BrowserLauncher.launchBound(Browser.auto(), Browser.auto().resolvePort(), config).sync()
      try {
        val host = BrowserHost.attach(connect(browser.port)).sync()
        host.ownsBrowser shouldBe false
        val page = host.pages.sync().head
        val tab = host.attachTab(page.id).sync()
        tab.navigate("data:text/html,<title>Attached</title><button onclick=\"document.title='Pressed'\">Go</button>").sync()
        Thread.sleep(500)
        tab.evaluate("document.title").sync().asString shouldBe "Attached"
        tab.evaluate("document.querySelector('button').click()").sync()
        tab.release().sync()
        host.stop().sync()
        host.isAlive shouldBe false
        process.isAlive() shouldBe true
        // a second host finds the page as the first left it
        val again = BrowserHost.attach(connect(browser.port)).sync()
        again.pages.sync().find(_.id == page.id).map(_.title) shouldBe Some("Pressed")
        again.stop().sync()
        process.isAlive() shouldBe true
      } finally process.destroy()
    }
  }
}
