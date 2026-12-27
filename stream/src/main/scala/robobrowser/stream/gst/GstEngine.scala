package robobrowser.stream.gst

import org.freedesktop.gstreamer.{ElementFactory, Gst, State, Version}

import scala.util.control.NonFatal

/** Process-wide GStreamer state: one guarded `Gst.init` per JVM (never
  * deinitialized — native state is left for JVM exit) and the encoder probe.
  *
  * `Version.of(1, 18)` is the highest version gst1-java-core 1.4.0 knows;
  * requesting it unlocks the webrtc-era API (plain `init()` requests the 1.8
  * baseline and gates features). Newer runtimes satisfy the check.
  *
  * GStreamer's segfault trap is disabled: while a plugin loads it installs a
  * process-wide SIGSEGV handler that prints "Caught a segmentation fault while
  * loading plugin file" and exits, and the JVM raises SIGSEGV itself in normal
  * operation (safepoint polls, implicit null checks) on any thread. A plugin
  * whose load is slow (nvcodec compiles CUDA kernels in its init) then kills the
  * process whenever another thread reaches a safepoint during it. A genuine
  * fault in a plugin still crashes the JVM, with an hs_err report. */
object GstEngine {
  /** Hardware encoders first; `vaapih264enc` is the pre-1.22 VAAPI element name
    * kept for older systems; `x264enc` is the universal software fallback. */
  val encoderPreference: List[String] = List("vah264enc", "vaapih264enc", "nvh264enc", "x264enc")

  private val required: List[String] = List("ximagesrc", "webrtcbin", "h264parse", "rtph264pay")

  /** Left(error) when the native libraries fail to load/initialize. */
  lazy val initResult: Either[String, Unit] = attempt {
    if (!Gst.isInitialized) {
      Gst.init(Version.of(1, 18), "robobrowser", "--gst-disable-segtrap")
    }
  }.left.map(t => Option(t.getMessage).getOrElse(t.getClass.getName))

  /** `f`, or why it failed. A host without the native libraries raises a `LinkageError` when they are loaded, and at each
    * later use of a class that needed them; `Try` takes those as fatal and lets them through. */
  private def attempt[A](f: => A): Either[Throwable, A] = try Right(f) catch {
    case e: LinkageError => Left(e)
    case NonFatal(e) => Left(e)
  }

  /** ElementFactory.find throws IllegalArgumentException for missing elements
    * (verified against 1.4.0) rather than returning null. */
  def elementAvailable(name: String): Boolean = attempt(ElementFactory.find(name)).isRight

  /** Required elements that are missing (empty when streaming can proceed). */
  lazy val missingElements: List[String] = required.filterNot(elementAvailable)

  /** The preferred usable encoder. Existence isn't enough — `vah264enc` can be
    * present yet unusable without a render node — so each candidate is smoke
    * tested with a READY state transition before being selected. */
  lazy val selectedEncoder: Option[String] = encoderPreference.find(e => elementAvailable(e) && smokeTest(e))

  private def smokeTest(name: String): Boolean = attempt {
    val element = ElementFactory.make(name, s"robobrowser-probe-$name")
    try {
      val ready = element.setState(State.READY)
      element.setState(State.NULL)
      ready != org.freedesktop.gstreamer.StateChangeReturn.FAILURE
    } finally {
      element.dispose()
    }
  }.getOrElse(false)
}
