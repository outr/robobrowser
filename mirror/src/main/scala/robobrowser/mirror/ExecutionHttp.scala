package robobrowser.mirror

import java.io.{EOFException, IOException, InterruptedIOException}
import java.net.{InetSocketAddress, Proxy, SocketException}
import java.util.concurrent.TimeUnit
import okhttp3.{Call, Connection, ConnectionPool, EventListener, OkHttpClient, Request, Response}

/** A bounded retry for a stale pooled connection, before a response is returned to the gateway. */
private[mirror] object ExecutionHttp {
  private class Attempt extends EventListener {
    private var connecting = false
    var reused = false
    override def connectStart(call: Call, address: InetSocketAddress, proxy: Proxy): Unit = connecting = true
    override def connectionAcquired(call: Call, connection: Connection): Unit = reused = !connecting
  }

  val events: EventListener.Factory = call => Option(call.request().tag(classOf[Attempt])).getOrElse(EventListener.NONE)

  // ExecutionGateway forces HTTP/1.1. Revisit this classifier before enabling HTTP/2:
  // stream resets and connection-shutdown exceptions are deliberately not retried here.
  private def stale(error: IOException): Boolean = error match {
    case _: InterruptedIOException | _: javax.net.ssl.SSLException => false
    case _: EOFException => true
    case s: SocketException =>
      val message = Option(s.getMessage).getOrElse("").toLowerCase(java.util.Locale.ROOT)
      message.startsWith("connection reset") || message.startsWith("broken pipe")
    case e => e.getCause match {
      case cause: IOException if cause ne e => stale(cause)
      case _ => false
    }
  }

  def execute(client: OkHttpClient, request: Request): Response = {
    val attempt = new Attempt
    val call = client.newCall(request.newBuilder().tag(classOf[Attempt], attempt).build())
    try call.execute() catch {
      case e: IOException if request.body() == null && Set("GET", "HEAD")(request.method()) &&
        attempt.reused && stale(e) && !call.isCanceled() && !Thread.currentThread().isInterrupted =>
        // Do not evict unrelated pooled connections. This pool starts empty and retains no idle
        // connection after the response closes. The client's transport, admission headers and
        // network policy are unchanged. The second failure is final; no body is replayed.
        val fresh = client.newBuilder().connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
        fresh.newCall(request).execute()
    }
  }
}
