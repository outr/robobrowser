# RoboBrowser local execution

The website executes once, in the frontend browser. Native JavaScript, DOM, canvas and media operate in that document. A resource gateway maps upstream origins and maintains cookies; an authenticated agent relay controls the same live document. The frontend must remain connected for agent execution.

The DOM-projection renderer, screenshot fallback and dual-copy mode were removed in **2.5.0-SNAPSHOT**. The artifact and Scala package retain the historical `robobrowser-mirror` / `robobrowser.mirror` names. The old `LocalMirrorBackend`, `MirrorDemoServer`, projection/control protocol and viewer resources are no longer available. Generic Chrome/CDP utilities remain in `robobrowser-core` and `robobrowser-cdp` independently.

## Try it

```bash
scripts/mirror-demo start
```

The managed demo stays on port **8898**, now with local execution at `/`. Use the printed capability URL. `/execution` is an alias for the same UI. `restart` replaces only the managed demo; it disconnects its sessions. A named profile retains gateway cookies and origin mappings. The demo server no longer starts a headless copy of the website.

## API and application boundary

`ExecutionServer` is the loopback-only development HTTP server. `ExecutionGateway` owns sessions, mapped resource requests, cookies, network policy, WebSocket relay and profile leases. `ExecutionAgentRelay` serializes commands to the frontend and enforces document epochs and bounded retry deduplication. `execution.js` is the trusted parent shell; `execution-bridge.js` runs in the website frame. Control credentials remain outside the website origin.

Publish the local snapshot with `sbt 'publishLocal'`. Depend on:

```scala
"com.outr" %% "robobrowser-mirror" % "2.5.4-SNAPSHOT"
```

The gateway accepts `HttpExchange` and defaults to `<origin-key>.<session-id>.localhost:<port>`. Version 2.5.1-SNAPSHOT adds configurable public origins, including single-label HTTPS domains. Applications must supply authenticated transport and request admission. A global development bearer token is not a multi-user authorization system. Applications own user/workspace/client routing, secret access, human-verification UI and lifecycle policy; RoboBrowser has no application-specific allocation rules.

Supported document operations include read/state, click/type/scroll/eval, files, frames/windows and child commands. These use DOM APIs and synthetic events, not CDP trusted input. A disconnected executor cannot act. After navigation, commands must use the newly attached document epoch. Retrying a possibly applied action with a new ID can duplicate it; preserve request IDs and handle uncertain outcomes explicitly.

## State and limits

Gateway profiles persist cookies, origin mappings and acknowledged Web Storage/IndexedDB checkpoints. Website code still uses native frontend storage while running; a fresh frontend restores the saved checkpoint before website scripts execute. This is a gateway profile, not a remote Chrome profile. Named profiles are exclusively leased; sharing one profile across multiple independent execution sessions requires an application lifecycle extension. Closing the frontend does not transfer running JavaScript into remote Chrome.

Public-page compatibility and fixture success do not establish real-account authentication, CAPTCHA compatibility, arbitrary origin-sensitive APIs, DRM, or hardware permissions. There is no automatic headless/projection fallback. Media codec recovery requires its existing ffmpeg/ffprobe and sandbox dependencies; Chrome is needed for browser acceptance, not to run the gateway itself.

## Verification

```bash
scripts/execution-acceptance --public --endurance-seconds 60
```

This runs the current unit/browser suites, including rejection of retired routes and dual-copy mode, profile/cookie persistence, forms/files, frames/popups, shadow DOM, sockets, media recovery, handshake races, focus and single-action retries. Evidence is retained under `.robobrowser-demo/execution-acceptance/`. `scripts/execution-live-check.mjs` separately checks the managed demo using a disposable frontend.

See [current readiness](../EXECUTION_READINESS.md). Earlier projection benchmark and implementation documents are historical, not evidence for the current integration.


## Storage checkpoints

With a named persistent profile, the gateway saves origin-scoped localStorage, sessionStorage namespaces and IndexedDB checkpoints. IndexedDB export includes versions, object stores, key paths, indexes, records and auto-increment positions (including deleted high keys). Structured values include dates, regular expressions, maps, sets, cycles, BigInt, array buffers/views, blobs and files. Nonportable structured values such as nonextractable CryptoKeys are not silently converted: checkpoint failure is reported and local data remains pending. Cache Storage and service-worker registrations are not part of these checkpoints.

The document loads through a restore barrier, then its original scripts run. Ordinary writes are debounced; committed read/write transactions and schema changes schedule an IndexedDB checkpoint. Toolbar navigation and Close await a flush. A native browser reload can recover pending data from the existing frontend's storage. A fresh frontend can restore only the last **acknowledged** gateway checkpoint: killing the frontend/device before synchronization finishes can still lose unacknowledged changes. Closing the viewer does not keep website execution running.

The aggregate checkpoint budget is 12 MiB per execution profile, within the existing 16 MiB profile-file limit. Quota, transport, blocked restoration and concurrent-writer conflicts are explicit failures; a stale snapshot cannot silently replace a newer server revision. There is no general merge of independently modified IndexedDB databases across devices. Snapshotting large or frequently mutated databases costs time and bandwidth; this is bounded checkpoint synchronization, not a continuous database replication engine.

Each origin's checkpoint may be up to 12 MiB, and a profile holds up to 512 MiB of them (2.5.8; before, 12 MiB was the whole profile's, so a workspace's saves all failed once its sites added up). Past that ceiling the saved copies of the origins used least recently (written or read) are dropped until the new one fits, never the origin being written; a dropped site's next save is answered 409 at revision 0 and its page writes its own storage again. Each origin's copy is a file of its own beside the profile (2.5.9, `<profile>.storage/<sha-256 of the origin>.json`, 0600 in a 0700 folder) with a small `index.json` (each origin's revision, size and when it was last used); a save writes its origin's file and the index, each to a temporary file moved into place, never the whole profile. A profile from before is moved there once as it is opened, and written without its `storage` field.

A storage failure never takes the page (2.5.7). The page is written and runs whatever the gateway answers; restored or not is said quietly: a console warning, the window event `robobrowser-storage` (and `robobrowser-storage-error`), `__rbStorageSync.status()` (`pending`, `error`, `revision`, `restored`, `syncing`), and the bridge's `{event:'storage', restored, syncing, pending, error}` to its controller as it connects and on every change (a frame's marked `frame: true`), for the application to show over the page as it likes. A restore that failed part way checkpoints nothing from that document and leaves the marker as it was, so the next document restores again. A checkpoint that fails stays pending in the page's own storage and is tried again (2 s, doubling to 60 s; one the same data would meet again, 400/413 or a value that cannot be written, after the next change). The gateway answers the storage route in its own terms, never as its proxy 502: a stale revision is 409 with the current one (`{"error", "revision"}`), and the page writes its own storage over it (the newest this browser has; a document that left while its checkpoint was in flight leaves its marker pending at the revision before, which every later load once refused: bestbuy.com, 2026-11-30); too large 413, malformed 400, a profile that could not be written 503.

The trusted document bridge exposes `storageStatus` (pending/error/revision/restored/syncing) and `storageFlush` (await acknowledgement). Applications must forward `/__rb_execution/storage` POST requests and the bootstrap storage script through the same selected-client resource adapter, preserving exact origin checks and body limits. Do not bypass the restore document when adapting HTML responses. Use `spec.ExecutionStorageAcceptance` to verify a restarted gateway plus a completely fresh frontend, not only reloads in an existing browser profile.

## Configurable public origins (2.5.1-SNAPSHOT)

```scala
import robobrowser.mirror.*
val origins = ExecutionOrigins(
  sites = ExecutionOriginAdapter.singleLabel("browse.example.com", "https", None),
  parent = "https://shell.example.com:9443",
  extraFrameAncestors = Seq("https://app.example.com")
)
val gateway = new ExecutionGateway(
  address = "http://127.0.0.1:9000",
  profileDirectory = Some(profileDirectory),
  executionOrigins = Some(origins)
)
```

`address` remains the internal fixture/base address; `parent` is the exact public trusted-controller origin. It may use a different scheme or port from sites. Omit default ports and trailing slashes in parent/ancestor origins. Mapped sites use `<12-hex-key>-<32-hex-session>.browse.example.com`; `None` or `Some(443)` omits the HTTPS port. Nondefault ports are explicit. `nested(domain, scheme, port)` and `localhost(port)` are also provided.

For application-owned layouts, implement `ExecutionOriginAdapter`: `scheme`, `port`, `host(key, session)`, `decode(host): Option[(String,String)]`, `frameSources` and optionally `frameAncestors(session)`. Host mapping must round-trip. CSP sources are HTTP(S) host sources, optionally with a leading wildcard and port. Single-label layouts require a domain wildcard in CSP; request routing and bridge validation still require a registered key in the specific session. Keep mapped sites on an isolated domain, never the application's cookie domain.

Forward the original public `Host` and `Origin` headers through the authenticated tunnel. The gateway uses the configured external scheme even when its connection is plain HTTP behind TLS termination; it does not trust forwarded-proto/host headers. Unknown hosts, wrong ports and unregistered sessions cannot fall through to shell/control routes. The bridge validates newly discovered origins through `POST /__rb_execution/origin`; include this route alongside all existing `/__rb_execution/*` resources. Its registered-origin cache avoids lookups for known frames and media.

`extraFrameAncestors` permits the application to embed the shell and executing pages. It does not grant that application direct bridge control: only `parent` or a registered same-session parent/opener can connect. Use the per-request admission hook described below to authorize resource requests, and authorize every control call before `command`.

Persistent keys/session IDs are unchanged; reopening a named profile uses the new configured domain and restores acknowledged storage. Browser-native state from the old physical origin is not itself migrated. Verify the new origin configuration with `spec.ExecutionOriginsAcceptance` (isolated test TLS certificate and DNS mapping); the full acceptance script includes it.

## No synchronous bridge calls on the hot path (2.5.2-SNAPSHOT)

`document.cookie` is served from a copy kept in the page. The rewritten document carries its origin's script-visible cookies (`config.cookies`: every path, never HttpOnly, Secure only on HTTPS; the document is `no-store`). A read applies path and expiry in the page. A write applies to the copy at once and goes to `POST /__rb_execution/cookies` (`{path, writes, known}`) asynchronously, in order, one exchange at a time; a bridged fetch, an asynchronous XHR or a document navigation started after it waits for it. The gateway answers each exchange with its copy, which replaces the page's (the writes it has not yet applied laid over it), so a write the jar refuses (over an HttpOnly cookie, a public suffix) is taken back. A bridged response that set cookies carries the calling page's new copy in `X-RB-Cookies` (base64url JSON, exposed to CORS readers; `stale` past 8 KiB), taken before the page sees the response; a socket's open event does the same. Opaque or redirected responses, focus, a page shown from the back-forward cache and a 10 s timer (while read and visible) refresh it asynchronously. Cookies set by subresource loads or other frames reach an existing document's copy only through those refreshes.

A new origin's key is the first 12 hex digits of SHA-256(session + "\n" + origin) (`ExecutionGateway.originKey`, origins spelled as `URL.origin`). The document carries how its sites are spelled (`config.site`, when the adapter names them `prefix + key + suffix`) and the session's remaining origin budget, so the bridge names the mapped site at once and registers the origin with an asynchronous `POST /__rb_execution/maps` (forward it with the other `/__rb_execution/*` routes). A request to a site the gateway does not yet know is held up to 10 s for that registration (64 held at most per session). Without a template, past the budget, or on a key collision the bridge still asks `/__rb_execution/map` synchronously. Keys stored by an earlier version stay as they are. Verify with `spec.ExecutionCookieCopyAcceptance`.

## Per-request admission (2.5.4-SNAPSHOT)

A session's mapped hostname is readable by the page's own scripts, so it is never a credential. `ExecutionGateway(admission = Some(hook))` puts every
request to a site origin to the application's `hook: ExecutionRequest => ExecutionAdmission` before anything else: before the session is looked up, an
origin waited for or a byte fetched (`ExecutionRequest`: the session and origin key the host names, method, path, query, headers, the browser's cookies,
and the `HttpExchange`, so a transport that carries its own decision can set it as an attribute). The answers:

- `Credentialed`: the request carries the application's proof that it comes from the session's frame in its owner's browser (an HttpOnly cookie, a
  one-time entry). Served as before.
- `Anonymous`: admitted on a weaker check, for what a browser sends with no credentials (fonts, `crossorigin="anonymous"`, `credentials: "omit"`,
  a cross-origin `same-origin` fetch; a navigation in a context holding no partitioned cookie, a new window or a download). Asked of the site with no
  cookie, none stored, no `Authorization`; an HTML answer, fetched or navigated to, is the site's own, unrewritten (no origins, cookie copy or bridge) and
  sandboxed by its CSP (an opaque origin, no script: signed out and inert; a download goes through); only `bridge.js`, `storage.js` and `fetch/<mode>` (its mode overridden to none) of the gateway's
  routes (cookies, storage, sockets, origin lookups and registrations, navigation and recovered media answer 403). Someone who learns a hostname and
  passes the weaker check gets an anonymous fetch from the machine, never the profile's logins or storage.
- `Refused(status, reason)`: answered so, nothing fetched. A hook that throws refuses (403).

With no hook every request is served as credentialed and the application must admit at its own boundary (the demo and loopback tests). Sockets
(`/__rb_execution/socket`) and a worker's requests reach the site origin through the same route and are admitted alike. Verify with
`robobrowser.mirror.ExecutionAdmissionSpec`.


## New windows and downloads handed to the shell (2.5.6-SNAPSHOT)

With per-request admission a context the browser opens itself holds none of the application's credentials (a partitioned cookie is the frame's):
a new window, a `target=_blank` link, `window.open`, an `<a download>` link and a download opened by `window.open` would be served anonymously, a page
signed out and inert, a file behind a login its login page. So the bridge can hand them to its controller instead. Once the controller asks
(`port.postMessage({op: 'openPolicy', delegate: true})`, sent like `focusPolicy` after `connected`, passed on to the document's frames), the browser
opens none of these and the controller is sent `{event: 'open', kind, url, local, from}` on the bridge's port:

- `kind: 'window'`: `window.open` (an address, or opened blank and then navigated: it answers a stand-in whose `location` may be set, or null under
  `noopener`; no opener reference is kept), a link or area whose `target` names a new context (`_blank`, or a name no frame of the document has), a
  modified (Ctrl, Meta, Shift) or middle click on any link, and a GET form whose target or submitter's `formtarget` names a new context (its answer's
  address);
- `kind: 'download'`: a link of the document's own origin with `download` (in the document, or never attached to it and clicked by script: the
  Navigation API's `downloadRequest`). A browser ignores `download` across origins, so such a link is followed as the browser follows it.

`url` is the page's original address, `local` its mapped one (on one of the session's site origins, registered as any new origin), `from` the mapped
address of the document asking (a frame's own). A frame's events go up through its parent document's bridge. Left to the browser: `_self`, `_parent`,
`_top` and named frames, a POST form with a target (its body cannot be handed over), `form.submit()` (no event), and anything a page makes itself
(`blob:`, `data:`). The application decides what to do with each: Voidcraft opens a window as a new tab of its own on the same profile and a download
through its own download flow, each with a one-time pass for that address that its admission hook accepts once (docs/robobrowser-requests.md in
Voidcraft). The demo shell lists them in `opens` when opened as `/execution?delegate`. Verify with `spec.ExecutionDelegateAcceptance`.

## Refreshes kept, to the target's mapped site (2.5.11-SNAPSHOT)

A page that sends the browser on with a refresh (an OAuth provider's "Redirecting…" page after its consent, whose answer goes to a command-line sign-in's
loopback `redirect_uri`) keeps doing so: a `<meta http-equiv="refresh">` keeps its delay and points at the target's mapped site (an origin not met yet
through `/__rb_execution/navigate`, as a link does), where every earlier version removed it and the page then did nothing; a `Refresh` response header is
rewritten the same way, and on a rewritten HTML document becomes the document's own meta refresh (the storage script writes the page in, which cancels a
refresh the wrapper's header had started: the target was asked, the page never left). A refresh leaving http(s) or that cannot be read is removed.
`ExecutionGateway.upstreamOf(session, key, millis)` says which origin a session's site stands for, for an embedder deciding before a request is proxied.
`spec.ExecutionConsentRedirectAcceptance` presses Allow on a consent page every way a provider sends its answer on (a form POST answered 302, by a meta
refresh, by a `Refresh` header, by a script's `location.replace`, a `target=_self` form, a fetch then `location.href`, a script-built form,
`window.location`) and checks each lands on the listener's own mapped site with its code.

## A `target=` parameter keeps its `+` (2.5.12-SNAPSHOT)

The gateway's own `navigate?target=` and `fetch/<mode>?target=` addresses write the target as `encodeURIComponent` does (a space `%20`, never `+`) and
read it back with percent escapes only, a `+` kept (`ExecutionGateway.targetParam`/`targetOf`). An embedder's front door that decodes a request's query
and writes it again (`%2B` coming back as `+`) once turned an OAuth answer's `scope=email+openid` into `email openid` when its refresh went through
`navigate`, and the navigation failed "Illegal character in query". `ExecutionTargetParamSpec` reads targets back directly and through such a door;
`spec.ExecutionConsentRedirectAcceptance`'s `allowGoogle` refreshes to an origin the page never named, in Google's answer shape.

## Stale upstream connections (2.5.15-SNAPSHOT)

The gateway retries a bodyless GET or HEAD once when OkHttp reports that it acquired a pooled connection without establishing a new one, and execution fails with an EOF, connection reset or broken pipe before returning response headers. The retry uses a new empty pool, retaining no idle connection after the response closes. It preserves the original request headers, cookies, proxy and network policy; other sessions' connections are not evicted.

A failure on a fresh connection, timeout, cancellation, TLS failure, HTTP error response or interrupted response body is not retried. Neither are methods other than GET/HEAD or requests with bodies. Applications adopting this version should remove their outer stale-connection retry to avoid multiplying attempts. `ExecutionHttpSpec` verifies actual pooled/fresh socket sequences, the gateway response, the one-retry limit and requests that must not be replayed.
