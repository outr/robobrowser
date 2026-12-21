package robobrowser

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class MergeFeaturesSpec extends AnyWordSpec with Matchers {
  "BrowserLauncher.mergeFeatures" should {
    "merge every --disable-features into the first, in order, without repeats, and leave everything else" in {
      BrowserLauncher.mergeFeatures(List("--a", "--disable-features=X,Y", "--b", "--disable-features=Y,Z")) shouldBe
        List("--a", "--disable-features=X,Y,Z", "--b")
      BrowserLauncher.mergeFeatures(List("--enable-features=A", "--disable-features=X", "--enable-features=B")) shouldBe
        List("--enable-features=A,B", "--disable-features=X")
      BrowserLauncher.mergeFeatures(List("--a", "--b")) shouldBe List("--a", "--b")
    }
  }
}
