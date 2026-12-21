package robobrowser.mirror

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.{OkHttpClient, Request, RequestBody}
import okhttp3.mockwebserver.{MockResponse, MockWebServer, SocketPolicy}
import org.scalatest.funsuite.AnyFunSuite

class ExecutionHttpSpec extends AnyFunSuite {
  for (anonymous <- List(false, true)) test(s"gateway retry preserves admission and cookies (anonymous=$anonymous)") {
    withSite { (site, _) =>
      val upstream = site.url("/").toString.stripSuffix("/")
      val admissions = new java.util.concurrent.atomic.AtomicInteger()
      val gateway = new ExecutionGateway(upstream, admission = Some { r =>
        admissions.incrementAndGet()
        if(r.exchange.getRequestHeaders.getFirst("X-Test-Anonymous") == "true") ExecutionAdmission.Anonymous else ExecutionAdmission.Credentialed
      })
      val server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0)
      val workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
      server.setExecutor(workers)
      server.createContext("/", e => try { if (!gateway.route(e)) e.sendResponseHeaders(404, -1) } finally e.close())
      server.start()
      val frontend = new OkHttpClient.Builder().retryOnConnectionFailure(false).build()
      try {
        import fabric.*
        val opened = gateway.command(obj("op" -> str("open"), "url" -> str(upstream + "/fixture-execution?test=retry")))
        val host = java.net.URI.create(opened("local").asString).getRawAuthority
        def get(asAnonymous: Boolean = false): String = {
          val response = frontend.newCall(new Request.Builder().url(s"http://127.0.0.1:${server.getAddress.getPort}/page")
            .header("Host", host).header("X-Test-Anonymous", asAnonymous.toString).build()).execute()
          try { assert(response.code() == 200); response.body().string() } finally response.close()
        }
        site.enqueue(new MockResponse().setHeader("Set-Cookie", "login=original; Path=/; HttpOnly").setBody("prime")); assert(get() == "prime")
        site.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        site.enqueue(new MockResponse().setHeader("Set-Cookie", "login=changed; Path=/; HttpOnly").setBody("page survived")); assert(get(anonymous) == "page survived")
        assert(site.getRequestCount == 3)
        assert(site.takeRequest().getSequenceNumber == 0)
        val first = site.takeRequest(); val retried = site.takeRequest()
        assert(first.getSequenceNumber == 1 && retried.getSequenceNumber == 0)
        val expected = if(anonymous) null else "login=original"
        assert(first.getHeader("Cookie") == expected && retried.getHeader("Cookie") == expected)
        assert(admissions.get() == 2) // admission happens once for each frontend request, not again on retry
        site.enqueue(new MockResponse().setBody("verify")); assert(get() == "verify")
        assert(site.takeRequest().getHeader("Cookie") == (if(anonymous) "login=original" else "login=changed"))
        assert(admissions.get() == 3)
      } finally {
        gateway.stop(); server.stop(0); workers.shutdownNow()
        frontend.connectionPool().evictAll(); frontend.dispatcher().executorService().shutdown()
      }
    }
  }
  private def withSite(run: (MockWebServer, OkHttpClient) => Unit): Unit = {
    val site = new MockWebServer(); site.start()
    val client = new OkHttpClient.Builder().retryOnConnectionFailure(false)
      .eventListenerFactory(ExecutionHttp.events).readTimeout(2, TimeUnit.SECONDS).build()
    try run(site, client) finally {
      client.connectionPool().evictAll(); client.dispatcher().executorService().shutdown(); site.shutdown()
    }
  }
  private def prime(site: MockWebServer, client: OkHttpClient): Unit = {
    site.enqueue(new MockResponse().setBody("prime"))
    val response = ExecutionHttp.execute(client, new Request.Builder().url(site.url("/prime")).build())
    try assert(response.body().string() == "prime") finally response.close()
    assert(site.takeRequest(2, TimeUnit.SECONDS).getSequenceNumber == 0)
  }
  for (method <- List("GET", "HEAD")) test(s"$method retries a reused connection once on a fresh connection") {
    withSite { (site, client) =>
      prime(site, client)
      site.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
      site.enqueue(new MockResponse().setHeader("X-Retry", "fresh").setBody("success"))
      val response = ExecutionHttp.execute(client, new Request.Builder().url(site.url("/page?raw=0,cross")).method(method, null).build())
      try { assert(response.code() == 200); assert(response.header("X-Retry") == "fresh") } finally response.close()
      val first = site.takeRequest(2, TimeUnit.SECONDS); val retry = site.takeRequest(2, TimeUnit.SECONDS)
      assert(first.getSequenceNumber == 1); assert(retry.getSequenceNumber == 0)
      assert(first.getPath == retry.getPath && retry.getMethod == method)
      assert(site.getRequestCount == 3)
    }
  }
  test("cancelling the shared dispatcher cancels the in-flight fresh retry") {
    withSite { (site, client) =>
      prime(site, client)
      site.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
      site.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
      val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
      try {
        val result = worker.submit(new java.util.concurrent.Callable[okhttp3.Response] {
          def call(): okhttp3.Response = ExecutionHttp.execute(client, new Request.Builder().url(site.url("/cancelled")).build())
        })
        assert(site.takeRequest(2, TimeUnit.SECONDS).getSequenceNumber == 1)
        assert(site.takeRequest(2, TimeUnit.SECONDS).getSequenceNumber == 0)
        client.dispatcher().cancelAll()
        val failure = intercept[java.util.concurrent.ExecutionException](result.get(2, TimeUnit.SECONDS))
        assert(failure.getCause.isInstanceOf[IOException])
        assert(client.dispatcher().runningCallsCount() == 0)
        assert(site.getRequestCount == 3)
      } finally worker.shutdownNow()
    }
  }
  test("a second connection failure is final") {
    withSite { (site, client) =>
      prime(site, client)
      for (_ <- 1 to 2) site.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
      intercept[IOException](ExecutionHttp.execute(client, new Request.Builder().url(site.url("/page")).build()))
      assert(site.getRequestCount == 3)
    }
  }
  test("a failure on a fresh connection is not called stale or retried") {
    withSite { (site, client) =>
      site.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
      intercept[IOException](ExecutionHttp.execute(client, new Request.Builder().url(site.url("/page")).build()))
      assert(site.getRequestCount == 1)
    }
  }
  test("requests with bodies are never replayed on a pooled connection") {
    withSite { (site, client) =>
      prime(site, client)
      site.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
      val request = new Request.Builder().url(site.url("/write")).post(RequestBody.create("apply once", null)).build()
      intercept[IOException](ExecutionHttp.execute(client, request))
      assert(site.getRequestCount == 2)
      assert(site.takeRequest(2, TimeUnit.SECONDS).getBody.readUtf8() == "apply once")
    }
  }
  test("bodyless non-read operations, HTTP errors and response-body failures are not retried") {
    withSite { (site, client) =>
      prime(site, client)
      site.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
      intercept[IOException](ExecutionHttp.execute(client, new Request.Builder().url(site.url("/delete")).delete().build()))
      assert(site.getRequestCount == 2)
      site.enqueue(new MockResponse().setResponseCode(503).setBody("unavailable"))
      val error = ExecutionHttp.execute(client, new Request.Builder().url(site.url("/error")).build())
      try assert(error.code() == 503) finally error.close()
      assert(site.getRequestCount == 3)
      site.enqueue(new MockResponse().setBody("a" * 4096).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
      val partial = ExecutionHttp.execute(client, new Request.Builder().url(site.url("/partial")).build())
      try intercept[IOException](partial.body().string()) finally partial.close()
      assert(site.getRequestCount == 4)
    }
  }
  test("a timeout on a pooled connection is not a stale retry") {
    withSite { (site, client) =>
      prime(site, client)
      site.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
      intercept[java.io.InterruptedIOException](ExecutionHttp.execute(client, new Request.Builder().url(site.url("/slow")).build()))
      assert(site.getRequestCount == 2)
    }
  }
}
