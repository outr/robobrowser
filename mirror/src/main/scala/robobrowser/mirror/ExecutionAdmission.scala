package robobrowser.mirror

import com.sun.net.httpserver.HttpExchange
import scala.jdk.CollectionConverters.*

/** A request to one of a session's site origins, as the gateway's admission hook sees it before anything of it is fetched or answered (R6).
  *
  * `session` and `originKey` are what the public host names (the host itself is readable by the page's own scripts, so it is never a credential);
  * `cookies` are the browser's cookies on the request (the site's own never reach the gateway this way: the gateway keeps them in its profile);
  * `exchange` is the request itself, so an application whose transport carries its own decision (an attribute it set) can read it. */
final case class ExecutionRequest(session: String, originKey: String, origin: String, method: String, path: String, query: Option[String],
                                  headers: Map[String, List[String]], cookies: List[(String, String)], exchange: HttpExchange) {
  /** A request header's first value (any case). */
  def header(name: String): Option[String] = headers.collectFirst { case (k, v :: _) if k.equalsIgnoreCase(name) => v }
  /** What the browser says the request is for (`Sec-Fetch-Mode`, `Sec-Fetch-Dest`, `Sec-Fetch-Site`). */
  def fetchMode: Option[String] = header("Sec-Fetch-Mode").map(_.trim.toLowerCase)
  def fetchDest: Option[String] = header("Sec-Fetch-Dest").map(_.trim.toLowerCase)
  def fetchSite: Option[String] = header("Sec-Fetch-Site").map(_.trim.toLowerCase)
}

object ExecutionRequest {
  /** The request `e` for session `session`'s origin `key` (`origin` its public origin). */
  def of(e: HttpExchange, session: String, key: String, origin: String): ExecutionRequest = {
    val headers = e.getRequestHeaders.asScala.toMap.map((k, vs) => k -> vs.asScala.toList)
    val cookies = headers.toList.filter(_._1.equalsIgnoreCase("Cookie")).flatMap(_._2).flatMap(_.split(';').toList).flatMap { part =>
      part.split("=", 2).toList match {
        case k :: v :: Nil if k.trim.nonEmpty => Some(k.trim -> v.trim)
        case _                                => None
      }
    }
    ExecutionRequest(session, key, origin, e.getRequestMethod.toUpperCase(java.util.Locale.ROOT), Option(e.getRequestURI.getRawPath).getOrElse("/"),
      Option(e.getRequestURI.getRawQuery), headers, cookies, e)
  }
}

/** What an application decided for a request to a site origin (R6, the gateway's per-request admission):
  *
  *  - [[Credentialed]]: the request carries the application's proof that it comes from the session's own frame in its owner's browser (an HttpOnly
  *    cookie the page's scripts cannot read, a one-time entry): served as before, with the profile's cookies, storage, sockets and the site's
  *    `Authorization`.
  *  - [[Anonymous]]: admitted without that proof, for the requests a browser itself sends with no credentials (fonts, `crossorigin="anonymous"`, a
  *    `fetch` with `credentials: "omit"` or a cross-origin `same-origin` one; also a navigation in a context that holds no partitioned cookie: a new
  *    window, a download). Served as the browser would ask the site, credential-less: no cookie is sent upstream and none stored, no `Authorization`
  *    forwarded, nothing of the profile (cookies, storage, sockets, recovered media, origin lookups) reachable, and an HTML answer is the site's own,
  *    not rewritten with the session's configuration (its origins, the page's cookie copy, the bridge) and sandboxed by its CSP (an opaque origin, no
  *    script): a download goes through, a page shows signed out and inert. Whoever learns a session's hostname and passes the application's weaker
  *    check gets no more than an anonymous fetch from the machine.
  *  - [[Refused]]: answered with `status` and `reason`, nothing fetched.
  */
enum ExecutionAdmission {
  case Credentialed
  case Anonymous
  case Refused(status: Int, reason: String)
}

object ExecutionAdmission {
  /** The gateway's own routes an anonymous request may reach: the bridge's static scripts and the credential-mode fetch route (whose mode is overridden
    * to none). Everything else under `/__rb_execution/` reads or changes the profile. */
  def anonymousRoute(path: String): Boolean =
    !path.startsWith("/__rb_execution/") || path == "/__rb_execution/bridge.js" || path == "/__rb_execution/storage.js" ||
      path.startsWith("/__rb_execution/fetch/")
}
