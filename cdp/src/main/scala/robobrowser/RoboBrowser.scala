package robobrowser

import fabric.io.JsonFormatter
import fabric._
import fabric.dsl._
import fabric.rw._
import rapid._
import reactify.{Val, Var}
import robobrowser.display.{DisplayAllocator, VirtualDisplay}
import robobrowser.comm.{SessionCloseCause, SessionClosed, SessionClosedException}
import robobrowser.dom.DOM
import robobrowser.event.ResponseBody
import robobrowser.fetch.RequestPattern
import robobrowser.input.KeyFeatures
import robobrowser.select.{Selection, Selector}
import robobrowser.window.{Window, WindowState}
import spice.http.WebSocket

import scala.sys.process._
import java.nio.file.{Files, Path}
import java.util.Base64
import scala.concurrent.duration.{DurationInt, FiniteDuration}

class RoboBrowser private(protected val ws: WebSocket,
                          process: Option[Process],
                          val virtualDisplay: Option[VirtualDisplay],
                          val userDataDir: java.io.File,
                          freshProfile: Boolean) extends TabFeatures {
  private val _url: Var[String] = Var("about:blank")
  private val _attached: Var[Boolean] = Var(true)
  private val disposalHooks = new java.util.concurrent.ConcurrentLinkedDeque[Task[Unit]]()

  def url: Val[String] = _url
  def attached: Val[Boolean] = _attached
  def loaded: Val[Boolean] = _loaded

  /** A closed session is detached: [[waitForDetach]] returns rather than waiting on a dead tab. */
  override protected def sessionClosed(closed: SessionClosed): Unit = _attached @= false

  event.inspector.detached.on {
    _attached @= false
  }
  event.target.detachedFromTarget.attach { evt =>
    if (evt.sessionId == sessionId && evt.targetId == targetId) {
      _attached @= false
    }
  }

  event.page.frameNavigated.attach { evt =>
    if (evt.frame.id == targetId) {
      _url @= evt.frame.url
      _loaded @= false
    }
  }

  event.page.lifecycle.attach { evt =>
    if (evt.frameId == targetId && evt.name == "load") {
      _loaded @= true
    }
  }

  event.runtime.executionContextCreated.attach { evt =>
    _executionContexts @= evt.context :: _executionContexts()
  }

  event.runtime.executionContextDestroyed.attach { evt =>
    _executionContexts @= _executionContexts().filterNot(_.id == evt.executionContextId)
  }

  event.runtime.executionContextsCleared.on {
    _executionContexts @= Nil
  }

  lazy val dom: DOM = DOM(this)
  lazy val key: KeyFeatures = KeyFeatures(this)
  lazy val screencast: Screencast = new Screencast(this)
  lazy val mouse: Mouse = new Mouse(this)
  lazy val files: FileUpload = new FileUpload(this)

  def title: Task[String] = Task.next(eval("return document.title").map(_("result")("value").asString))

  def apply(selector: Selector): Selection = Selection(this, selector)

  def enableRuntime: Task[Unit] = send(
    method = "Runtime.enable"
  ).unit

  def enableNetworkEvents: Task[Unit] = send(
    method = "Network.enable",
    params = obj(
      "maxResourceBufferSize" -> 5242880
    )
  ).unit

  /**
   * Authenticate an upstream proxy that requires credentials. Chrome cannot supply proxy
   * credentials from the command line, so this enables Fetch interception with auth
   * handling: every paused request is continued, and proxy auth challenges are answered
   * with the supplied username/password (the standard CDP proxy-auth pattern).
   */
  def enableProxyAuth(username: String, password: String): Task[Unit] =
    fetch.enable(List(RequestPattern(urlPattern = "*")), handleAuthRequests = true).map { _ =>
      // Continuing a paused request is best-effort: a requestId can go stale (the request was
      // cancelled, or its frame navigated) before we get to it, which throws "Invalid
      // InterceptionId". Under heavy load (a page pulling many subresources) that must not
      // crash the session, so stale continues are swallowed.
      event.fetch.requestPaused.attach { evt =>
        try fetch.continueRequest(evt.requestId).sync()
        catch { case t: Throwable => scribe.trace(s"Fetch.continueRequest(${evt.requestId}) ignored: ${t.getMessage}") }
      }
      event.fetch.authRequired.attach { evt =>
        try fetch.continueWithAuth(evt.requestId, "ProvideCredentials", Some(username), Some(password)).sync()
        catch { case t: Throwable => scribe.trace(s"Fetch.continueWithAuth(${evt.requestId}) ignored: ${t.getMessage}") }
      }
    }

  def getResponseBody(requestId: String): Task[ResponseBody] = send(
    method = "Network.getResponseBody",
    params = obj(
      "requestId" -> requestId
    )
  ).map(_.result.as[ResponseBody])

  def enableDOM: Task[Unit] = send(
    method = "DOM.enable"
  ).unit

  def enablePage: Task[Unit] = send(
    method = "Page.enable"
  ).unit

  def configureDownloadPath(path: Path): Task[Unit] = send(
    method = "Page.setDownloadBehavior",
    params = obj(
      "behavior" -> "allowAndName",
      "downloadPath" -> path.toAbsolutePath.normalize().toString,
      "eventsEnabled" -> true
    )
  ).unit

  def enableLifecycleEvents: Task[Unit] = send(
    method = "Page.setLifecycleEventsEnabled",
    params = obj(
      "enabled" -> true
    )
  ).unit

  def window: Task[Window] = send(
    method = "Browser.getWindowForTarget"
  ).map { response =>
    response.result.as[Window]
  }

  def screenshot(file: Path): Task[Unit] = screenshotAs(file)

  /** Set the browser viewport size via CDP device metrics emulation. */
  def setViewportSize(width: Int, height: Int, deviceScaleFactor: Double = 1.0): Task[Unit] = send(
    method = "Emulation.setDeviceMetricsOverride",
    params = obj(
      "width" -> width,
      "height" -> height,
      "deviceScaleFactor" -> deviceScaleFactor,
      "mobile" -> false
    )
  ).unit

  /** Present `userAgent` from this tab, with `metadata` as its client hints (`Sec-CH-UA` headers and
    * `navigator.userAgentData`); see [[UserAgent.metadata]]. Applied to every tab at launch. */
  def setUserAgent(userAgent: String, metadata: Option[Json] = None): Task[Unit] = send(
    method = "Emulation.setUserAgentOverride",
    params = obj("userAgent" -> userAgent, "userAgentMetadata" -> metadata.getOrElse(Null))
  ).unit

  /** Clear device metrics override, restoring default viewport. */
  def clearViewportOverride(): Task[Unit] = send(
    method = "Emulation.clearDeviceMetricsOverride"
  ).unit

  /** Capture a screenshot with options.
    * @param file            output file path
    * @param format          image format: "png" (default) or "jpeg"
    * @param quality         JPEG quality 0-100 (ignored for PNG)
    * @param afterLoadDelay  extra time to wait after page load before capturing (for dynamic JS content)
    *
    * To control the viewport/image size, use `BrowserConfig.windowSize` when creating the browser,
    * or call `setViewportSize()` before taking the screenshot.
    */
  def screenshotAs(file: Path,
                   format: String = "png",
                   quality: Option[Int] = None,
                   afterLoadDelay: Option[FiniteDuration] = None): Task[Unit] = {
    val delayTask = afterLoadDelay match {
      case Some(d) => Task.sleep(d)
      case None => Task.unit
    }
    delayTask.flatMap { _ =>
      val params = quality match {
        case Some(q) => obj("format" -> format, "quality" -> q)
        case None => obj("format" -> format)
      }
      send(method = "Page.captureScreenshot", params = params).map { response =>
        val base64 = response.result("data").asString
        val bytes = Base64.getDecoder.decode(base64)
        Files.write(file, bytes)
      }
    }
  }

  /**
   * Sends JavaScript to change document.querySelector and document.querySelectorAll to search the visible DOM as well
   * as all shadow DOMs until it finds a result. Useful for sites that utilize shadow DOMs like
   */
  def shadowDOMFix(): Task[Unit] = eval(
    """    // Prevent multiple patches
      |    if (document.querySelector._patched) {
      |        console.log("⚠️ Shadow DOM fix already applied. Skipping...");
      |        return;
      |    }
      |
      |    // Preserve original functions
      |    const originalQuerySelector = document.querySelector.bind(document);
      |    const originalQuerySelectorAll = document.querySelectorAll.bind(document);
      |
      |    // Function to collect all shadow roots dynamically
      |    function collectShadowRoots(root = document, shadowRoots = new Set()) {
      |        let shadowRootArray = [];
      |
      |        for (let elem of root.querySelectorAll("*")) {
      |            if (elem.shadowRoot && !shadowRoots.has(elem.shadowRoot)) {
      |                shadowRoots.add(elem.shadowRoot);
      |                shadowRootArray.push(elem.shadowRoot);
      |                shadowRootArray = shadowRootArray.concat(collectShadowRoots(elem.shadowRoot, shadowRoots));
      |            }
      |        }
      |        return shadowRootArray;
      |    }
      |
      |    // Global storage for shadow roots
      |    let allShadowRoots = collectShadowRoots(document);
      |
      |    // Function to manually refresh shadow roots
      |    window.refreshShadowRoots = function() {
      |        allShadowRoots = collectShadowRoots(document);
      |        console.log(`🔄 Manually refreshed shadow roots: ${allShadowRoots.length} found.`);
      |    };
      |
      |    // Observe changes in the DOM to detect new shadow roots
      |    const observer = new MutationObserver((mutations) => {
      |        let updated = false;
      |
      |        mutations.forEach((mutation) => {
      |            mutation.addedNodes.forEach((node) => {
      |                if (node.nodeType === 1) { // Ensure it's an element
      |                    const newRoots = collectShadowRoots(node);
      |                    if (newRoots.length > 0) {
      |                        allShadowRoots = allShadowRoots.concat(newRoots);
      |                        updated = true;
      |                    }
      |                }
      |            });
      |        });
      |
      |        if (updated) {
      |            console.log(`🔄 Shadow roots updated automatically: ${allShadowRoots.length} found.`);
      |        }
      |    });
      |
      |    observer.observe(document.documentElement, { childList: true, subtree: true });
      |
      |    // New querySelector that works across shadow DOMs
      |    document.querySelector = function(selector) {
      |        let element = originalQuerySelector(selector);
      |        if (element) return element; // Found in Light DOM, return early
      |
      |        for (let shadowRoot of allShadowRoots) { // Now iterable
      |            let el = shadowRoot.querySelector(selector);
      |            if (el) return el; // Return first match
      |        }
      |        return null; // No match found
      |    };
      |
      |    // New querySelectorAll that works across shadow DOMs
      |    document.querySelectorAll = function(selector) {
      |        let elements = [...originalQuerySelectorAll(selector)]; // Start with Light DOM results
      |
      |        for (let shadowRoot of allShadowRoots) { // Now iterable
      |            elements.push(...shadowRoot.querySelectorAll(selector));
      |        }
      |
      |        return elements.length ? elements : document.createDocumentFragment().childNodes;
      |    };
      |
      |    // Mark querySelector as patched to prevent multiple overrides
      |    document.querySelector._patched = true;
      |
      |    console.log("✅ Patched querySelector and querySelectorAll for dynamic shadow DOMs.");
      |""".stripMargin).unit

  def updateShadowDOM(): Task[Unit] = eval("window.refreshShadowRoots()").unit

  def windowState(state: WindowState): Task[Unit] = for {
    window <- this.window
    _ <- send(
      method = "Browser.setWindowBounds",
      params = obj(
        "windowId" -> window.windowId,
        "bounds" -> obj(
          "windowState" -> state.name
        )
      )
    )
  } yield ()

  def waitForCondition(condition: Task[Boolean],
                       cycle: FiniteDuration = 250.millis,
                       timeout: FiniteDuration = 1.hour,
                       start: Long = System.currentTimeMillis()): Task[Boolean] = condition.flatMap {
    case true => Task.pure(true)
    case false =>
      val elapsed = System.currentTimeMillis() - start
      if (elapsed > timeout.toMillis) {
        Task.pure(false)
      } else {
        Task.sleep(cycle).flatMap(_ => waitForCondition(condition, cycle, timeout, start))
      }
  }

  /** Wait for the page to load; fails with the [[SessionClosedException]] once the session closes, since a closed
    * session never loads. */
  def waitForLoaded(cycle: FiniteDuration = 250.millis,
                    timeout: FiniteDuration = 5.minutes): Task[Boolean] = waitForCondition(Task {
    closed.foreach(c => throw c.exception)
    loaded()
  }, cycle, timeout)

  def waitForDetach(cycle: FiniteDuration = 1.second): Task[Boolean] = waitForCondition(Task(!attached()), cycle, 7.days)

  private def createTarget(url: String): Task[String] = send(
    method = "Target.createTarget",
    params = obj(
      "url" -> url
    )
  ).map { response =>
    response.result("targetId").asString
  }

  private def closeTarget(targetId: String): Task[Boolean] = send(
    method = "Target.closeTarget",
    params = obj(
      "targetId" -> targetId
    )
  ).map { response =>
    response.result("success").asBoolean
  }

  private def attachToTarget(targetId: String): Task[String] = send(
    method = "Target.attachToTarget",
    params = obj(
      "targetId" -> targetId,
      "flatten" -> true
    )
  ).map { response =>
    response.result("sessionId").asString
  }

  def disconnect(): Task[Unit] = Task(ws.disconnect())

  /** Register cleanup to run in [[dispose]] (LIFO order), after the session has closed: a hook cannot send CDP
    * requests. Features holding external resources tied to this browser (e.g. a streaming pipeline capturing its
    * display) register here so `withBrowser` cleanup stays automatic. Hook failures are logged and don't block
    * disposal. */
  def onDispose(task: Task[Unit]): Unit = disposalHooks.addFirst(task)

  /** Close the session first, so a request pending or sent from here on fails with a [[SessionClosedException]]
    * ([[SessionCloseCause.Disposed]]) instead of waiting; then run the [[onDispose]] hooks, disconnect, and end the
    * process (deleting a [[RoboBrowserConfig.freshProfile]] profile once it has exited) and display. */
  def dispose(): Task[Unit] = {
    import scala.jdk.CollectionConverters._
    val hooks = disposalHooks
      .asScala
      .toList
      .map(_.handleError(t => Task(scribe.warn(s"Disposal hook failed: ${t.getMessage}"))))
    Task(closeSession(SessionCloseCause.Disposed, "browser disposed"))
      .flatMap(_ => hooks.tasks)
      .flatMap(_ => disconnect())
      .map { _ =>
        process.foreach { p =>
          p.destroy()
        }
        if (freshProfile) RoboBrowser.removeProfile(userDataDir, process)
      }
      .flatMap(_ => virtualDisplay.map(_.dispose()).getOrElse(Task.unit))
  }
}

object RoboBrowser {
  var NavigateRetries: Int = 3

  def withBrowser[Return](config: RoboBrowserConfig = RoboBrowserConfig())
                         (forge: Forge[RoboBrowser, Return]): Task[Return] = apply(config).flatMap { browser =>
    forge(browser).guarantee {
      browser.dispose()
    }
  }

  def apply(config: RoboBrowserConfig = RoboBrowserConfig()): Task[RoboBrowser] = config.virtualDisplay match {
    case Some(vd) => DisplayAllocator.allocate(vd).flatMap { display =>
      launch(config, Some(display)).handleError { t =>
        display.dispose().flatMap(_ => Task.error(t))
      }
    }
    case None => launch(config, None)
  }

  /** Derive the launch config for a browser bound to a virtual display: headful
    * kiosk mode filling the display exactly, so viewport pixels == display
    * pixels (identity coordinate mapping for capture-based streaming). */
  private[robobrowser] def deriveDisplayConfig(config: BrowserConfig, display: VirtualDisplay): BrowserConfig = {
    if (config.headless) {
      scribe.info("virtualDisplay is set: overriding headless=false so the browser renders to the display")
    }
    val scaleFactor = config.forceDeviceScaleFactor match {
      case None => Some(1)
      case other =>
        if (!other.contains(1)) {
          scribe.warn(s"forceDeviceScaleFactor=$other with a virtual display: stream consumers must scale input coordinates accordingly")
        }
        other
    }
    config.copy(
      headless = false,
      kiosk = true,
      // Wayland desktops: Chrome's ozone auto-detection would follow the inherited
      // WAYLAND_DISPLAY and ignore DISPLAY entirely, rendering to the real desktop
      ozonePlatform = Some("x11"),
      windowPosition = Some((0, 0)),
      windowSize = Some((display.width, display.height)),
      forceDeviceScaleFactor = scaleFactor,
      env = config.env + ("DISPLAY" -> display.displayName)
    )
  }

  private def launch(config: RoboBrowserConfig, display: Option[VirtualDisplay]): Task[RoboBrowser] =
    Task(Option.when(config.freshProfile)(Files.createTempDirectory("robobrowser-profile-").toFile)).flatMap { fresh =>
      launchWith(config, display, fresh).handleError { t =>
        // A failure before Chrome started; one after it ended the process and removed the profile already.
        Task(fresh.foreach(removeProfile(_, None))).flatMap(_ => Task.error(t))
      }
    }

  private def launchWith(config: RoboBrowserConfig, display: Option[VirtualDisplay], fresh: Option[java.io.File]): Task[RoboBrowser] = for {
    browser <- Task(config.browser.resolvePort())
    // A fresh profile is this launch's own; otherwise a unique user data dir per instance avoids Chrome's
    // SingletonLock conflict
    baseConfig = fresh match {
      case Some(dir) => config.browserConfig.copy(userDataDir = dir)
      case None if config.browser.port == 0 =>
        config.browserConfig.copy(userDataDir = BrowserConfig.resolveDataDir(s"instance-${browser.port}"))
      case None => config.browserConfig
    }
    product <- Task(UserAgent.product(browser))
    // Headless Chrome names itself "HeadlessChrome" in its User-Agent; the ordinary browser's is set at launch so
    // every request from every target (popups and workers included) carries it.
    identified = baseConfig.userAgent match {
      case None => product.filter(_.chromiumVersioned).flatMap(_.major) match {
        case Some(major) => baseConfig.copy(userAgent = Some(UserAgent.ordinary(major)))
        case None => baseConfig
      }
      case Some(_) => baseConfig
    }
    browserConfig = display match {
      case Some(d) => deriveDisplayConfig(identified, d)
      case None => identified
    }
    _ <- Task(browserConfig.prepareUserDataDir())
    // the port Chrome really bound (`launchBound`: one chosen free can be taken by another process before Chrome binds it)
    launched <- BrowserLauncher.launchBound(config.browser, browser, browserConfig)
    (bound, process) = launched
    // A launch that fails, or is cancelled, once Chrome is running leaves no browser for anyone to dispose: the
    // process is ended here, or it outlives the launch with its display.
    rb <- connected(config, browserConfig, bound, product, process, display).handleError { t =>
      Task { endProcess(process); fresh.foreach(removeProfile(_, Some(process))) }.flatMap(_ => Task.error(t))
    }
  } yield rb

  private def connected(config: RoboBrowserConfig,
                        browserConfig: BrowserConfig,
                        browser: Browser,
                        product: Option[UserAgent.Product],
                        process: Process,
                        display: Option[VirtualDisplay]): Task[RoboBrowser] = for {
    _ <- Task.sleep(500.millis)   // Give the browser time to launch
    tabResults <- CDP.query(browser)
    webSocketUrl = tabResults.head.webSocketDebuggerUrl
    _ <- logger.info(s"Connecting to WebSocket: $webSocketUrl")
    webSocket <- CDP.connect(webSocketUrl)
    rb = new RoboBrowser(webSocket, Some(process), display, browserConfig.userDataDir, config.freshProfile)
    existingTab = config.tabSelector.select(tabResults)
    _ <- existingTab match {
      case Some(tab) => rb.attachToTarget(tab.id).map { sessionId =>
        rb.targetId = tab.id
        rb.sessionId = sessionId
      }
      case None => for {
        targetId <- rb.createTarget("about:blank")
        sessionId <- rb.attachToTarget(targetId)
      } yield {
        rb.targetId = targetId
        rb.sessionId = sessionId
      }
    }
    // The launch flag covers only the string; the client hints still name "HeadlessChrome" until overridden here.
    // A browser whose version couldn't be read at launch reports its own, unheadlessed.
    userAgent <- browserConfig.userAgent match {
      case Some(ua) => Task.pure(ua)
      case None => rb.send(method = "Browser.getVersion").map(r => UserAgent.unheadless(r.result("userAgent").asString))
    }
    _ <- rb.setUserAgent(userAgent, UserAgent.metadata(userAgent, product))
    _ <- rb.enablePage.when(config.enablePageEvents)
    _ <- rb.enableRuntime.when(config.enableRuntime)
    _ <- rb.enableLifecycleEvents.when(config.enableLifecycleEvents)
    _ <- rb.enableDOM.when(config.enableDOMEvents)
    _ <- rb.enableNetworkEvents.when(config.enableNetworkEvents)
    _ <- browserConfig.proxyCredentials match {
      case Some((u, p)) => rb.enableProxyAuth(u, p)
      case None => Task.unit
    }
  } yield rb

  /** End a browser process; the processes it started exit with it. */
  private def endProcess(process: Process): Unit = process.destroy()

  /** Delete a fresh profile, once the browser `process` (already ended) has exited — at most 10 s on — so Chrome is
    * not writing into it. Best effort: what cannot be deleted is logged. */
  private[robobrowser] def removeProfile(dir: java.io.File, process: Option[Process]): Unit = {
    val deadline = System.currentTimeMillis() + 10000L
    while (process.exists(_.isAlive()) && System.currentTimeMillis() < deadline) Thread.sleep(50)
    def delete(): Boolean = scala.util.Try {
      if (Files.exists(dir.toPath)) {
        val s = Files.walk(dir.toPath)
        try s.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
        finally s.close()
      }
    }.isSuccess && !Files.exists(dir.toPath)
    // Chrome's helpers can still be closing files in it just after the browser exits.
    if (!delete() && { Thread.sleep(500); !delete() }) scribe.warn(s"Fresh profile $dir could not be deleted")
  }
}
