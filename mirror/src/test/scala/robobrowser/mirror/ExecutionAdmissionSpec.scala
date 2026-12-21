package robobrowser.mirror

import com.sun.net.httpserver.HttpServer
import fabric.*
import fabric.io.JsonParser
import org.scalatest.funsuite.AnyFunSuite

import java.net.{InetSocketAddress, URI}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{ConcurrentLinkedQueue, Executors}
import scala.jdk.CollectionConverters.*

/** R6: the gateway's per-request admission. Every request to a site origin is put to the application's hook first; an anonymous one is served
  * credential-less and reaches nothing of the profile; a refused one fetches nothing. */
class ExecutionAdmissionSpec extends AnyFunSuite {
  test("credentialed, anonymous and refused requests to a site origin") {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val workers = Executors.newVirtualThreadPerTaskExecutor(); server.setExecutor(workers)
    val backend = s"http://127.0.0.1:${server.getAddress.getPort}"
    val origins = ExecutionOrigins(ExecutionOriginAdapter.singleLabel("browse.example.com"), "https://shell.example.com")
    // what the site was asked: path, the Cookie and Authorization it got
    val upstream = new ConcurrentLinkedQueue[(String, String, String)]()
    val asked = new ConcurrentLinkedQueue[ExecutionRequest]()
    // the application's decision, carried by the transport as an attribute of the exchange (as an application's tunnel would)
    val gateway = new ExecutionGateway(backend, executionOrigins = Some(origins), admission = Some { r =>
      asked.add(r)
      Option(r.exchange.getAttribute("decision")).map(_.toString) match {
        case Some("credentialed") => ExecutionAdmission.Credentialed
        case Some("anonymous")    => ExecutionAdmission.Anonymous
        case Some("boom")         => throw new IllegalStateException("the hook failed")
        case _                    => ExecutionAdmission.Refused(401, "No admission.")
      }
    })
    val client = new okhttp3.OkHttpClient.Builder().followRedirects(false).build()
    server.createContext("/", e => try {
      if (e.getRequestHeaders.getFirst("Host") == URI.create(backend).getRawAuthority) {
        val path = e.getRequestURI.getRawPath
        upstream.add((path, Option(e.getRequestHeaders.getFirst("Cookie")).getOrElse(""), Option(e.getRequestHeaders.getFirst("Authorization")).getOrElse("")))
        val (kind, body) = path match {
          case "/login"     => e.getResponseHeaders.add("Set-Cookie", "session=secret; Path=/; HttpOnly"); ("text/plain", "ok")
          case "/again"     => e.getResponseHeaders.add("Set-Cookie", "other=set-anonymously; Path=/"); ("text/plain", "again")
          case "/style.css" => ("text/css", "body{background:url(/bg.png)}")
          case "/font.woff" => ("font/woff2", "FONT")
          case _            => ("text/html", "<html><head></head><body><script>1</script><img src='/x.png'></body></html>")
        }
        val bytes = body.getBytes(UTF_8)
        e.getResponseHeaders.set("Content-Type", kind); e.sendResponseHeaders(200, bytes.length); e.getResponseBody.write(bytes)
      } else {
        // the tunnel's decision, from a header only this test sets (an application sets it from its own admission, never from the browser)
        Option(e.getRequestHeaders.getFirst("X-Test-Decision")).foreach(d => e.setAttribute("decision", d))
        if (!gateway.route(e)) e.sendResponseHeaders(404, -1)
      }
    } finally e.close())
    server.start()
    def request(origin: String, path: String, decision: Option[String], extra: Map[String, String] = Map.empty, body: Option[String] = None): (Int, String, Map[String, String]) = {
      val b = new okhttp3.Request.Builder().url(backend + path).header("Host", URI.create(origin).getRawAuthority)
      decision.foreach(b.header("X-Test-Decision", _))
      extra.foreach((k, v) => b.header(k, v))
      body.foreach(v => b.post(okhttp3.RequestBody.create(v, okhttp3.MediaType.get("text/plain"))))
      val r = client.newCall(b.build()).execute()
      try (r.code(), r.body().string(), r.headers().toMultimap.asScala.toMap.map((k, v) => k.toLowerCase -> v.asScala.mkString(", "))) finally r.close()
    }
    try {
      val opened = gateway.command(obj("op" -> str("open"), "url" -> str(backend + "/fixture-execution?test=1")))
      val id = opened("id").asString
      val origin = URI.create(opened("local").asString).resolve("/").toString.stripSuffix("/")
      val subresource = Map("Sec-Fetch-Mode" -> "no-cors", "Sec-Fetch-Dest" -> "image", "Sec-Fetch-Site" -> "same-origin")
      val cors = Map("Sec-Fetch-Mode" -> "cors", "Sec-Fetch-Dest" -> "empty", "Sec-Fetch-Site" -> "same-site")
      val navigate = Map("Sec-Fetch-Mode" -> "navigate", "Sec-Fetch-Dest" -> "iframe", "Sec-Fetch-Site" -> "same-site")

      // refused: nothing reaches the site, the hook's status and words answer
      upstream.clear()
      val refused = request(origin, "/login", None, subresource)
      assert(refused._1 == 401 && refused._2 == "No admission.")
      assert(request(origin, "/login", Some("boom"), subresource)._1 == 403)
      assert(upstream.isEmpty)
      // the hook sees the session, origin key and the request as the browser made it, before the session is even looked up
      val seen = asked.asScala.last
      assert(seen.session == id && seen.method == "GET" && seen.path == "/login" && seen.fetchMode.contains("no-cors"))
      asked.clear()
      assert(request(origin.replace(id, "c" * 32), "/", None, subresource)._1 == 401)
      assert(asked.asScala.exists(_.session == "c" * 32))

      // credentialed: the site's cookie is kept in the profile and sent back, Authorization forwarded for the session's own pages
      assert(request(origin, "/login", Some("credentialed"), subresource)._1 == 200)
      upstream.clear()
      assert(request(origin, "/me", Some("credentialed"), cors ++ Map("Origin" -> origin, "Authorization" -> "Bearer site"))._1 == 200)
      assert(upstream.asScala.exists(u => u._1 == "/me" && u._2.contains("session=secret") && u._3 == "Bearer site"))
      // a document, credentialed: rewritten with the session's configuration
      val page = request(origin, "/page", Some("credentialed"), navigate)
      assert(page._1 == 200 && page._2.contains("rb-storage-document") && !page._3("content-security-policy").contains("sandbox"))
      assert(request(origin, "/__rb_execution/cookies", Some("credentialed"), cors ++ Map("Origin" -> origin), Some("{\"path\":\"/\"}"))._1 == 200)

      // anonymous: asked of the site with no cookie and no Authorization, whatever mode the bridge named, and nothing it sets is kept
      upstream.clear()
      assert(request(origin, "/me", Some("anonymous"), cors ++ Map("Origin" -> origin, "Authorization" -> "Bearer site"))._1 == 200)
      assert(request(origin, "/__rb_execution/fetch/include?target=" + java.net.URLEncoder.encode("/me", UTF_8), Some("anonymous"), cors ++ Map("Origin" -> origin))._1 == 200)
      assert(request(origin, "/again", Some("anonymous"), cors)._1 == 200)
      assert(upstream.asScala.toList.map(_._1) == List("/me", "/me", "/again"))
      assert(upstream.asScala.forall(u => u._2.isEmpty && u._3.isEmpty), upstream.asScala.toList)
      upstream.clear()
      assert(request(origin, "/me", Some("credentialed"), cors ++ Map("Origin" -> origin))._1 == 200)
      assert(upstream.asScala.head._2.contains("session=secret") && !upstream.asScala.head._2.contains("set-anonymously"))
      // a font and a stylesheet anonymously: served (CSS rewritten to the session's origins, as a crossorigin="anonymous" stylesheet needs)
      assert(request(origin, "/font.woff", Some("anonymous"), cors ++ Map("Sec-Fetch-Dest" -> "font"))._2 == "FONT")
      val css = request(origin, "/style.css", Some("anonymous"), cors ++ Map("Sec-Fetch-Dest" -> "style"))
      assert(css._1 == 200 && css._2.contains(s"-$id.browse.example.com/bg.png"))
      // an HTML answer, fetched or navigated to (a new window, a download holding no partitioned cookie), is the site's own: asked with no cookie,
      // unrewritten (no origins, no cookie copy, no bridge) and sandboxed, so it shows signed out and inert
      upstream.clear()
      for (headers <- List(cors, navigate, Map("Accept" -> "text/html"))) {
        val page = request(origin, "/page", Some("anonymous"), headers)
        assert(page._1 == 200 && !page._2.contains("rb-storage-document") && !page._2.contains("__rb_execution") && page._3("content-security-policy").endsWith("; sandbox"), headers)
      }
      assert(upstream.asScala.forall(u => u._1 == "/page" && u._2.isEmpty))
      // a download navigated to anonymously goes through, as the site gives it to anyone
      assert(request(origin, "/font.woff", Some("anonymous"), navigate)._2 == "FONT")
      // nothing of the profile: cookies, storage, sockets, origin lookups and registrations, navigation, recovered media
      for (p <- List("/__rb_execution/cookies", "/__rb_execution/storage", "/__rb_execution/socket", "/__rb_execution/origin", "/__rb_execution/maps",
                     "/__rb_execution/map", "/__rb_execution/recover", "/__rb_execution/media/x.mp4"))
        assert(request(origin, p, Some("anonymous"), cors ++ Map("Origin" -> origin), Some("{\"op\":\"read\",\"path\":\"/\"}"))._1 == 403, p)
      assert(request(origin, "/__rb_execution/navigate?target=" + java.net.URLEncoder.encode("https://example.org/", UTF_8), Some("anonymous"), cors)._1 == 403)
      // the bridge's static scripts are not the profile's
      assert(request(origin, "/__rb_execution/bridge.js", Some("anonymous"), subresource ++ Map("Sec-Fetch-Dest" -> "script"))._1 == 200)
      assert(ExecutionAdmission.anonymousRoute("/__rb_execution/storage.js") && !ExecutionAdmission.anonymousRoute("/__rb_execution/storage"))

      // the shell's (controller's) own routes are not a site origin's: never put to the hook
      asked.clear()
      assert(request(origins.parent, "/execution.js", None, Map.empty)._1 == 200)
      assert(asked.isEmpty)
      // a gateway with no hook serves as before (the application admits at its own boundary)
      val open = new ExecutionGateway(backend, executionOrigins = Some(origins))
      try assert(open.command(obj("op" -> str("open"), "url" -> str(backend + "/fixture-execution?test=2")))("id").asString.length == 32) finally open.stop()
    } finally { gateway.stop(); server.stop(0); workers.shutdownNow(); client.dispatcher().executorService().shutdown(); client.connectionPool().evictAll() }
  }
}
