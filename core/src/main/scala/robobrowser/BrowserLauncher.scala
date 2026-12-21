package robobrowser

import rapid.Task
import scala.sys.process.*

/** Shared process launcher for the convenience CDP API and the multi-tab host. */
object BrowserLauncher {
  /** Switches added to every browser this JVM launches, from the `robobrowser.extraArgs` system property (whitespace-separated): a harness's
    * policy for all its browsers at once, e.g. `--disable-extensions` so a throwaway profile never loads the extensions a desktop package installs
    * for every Chrome profile (Plasma Browser Integration's native host crashed on each test browser with no display). */
  def processArgs: List[String] = sys.props.get("robobrowser.extraArgs").toList.flatMap(_.trim.split("\\s+")).filter(_.nonEmpty)

  /** Chrome keeps only the last `--disable-features=` (and `--enable-features=`) it is given, so a harness's `robobrowser.extraArgs` would cancel a
    * config's own: every occurrence is merged into one, in order, without repeats. */
  def mergeFeatures(args: List[String]): List[String] =
    List("--disable-features=", "--enable-features=").foldLeft(args) { (as, prefix) =>
      val values = as.filter(_.startsWith(prefix)).flatMap(_.stripPrefix(prefix).split(',').map(_.trim).filter(_.nonEmpty)).distinct
      if (values.isEmpty) as
      else {
        val first = as.indexWhere(_.startsWith(prefix))
        as.zipWithIndex.collect { case (a, i) if !a.startsWith(prefix) => a; case (_, i) if i == first => prefix + values.mkString(",") }
      }
    }

  /** Chrome launched on a debugging port it has really bound. A port asked as 0 is chosen free (`Browser.resolvePort`), but it is let go before Chrome
    * binds it, so another process may take it meanwhile (2026-12-17: a harness running six checks at once, each with servers and Chromes taking
    * ephemeral ports; Chrome said "bind() failed: Address already in use" and "Cannot start http server for devtools" on its stderr, nothing answered
    * `/json` and the launch failed after 20 tries). Chrome says "DevTools listening on ws://…:<port>/…" on its stderr once its DevTools server listens: the
    * launch waits for that line, and on the bind failure ends that Chrome and launches again on another free port, up to `attempts` times. A port the
    * caller fixed (`requested.port != 0`) is launched once, as before; so is anything else (the process ending, no word in `waitSeconds`), left to the
    * caller's `/json` queries as before. `named`: the port already chosen for this launch (its profile may be named after it). Returns the browser with
    * the port Chrome listens on. */
  def launchBound(requested: Browser, named: Browser, config: BrowserConfig, attempts: Int = 4, waitSeconds: Int = 20): Task[(Browser, Process)] = Task {
    val fixed = requested.port != 0
    val Listening = """DevTools listening on ws://[^/]*:(\d+)/""".r.unanchored
    def once(b: Browser): Either[String, (Browser, Process)] = {
      val refused = new java.util.concurrent.atomic.AtomicReference[String](null)
      val listening = new java.util.concurrent.atomic.AtomicInteger(0)
      val process = createProcess(b, config, {
        case Listening(port) => listening.compareAndSet(0, port.toInt)
        case line if line.contains("Cannot start http server for devtools") || line.contains("bind() failed") => refused.compareAndSet(null, line)
        case _ => ()
      }).sync()
      val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(waitSeconds.toLong)
      var result: Option[Either[String, (Browser, Process)]] = None
      while (result.isEmpty) {
        if (listening.get > 0) result = Some(Right(b.copy(port = listening.get) -> process))
        else if (refused.get != null) { process.destroy(); result = Some(Left(s"port ${b.port}: ${refused.get}")) }
        else if (!process.isAlive() || System.nanoTime() > deadline) result = Some(Right(b -> process))
        else Thread.sleep(25)
      }
      result.get
    }
    def go(n: Int, b: Browser, failures: List[String]): (Browser, Process) = once(b) match {
      case Right(done) => done
      case Left(why) if !fixed && n < attempts =>
        scribe.warn(s"Browser launch: its debugging port was taken ($why); launching again on another port")
        go(n + 1, b.copy(port = 0).resolvePort(), why :: failures)
      case Left(why) => throw new RuntimeException(s"Browser launch failed: ${(why :: failures).reverse.mkString("; ")}")
    }
    go(1, named, Nil)
  }

  def createProcess(browser: Browser, config: BrowserConfig): Task[Process] = createProcess(browser, config, _ => ())

  /** `createProcess`, each line the browser writes to its stderr also handed to `stderr` (as it writes it). */
  def createProcess(browser: Browser, config: BrowserConfig, stderr: String => Unit): Task[Process] = Task {
    val cmd = List(
      browser
        .existingPaths
        .headOption
        .getOrElse(throw new RuntimeException(s"Unable to find browser at ${browser.paths.mkString(", ")}"))
        .getCanonicalPath,
      s"--remote-debugging-port=${browser.port}",
      "--no-default-browser-check",
      "--no-first-run",
      "--disable-session-crashed-bubble",
      s"--remote-allow-origins=http://localhost:${browser.port}"
    ) ::: BrowserLauncher.mergeFeatures(config.options ::: BrowserLauncher.processArgs)
    scribe.info(cmd.mkString(" "))
    val pb = Process(cmd, None, config.env.toSeq*)
    val logger = ProcessLogger(
      line => scribe.info(line),
      line => { stderr(line); scribe.debug(line) }
    )
    try pb.run(logger) catch {
      case e:Exception => scribe.error("Browser process launch failed", e); throw e
    }
  }

}
