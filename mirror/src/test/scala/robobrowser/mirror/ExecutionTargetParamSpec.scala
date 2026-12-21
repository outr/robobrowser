package robobrowser.mirror

import org.scalatest.funsuite.AnyFunSuite

import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8

/** A `target=` parameter (the gateway's navigate and fetch addresses) reads back as written, also through a front door that decodes the query and writes
  * it again as a browser writes a URL (`%2B` comes back as `+`, a space as `%20`): an OAuth answer's `scope=email+openid` once arrived as `email openid`
  * and its navigation failed "Illegal character in query". */
class ExecutionTargetParamSpec extends AnyFunSuite {
  /** A front door that decodes each parameter's value (percent escapes, `+` kept) and writes it again escaping only what a browser escapes in a query. */
  private def frontDoor(param: String): String = {
    val decoded = URLDecoder.decode(param.replace("+", "%2B"), UTF_8)
    decoded.flatMap {
      case c @ (' ' | '"' | '#' | '<' | '>' | '\'' | '%' | '&' | '=') => f"%%${c.toInt}%02X"
      case c => c.toString
    }
  }

  test("a target with +, a space, an escaped / and & reads back the same, directly and through a front door that rewrites the query") {
    val targets = List(
      "http://localhost:8085/?state=st&code=4%2F0AeXy&scope=email+openid+https://www.googleapis.com/auth/cloud-platform",
      "http://localhost:8085/a b?q=a%20b&x=1+2&y=%26%3D%25",
      "/path?a=b+c&d=e%2Bf")
    targets.foreach { t =>
      val param = ExecutionGateway.targetParam(t)
      assert(!param.contains("+"), param)
      assert(ExecutionGateway.targetOf(param) == t)
      assert(ExecutionGateway.targetOf(frontDoor(param)) == t, frontDoor(param))
    }
  }

  test("the bridge's encodeURIComponent form (a space %20, a + %2B) reads back the same") {
    assert(ExecutionGateway.targetOf("%2Fp%3Fa%3Db%2Bc%20d") == "/p?a=b+c d")
  }
}
