package robobrowser.mirror

import java.net.URI
import scala.util.Try

/** Public origin mapping, independent of the gateway's listening transport.
  * Custom adapters must round-trip host/key/session and provide CSP sources for their site origins.
  * This is routing configuration, not request admission or authentication.
  */
trait ExecutionOriginAdapter {
  def scheme: String
  def port: Option[Int]
  def host(originKey: String, session: String): String
  def decode(host: String): Option[(String, String)]
  def frameSources: Seq[String]
  def frameAncestors(session: String): Seq[String] = frameSources

  final def origin(key: String, session: String): String = {
    require(Set("http", "https")(scheme), "Site scheme must be HTTP(S)")
    require(port.forall(p => p > 0 && p <= 65535), "Invalid site port")
    val h = host(key, session)
    require(h == h.toLowerCase && h.matches("[a-z0-9]+(?:[.-][a-z0-9]+)*"), "Invalid site hostname")
    require(decode(h).contains(key -> session), "Origin adapter must round-trip")
    scheme + "://" + h + port.filterNot(_ == (if(scheme == "https")443 else 80)).fold("")(p => s":$p")
  }

  final def identify(uri: URI): Option[(String, String)] = Try {
    require(uri.getUserInfo == null && uri.getScheme == scheme && uri.getHost != null)
    val effectivePort = if(uri.getPort == -1) {if(scheme == "https")443 else 80} else uri.getPort
    require(effectivePort == port.getOrElse(if(scheme == "https")443 else 80))
    decode(uri.getHost.toLowerCase).filter {case(k,s) => URI.create(origin(k,s)).getHost == uri.getHost.toLowerCase}
  }.toOption.flatten
}

object ExecutionOriginAdapter {
  def localhost(port: Option[Int]): ExecutionOriginAdapter = nested("localhost", "http", port)
  def singleLabel(domain: String, scheme: String = "https", port: Option[Int] = None): ExecutionOriginAdapter = layout(domain, scheme, port, "-")
  def nested(domain: String, scheme: String = "http", port: Option[Int] = None): ExecutionOriginAdapter = layout(domain, scheme, port, ".")

  private def layout(domain: String, protocol: String, sitePort: Option[Int], separator: String): ExecutionOriginAdapter = {
    require(domain == domain.toLowerCase && domain.matches("[a-z0-9]+(?:[.-][a-z0-9]+)*"), "Invalid site domain")
    require(Set("http", "https")(protocol), "Site scheme must be HTTP(S)")
    require(sitePort.forall(p => p > 0 && p <= 65535), "Invalid site port")
    new ExecutionOriginAdapter {
      val scheme = protocol
      val port = sitePort
      private val suffix = port.filterNot(_ == (if(scheme == "https")443 else 80)).fold("")(p => s":$p")
      private val pattern = ("^([a-f0-9]{12})" + java.util.regex.Pattern.quote(separator) + "([a-f0-9]{32})\\." + java.util.regex.Pattern.quote(domain) + "$").r
      def host(key: String, session: String): String = s"$key$separator$session.$domain"
      def decode(host: String): Option[(String,String)] = host match {
        case pattern(k,s) => Some(k -> s)
        case _ => None
      }
      val frameSources = Seq(s"$scheme://*.$domain$suffix")
      override def frameAncestors(session: String): Seq[String] =
        if(separator == ".") Seq(s"$scheme://*.$session.$domain$suffix") else frameSources
    }
  }
}

/** The trusted controller may live on a different origin/port from mapped sites.
  * extraFrameAncestors permits embedding by application ancestors; it does not grant bridge control.
  */
final case class ExecutionOrigins(sites: ExecutionOriginAdapter, parent: String, extraFrameAncestors: Seq[String] = Nil) {
  private def checkOrigin(value: String): Unit = {
    val u = URI.create(value)
    require(Set("http","https")(u.getScheme) && u.getHost != null && u.getUserInfo == null &&
      Option(u.getRawPath).forall(_.isEmpty) && u.getRawQuery == null && u.getRawFragment == null &&
      value == u.getScheme + "://" + u.getRawAuthority, "An exact HTTP(S) origin is required")
    require(u.getPort == -1 || (u.getPort > 0 && u.getPort <= 65535), "Invalid origin port")
    require(u.getPort != (if(u.getScheme == "https")443 else 80), "Omit default ports from controller origins")
  }
  checkOrigin(parent)
  extraFrameAncestors.foreach(checkOrigin)
  private[mirror] def sources(values: Seq[String]): String = {
    require(values.nonEmpty && values.forall(v => v.matches("https?://(?:\\*\\.)?[a-zA-Z0-9.-]+(?::[0-9]{1,5})?")), "Invalid CSP origin sources")
    values.distinct.mkString(" ")
  }
  private[mirror] def sitePolicy(session: String): String =
    s"frame-ancestors ${sources(Seq(parent) ++ extraFrameAncestors ++ sites.frameAncestors(session))}; object-src 'none'"
  private[mirror] def shellPolicy: String =
    s"default-src 'self'; script-src 'self'; style-src 'unsafe-inline'; frame-src ${sources(sites.frameSources)}; frame-ancestors ${if(extraFrameAncestors.isEmpty)"'none'" else sources(extraFrameAncestors)}; object-src 'none'"
}
