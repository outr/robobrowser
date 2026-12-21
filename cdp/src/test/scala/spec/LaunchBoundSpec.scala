package spec

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import robobrowser.{Browser, BrowserConfig, BrowserLauncher}

import java.net.{InetAddress, ServerSocket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.Files
import java.time.Duration

/** A debugging port chosen free and taken by another process before Chrome binds it (2026-12-17: a harness running checks side by side; nothing
  * answered `/json`): `launchBound` sees Chrome fail to bind, ends it, and launches again on another port, returning the port it really listens on. */
class LaunchBoundSpec extends AnyWordSpec with Matchers {
  private def config = BrowserConfig(userDataDir = Files.createTempDirectory("robobrowser-launch-bound-").toFile, noSandbox = true,
    disableDevSHMUsage = true, disableGPU = true)

  private def answers(port: Int): Boolean = scala.util.Try {
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    client.send(HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port/json/version")).timeout(Duration.ofSeconds(2)).build(),
      HttpResponse.BodyHandlers.ofString()).body().contains("webSocketDebuggerUrl")
  }.getOrElse(false)

  "launchBound" should {
    "launch again on another port when the one chosen was taken before Chrome bound it" in {
      val taken = new ServerSocket(0, 50, InetAddress.getLoopbackAddress)
      try {
        val (browser, process) = BrowserLauncher.launchBound(Browser.auto(), Browser.auto().copy(port = taken.getLocalPort), config).sync()
        try {
          browser.port should not be taken.getLocalPort
          answers(browser.port) shouldBe true
        } finally process.destroy()
      } finally taken.close()
    }
    "keep the port chosen when it is free, and say it once Chrome listens" in {
      val chosen = Browser.auto().resolvePort()
      val (browser, process) = BrowserLauncher.launchBound(Browser.auto(), chosen, config).sync()
      try {
        browser.port shouldBe chosen.port
        answers(browser.port) shouldBe true
      } finally process.destroy()
    }
  }
}
