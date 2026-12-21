package robobrowser.mirror

import java.net.URI
import org.scalatest.funsuite.AnyFunSuite

class ExecutionCookiesSpec extends AnyFunSuite {
  def response(jar:ExecutionCookies,url:String,lines:String*):Unit=
    jar.put(URI.create(url),java.util.Map.of("Set-Cookie",java.util.List.of(lines*)))
  test("host-only, domain, path and expiry rules select the original destination") {
    val jar=new ExecutionCookies(()=>"https://a.example.com/")
    response(jar,"https://a.example.com/account/login","host=1; Path=/","shared=2; Domain=example.com; Path=/","scoped=3; Path=/account")
    assert(jar.header("https://a.example.com/account/me")=="scoped=3; host=1; shared=2")
    assert(jar.header("https://b.example.com/")=="shared=2")
    assert(jar.header("https://unrelated.example/").isEmpty)
    assert(!jar.header("https://a.example.com/accounting").contains("scoped"))
    response(jar,"https://a.example.com/","host=; Path=/; Max-Age=0")
    assert(!jar.header("https://a.example.com/").contains("host="))
  }
  test("scripts see server cookies but cannot read, replace or delete HttpOnly cookies") {
    val jar=new ExecutionCookies(()=>"https://example.com/")
    response(jar,"https://example.com/","secret=original; Path=/; HttpOnly; Secure","csrf=visible; Path=/")
    assert(jar.scriptRead("https://example.com/")=="csrf=visible")
    jar.scriptWrite("https://example.com/","secret=changed; Path=/")
    jar.scriptWrite("https://example.com/","secret=; Path=/; Max-Age=0")
    jar.scriptWrite("https://example.com/","fake=1; HttpOnly")
    jar.scriptWrite("https://example.com/","client=sent; Path=/")
    assert(jar.header("https://example.com/")=="secret=original; csrf=visible; client=sent")
  }
  test("domain injection, insecure SameSite None and cookie prefix violations are rejected") {
    val jar=new ExecutionCookies(()=>"https://example.com/")
    response(jar,"https://example.com/","bad=1; Domain=com","other=2; Domain=other.com","none=3; SameSite=None","__Host-bad=4; Secure; Domain=example.com; Path=/","__Secure-bad=5")
    assert(jar.header("https://example.com/").isEmpty)
    response(jar,"https://example.com/","__Host-good=6; Secure; Path=/","strict=7; Secure; SameSite=Strict")
    assert(jar.header("https://example.com/").contains("__Host-good=6"))
    assert(jar.header("http://example.com/").isEmpty)
  }
  test("cross-site subresources and POST do not receive Lax or Strict cookies") {
    val jar=new ExecutionCookies(()=>"https://other.example/")
    response(jar,"https://example.com/","lax=1; SameSite=Lax","strict=2; SameSite=Strict","none=3; SameSite=None; Secure")
    assert(jar.header("https://example.com/")=="none=3")
    assert(jar.header("https://example.com/","POST",true)=="none=3")
    assert(jar.header("https://example.com/","GET",true)=="lax=1; none=3")
  }
  test("two jars never share authenticated state") {
    val one=new ExecutionCookies(()=>"https://example.com/")
    val two=new ExecutionCookies(()=>"https://example.com/")
    response(one,"https://example.com/","login=one; HttpOnly; Secure")
    assert(one.header("https://example.com/").nonEmpty)
    assert(two.header("https://example.com/").isEmpty)
  }
  test("the page's copy holds this site's script-visible cookies at every path, and nothing else") {
    val jar=new ExecutionCookies(()=>"https://a.example.com/")
    response(jar,"https://a.example.com/account/login","host=1; Path=/","shared=2; Domain=example.com; Path=/","scoped=3; Path=/account",
      "secret=4; Path=/; HttpOnly","safe=5; Secure; Path=/","gone=6; Path=/; Max-Age=0")
    response(jar,"https://b.example.com/","other=7; Path=/")
    response(jar,"https://unrelated.example/","far=8; Path=/")
    def names(url:String)=jar.scriptCopy(url)("list").asVector.map(_("n").asString).toSet
    assert(names("https://a.example.com/")==Set("host","shared","scoped","safe"))
    assert(names("http://a.example.com/")==Set("host","shared","scoped"))
    assert(names("https://b.example.com/")==Set("shared","other"))
    val scoped=jar.scriptCopy("https://a.example.com/")("list").asVector.find(_("n").asString=="scoped").get
    assert(scoped("p").asString=="/account"&&scoped("h").asBoolean&&scoped("d").asString=="a.example.com")
    val before=jar.scriptCopy("https://a.example.com/")("version")
    response(jar,"https://b.example.com/","other=changed; Path=/")
    response(jar,"https://a.example.com/","secret=rotated; Path=/; HttpOnly")
    assert(jar.scriptCopy("https://a.example.com/")("version")==before,"another site's or an HttpOnly change is not this copy's")
    jar.scriptWrites(Seq("https://a.example.com/"->"host=2; Path=/","https://a.example.com/"->"host=3; Path=/"))
    assert(jar.scriptCopy("https://a.example.com/")("version")!=before)
    assert(jar.scriptRead("https://a.example.com/").contains("host=3"))
  }
  test("origin keys are SHA-256 of session and origin, as the bridge computes them") {
    val session="0123456789abcdef0123456789abcdef"
    val expected=java.security.MessageDigest.getInstance("SHA-256").digest((session+"\nhttps://example.org").getBytes("UTF-8")).take(6).map(b=>f"${b&0xff}%02x").mkString
    assert(ExecutionGateway.originKey(session,"https://example.org")==expected&&expected.matches("[0-9a-f]{12}"))
    assert(ExecutionGateway.originOf(URI.create("HTTPS://Example.ORG:443/x"))=="https://example.org")
    assert(ExecutionGateway.originOf(URI.create("http://example.org:8080/"))=="http://example.org:8080")
  }
}
