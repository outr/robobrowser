package robobrowser

import java.net.{IDN, InetAddress, InetSocketAddress, ServerSocket, Socket}
import java.io.{DataInputStream, EOFException}
import java.util.concurrent.{ConcurrentHashMap, Executors, Semaphore}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import scala.jdk.CollectionConverters.*

/** Destination policy, enforced at connection time rather than by observing CDP events.
  * Empty host/port lists allow any host/port. Private addresses require an explicit opt-in.
  * Host patterns are exact names or *.domain (subdomains only); IP checks still apply. */
final case class BrowserNetworkPolicy(allowedHosts: List[String] = Nil,
                                      allowedPorts: List[Int] = Nil,
                                      allowPrivateNetworks: Boolean = false) {
  require(allowedHosts.size <= 256 && allowedPorts.size <= 256, "Network policy is too large")
  require(allowedPorts.forall(p => p > 0 && p <= 65535), "Invalid allowed port")
  private val hosts = allowedHosts.map { raw =>
    require(raw.nonEmpty && raw.length <= 253 && !raw.exists(c => c.isWhitespace || "/\\@?#".contains(c)), "Invalid allowed host")
    val value = raw.toLowerCase(java.util.Locale.ROOT).stripSuffix(".")
    require(!value.contains('*') || (value.startsWith("*.") && !value.drop(1).contains('*')), "Invalid host wildcard")
    if (value.contains(':')) value else if(value.startsWith("*.")) "*." + IDN.toASCII(value.drop(2)) else IDN.toASCII(value)
  }
  def permitsHost(host: String, port: Int): Boolean = {
    val name = host.toLowerCase(java.util.Locale.ROOT).stripSuffix(".").stripPrefix("[").stripSuffix("]")
    port > 0 && port <= 65535 && (allowedPorts.isEmpty || allowedPorts.contains(port)) &&
      (hosts.isEmpty || hosts.exists(p => if(p.startsWith("*.")) name.endsWith(p.drop(1)) else p == name))
  }
  /** Whether `address` may be reached: a public address, or any (but the unspecified and multicast ones) with `allowPrivateNetworks`. Public is what
    * IANA's special-purpose registries (IPv4 and IPv6, read 2026-12-03) mark globally reachable, less the transition ranges that embed another
    * destination (6to4, Teredo, NAT64's well-known prefix, the deprecated 6to4 relay anycast): those are refused whatever the registry says. */
  def permitsAddress(address: InetAddress): Boolean = {
    val b = address.getAddress.map(_ & 255)
    val public = if(b.length == 4) BrowserNetworkPolicy.publicV4(b) else BrowserNetworkPolicy.publicV6(b)
    !address.isAnyLocalAddress && !address.isMulticastAddress && (allowPrivateNetworks || public)
  }

  /** Why this policy refuses `host` on `port`, in words a person reads ("This browser can't reach iana.org (192.0.43.8): that address isn't
    * allowed."), or none when it does not: the host or port is outside the allowed lists, or one of the addresses the name resolves to is not
    * permitted. A name that does not resolve is not a refusal of the policy's (none). */
  def refusal(host: String, port: Int): Option[BrowserNetworkRefused] = {
    val name = host.toLowerCase(java.util.Locale.ROOT).stripSuffix(".").stripPrefix("[").stripSuffix("]")
    if(port <= 0 || port > 65535 || (allowedPorts.nonEmpty && !allowedPorts.contains(port)))
      Some(BrowserNetworkRefused(name, port, None, s"This browser can't reach $name on port $port: that port isn't allowed."))
    else if(!permitsHost(name, port))
      Some(BrowserNetworkRefused(name, port, None, s"This browser can't reach $name: that site isn't allowed."))
    else scala.util.Try(InetAddress.getAllByName(name).toList).toOption.flatMap(_.find(a => !permitsAddress(a))).map { a =>
      val shown = a.getHostAddress
      BrowserNetworkRefused(name, port, Some(a),
        if(shown == name) s"This browser can't reach $name: that address isn't allowed."
        else s"This browser can't reach $name ($shown): that address isn't allowed.")
    }
  }
  private[robobrowser] def resolve(host: String, port: Int): List[InetAddress] = {
    require(permitsHost(host, port), "Browser network destination denied")
    val addresses = InetAddress.getAllByName(host)
    require(addresses.nonEmpty && addresses.forall(permitsAddress), "Browser network address denied")
    addresses.toList // Connect only to these checked addresses; never resolve the hostname a second time.
  }
}

object BrowserNetworkPolicy {
  /** IPv4 (`b` its four bytes): not in a range IANA's IPv4 special-purpose registry marks not globally reachable. */
  private[robobrowser] def publicV4(b: Array[Int]): Boolean = !(
    b(0) == 0 ||                                                       // 0.0.0.0/8 "this network"
    b(0) == 10 ||                                                      // 10.0.0.0/8 private use
    (b(0) == 100 && b(1) >= 64 && b(1) <= 127) ||                      // 100.64.0.0/10 shared address space
    b(0) == 127 ||                                                     // 127.0.0.0/8 loopback
    (b(0) == 169 && b(1) == 254) ||                                    // 169.254.0.0/16 link local
    (b(0) == 172 && b(1) >= 16 && b(1) <= 31) ||                       // 172.16.0.0/12 private use
    (b(0) == 192 && b(1) == 0 && b(2) == 0 && b(3) != 9 && b(3) != 10) || // 192.0.0.0/24 IETF protocol assignments (its .9 and .10 anycast are global)
    (b(0) == 192 && b(1) == 0 && b(2) == 2) ||                         // 192.0.2.0/24 TEST-NET-1
    (b(0) == 192 && b(1) == 88 && b(2) == 99) ||                       // 192.88.99.0/24 6to4 relay anycast (deprecated; embeds IPv6)
    (b(0) == 192 && b(1) == 168) ||                                    // 192.168.0.0/16 private use
    (b(0) == 198 && (b(1) == 18 || b(1) == 19)) ||                     // 198.18.0.0/15 benchmarking
    (b(0) == 198 && b(1) == 51 && b(2) == 100) ||                      // 198.51.100.0/24 TEST-NET-2
    (b(0) == 203 && b(1) == 0 && b(2) == 113) ||                       // 203.0.113.0/24 TEST-NET-3
    b(0) >= 224)                                                       // 224.0.0.0/4 multicast, 240.0.0.0/4 reserved, the limited broadcast

  /** IPv6 (`b` its sixteen bytes): global unicast (2000::/3) only, less what IANA's IPv6 special-purpose registry marks not globally reachable there
    * and the transition ranges that embed another destination. */
  private[robobrowser] def publicV6(b: Array[Int]): Boolean = {
    def word(i: Int): Int = (b(2 * i) << 8) | b(2 * i + 1)
    val w = (0 until 8).map(word)
    def rest(from: Int): Boolean = (from until 8).forall(w(_) == 0)
    val ietf = w(0) == 0x2001 && w(1) < 0x200                          // 2001::/23 IETF protocol assignments, whose global parts are:
    val ietfGlobal = ietf && (
      (w(1) == 1 && w(2) == 0 && w(3) == 0 && w(4) == 0 && w(5) == 0 && w(6) == 0 && w(7) >= 1 && w(7) <= 3) || // 2001:1::1-3 anycast (PCP, TURN, DNS-SD SRP)
      w(1) == 3 ||                                                     // 2001:3::/32 AMT
      (w(1) == 4 && w(2) == 0x112) ||                                  // 2001:4:112::/48 AS112-v6
      (w(1) >= 0x20 && w(1) <= 0x3f))                                  // 2001:20::/28 ORCHIDv2, 2001:30::/28 DETs
    // Teredo (2001::/32) is inside 2001::/23 and never in ietfGlobal: it embeds an IPv4 destination
    (w(0) & 0xe000) == 0x2000 &&                                       // 2000::/3 global unicast
      (!ietf || ietfGlobal) &&
      !(w(0) == 0x2001 && w(1) == 0x0db8) &&                           // 2001:db8::/32 documentation
      w(0) != 0x2002 &&                                                // 2002::/16 6to4 (embeds IPv4)
      !(w(0) == 0x3fff && w(1) < 0x1000)                               // 3fff::/20 documentation
  }
}

/** A destination a [[BrowserNetworkPolicy]] refuses, with the words a person reads ([[BrowserNetworkPolicy.refusal]]). */
final case class BrowserNetworkRefused(host: String, port: Int, address: Option[InetAddress], words: String) extends java.io.IOException(words) {
  /** A short page saying it, for a navigation (the words escaped; it loads nothing). */
  def page: Array[Byte] = {
    val shown = words.flatMap {
      case '<' => "&lt;"; case '>' => "&gt;"; case '&' => "&amp;"; case '"' => "&quot;"; case '\'' => "&#39;"; case c => c.toString
    }
    ("<!doctype html><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"><title>Can't reach this address</title>" +
      "<body style=\"font:15px/1.5 system-ui,sans-serif;margin:3em auto;max-width:36em;padding:0 1em;color:#333\"><p>" + shown + "</p></body>")
      .getBytes(java.nio.charset.StandardCharsets.UTF_8)
  }
}

object BrowserNetworkRefused {
  /** Whether `e` is the JDK's words for a SOCKS proxy's "connection not allowed by ruleset" (reply 2): what [[BrowserNetworkProxy]] answers a
    * destination its policy refuses. */
  def bySocks(e: Throwable): Boolean = e.isInstanceOf[java.net.SocketException] && Option(e.getMessage).exists(_.contains("not allowed by ruleset"))
}

/** Bounded SOCKS5 CONNECT-only proxy. No UDP association, direct fallback, or DNS rebinding window.
  * TLS stays end-to-end between Chrome and the destination. This is not an OS process sandbox. */
final class BrowserNetworkProxy(policy: BrowserNetworkPolicy) extends AutoCloseable {
  private val server = new ServerSocket()
  server.bind(new InetSocketAddress("127.0.0.1", 0), 128)
  val port: Int = server.getLocalPort
  val accepted = new AtomicLong()
  val denied = new AtomicLong()
  private val closed = new AtomicBoolean()
  private val permits = new Semaphore(128)
  private val sockets = ConcurrentHashMap.newKeySet[Socket]()
  private val workers = Executors.newVirtualThreadPerTaskExecutor()
  private val acceptor = Thread.ofVirtual().name("browser-network-policy").start(() => {
    while(!closed.get()) {
      try {
        val socket = server.accept()
        if(!permits.tryAcquire()) socket.close()
        else {
          sockets.add(socket)
          try workers.submit(new Runnable { def run(): Unit = try connect(socket) finally { sockets.remove(socket); socket.close(); permits.release() } })
          catch { case _: java.util.concurrent.RejectedExecutionException => sockets.remove(socket);socket.close();permits.release() }
        }
      } catch { case _: java.net.SocketException if closed.get() => () }
    }
  })
  def configure(config: BrowserConfig): BrowserConfig = {
    require(config.proxyServer.isEmpty && config.proxyCredentials.isEmpty && config.proxyBypassList.isEmpty, "Network policy owns browser proxy configuration")
    require(!config.extraArgs.exists(a => List("--proxy", "--no-proxy", "--host-resolver", "--webrtc", "--force-webrtc", "--enable-quic").exists(a.startsWith)), "Network policy conflicts with browser switches")
    config.copy(proxyServer = Some(("socks5://127.0.0.1", port)), proxyBypassList = List("<-loopback>"),
      disableBackgroundNetworking = true,
      extraArgs = config.extraArgs ::: List("--disable-quic", "--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1",
        "--webrtc-ip-handling-policy=disable_non_proxied_udp"))
  }
  private def connect(client: Socket): Unit = {
    var upstream: Socket = null
    var established = false
    // the SOCKS reply for a failure: 2 "not allowed by ruleset" only for what the policy refuses (BrowserNetworkRefused.bySocks reads it), 4 a
    // name that does not resolve, 5 no connection, 1 anything else
    var reply: Byte = 1
    try {
      client.setSoTimeout(10000)
      val in = new DataInputStream(client.getInputStream)
      val out = client.getOutputStream
      require(in.readUnsignedByte() == 5, "SOCKS version")
      val methods = in.readNBytes(in.readUnsignedByte())
      require(methods.contains(0.toByte), "SOCKS authentication")
      out.write(Array[Byte](5, 0));out.flush()
      require(in.readUnsignedByte() == 5 && in.readUnsignedByte() == 1 && in.readUnsignedByte() == 0, "CONNECT required")
      val host = in.readUnsignedByte() match {
        case 1 => InetAddress.getByAddress(exact(in, 4)).getHostAddress
        case 4 => InetAddress.getByAddress(exact(in, 16)).getHostAddress
        case 3 => new String(exact(in, in.readUnsignedByte()), java.nio.charset.StandardCharsets.US_ASCII)
        case _ => throw new IllegalArgumentException("Address type")
      }
      val destinationPort = in.readUnsignedShort()
      val addresses = (try policy.resolve(host, destinationPort) catch {
        case unknown: java.net.UnknownHostException => reply = 4; throw unknown
        case refused: IllegalArgumentException => reply = 2; throw refused
      }).iterator
      val deadline=System.nanoTime()+8000000000L
      var connected=false
      while(!connected&&addresses.hasNext&&System.nanoTime()<deadline) {
        upstream=new Socket();sockets.add(upstream)
        val remaining=math.max(1L,(deadline-System.nanoTime())/1000000L).min(2000L).toInt
        try {upstream.connect(new InetSocketAddress(addresses.next(),destinationPort),remaining);connected=true}
        catch {case _:java.io.IOException=>sockets.remove(upstream);upstream.close();upstream=null}
      }
      if(!connected) reply = 5
      require(connected,"Browser network connection unavailable")
      client.setSoTimeout(120000);upstream.setSoTimeout(120000)
      out.write(Array[Byte](5, 0, 0, 1, 0, 0, 0, 0, 0, 0));out.flush()
      established = true;accepted.incrementAndGet()
      val remote = upstream
      val upload = workers.submit(new Runnable { def run(): Unit = try {
        in.transferTo(remote.getOutputStream);remote.shutdownOutput()
      } catch { case _: Exception => remote.close() } })
      try { remote.getInputStream.transferTo(out);client.shutdownOutput() } finally { remote.close();client.close();upload.cancel(true) }
    } catch {
      case _: Exception =>
        if(!established) {
          denied.incrementAndGet()
          try { client.getOutputStream.write(Array[Byte](5, reply, 0, 1, 0, 0, 0, 0, 0, 0));client.getOutputStream.flush() } catch { case _: Exception => () }
        }
    } finally if(upstream != null) { sockets.remove(upstream);upstream.close() }
  }
  private def exact(in: DataInputStream, length: Int): Array[Byte] = {
    require(length > 0, "Empty address")
    val bytes = in.readNBytes(length)
    if(bytes.length != length) throw new EOFException()
    bytes
  }
  def close(): Unit = if(closed.compareAndSet(false, true)) {
    server.close();sockets.asScala.foreach(s => try s.close() catch { case _: Exception => () });workers.shutdownNow()
  }
}
