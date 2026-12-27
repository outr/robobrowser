package robobrowser.stream

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import robobrowser.stream.gst.GstEngine

/**
 * A host without GStreamer is one that cannot stream, not an error: loading a missing native library raises a
 * `LinkageError`, which `Try` lets through.
 */
class GstUnavailableSpec extends AnyWordSpec with Matchers {
  "GstEngine" should {
    "say whether this host has GStreamer without throwing" in {
      noException should be thrownBy GstEngine.initResult
      noException should be thrownBy GstEngine.missingElements
      noException should be thrownBy GstEngine.selectedEncoder
      // Asked again: a class whose loading failed raises a different LinkageError the second time.
      GstEngine.elementAvailable("no-such-element") shouldBe false
    }
  }
}
