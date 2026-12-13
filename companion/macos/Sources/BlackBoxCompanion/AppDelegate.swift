import AppKit
import WebKit

/// What differs between the real shell and the `--click-through` run. Everything else (panel, bridge
/// handler, UI and navigation delegates) is the same code path.
struct ShellEnvironment {
    var sizeStore: PanelSizeStore
    var panelAutosaveName: String?
    var websiteDataStore: WKWebsiteDataStore
    /// Where an http(s) link the shell decided to open externally goes.
    var openExternal: (URL) -> Void
    var onLaunched: ((AppDelegate) -> Void)?
    var onBridgeMessage: ((BridgeMessage) -> Void)?
    /// Runs the shell's retry and readiness timers; a test can compress time here.
    var schedule: (TimeInterval, DispatchWorkItem) -> Void = { delay, work in
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
    }
    var onRetryScheduled: ((TimeInterval) -> Void)?

    static func live() -> ShellEnvironment {
        ShellEnvironment(
            sizeStore: UserDefaultsPanelSizeStore(),
            panelAutosaveName: CompanionPanel.defaultAutosaveName,
            websiteDataStore: .default(),
            openExternal: { NSWorkspace.shared.open($0) }
        )
    }
}

// WebKit owns registered handlers for the lifetime of its content controller.
private final class WeakScriptMessageHandler: NSObject, WKScriptMessageHandler {
    private weak var receiver: WKScriptMessageHandler?

    init(_ receiver: WKScriptMessageHandler) {
        self.receiver = receiver
    }

    func userContentController(
        _ controller: WKUserContentController, didReceive message: WKScriptMessage
    ) {
        receiver?.userContentController(controller, didReceive: message)
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate, WKScriptMessageHandler, WKUIDelegate, WKNavigationDelegate {
    private let options: Options
    private let environment: ShellEnvironment
    private var sizeStore: PanelSizeStore { environment.sizeStore }
    private(set) var statusItem: NSStatusItem!
    private(set) var panel: CompanionPanel!
    private(set) var webView: WKWebView!
    private var toggleItem: NSMenuItem!
    private var currentMode = "mini"
    // Active while a bridge mode message is driving the panel's frame, so the resize notification it
    // triggers is not mistaken for — and does not overwrite — a manual resize. A counter (not a
    // single flag) because two mode messages can overlap within the grace period.
    private var resizeGuard = ProgrammaticResizeGuard()
    // Counts consecutive failed loads (server down at launch, mid-`mvn package`/`launchctl kickstart`
    // 500s, a WebContent process crash, a 2xx page that never sends `state`) so retries back off
    // instead of hammering the server. Reset only when a load proves itself alive (its first bridge
    // `state`), not on didFinish: a blank 2xx page finishes every time and would never back off.
    private var retryAttempt = 0
    private var pendingRetry: DispatchWorkItem?
    // Whether the page has sent a bridge `state` message since its most recent commit; a load can
    // didFinish (2xx main-frame response) while never actually rendering (broken JS bundle, blank
    // error page), so readinessCheck below still needs to catch it after a grace period.
    private var readiness = PageReadinessTracker()
    // The most recently started navigation; callbacks for any other (superseded) navigation are
    // ignored so a late one cannot reset readiness or schedule a retry.
    private var currentNavigation: WKNavigation?
    private var readinessCheck: DispatchWorkItem?
    private static let readinessTimeout: TimeInterval = 10
    // Set right before rejecting a non-2xx main-frame response in decidePolicyFor navigationResponse,
    // which already calls handleLoadFailure() itself; consumed by the next didFail/
    // didFailProvisionalNavigation so that callback's own error (if WebKit delivers one for the same
    // cancelled navigation) does not schedule a second, redundant retry.
    private var didRejectCurrentNavigationResponse = false

    init(options: Options, environment: ShellEnvironment = .live()) {
        self.options = options
        self.environment = environment
        super.init()
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)

        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = environment.websiteDataStore
        configuration.userContentController.add(WeakScriptMessageHandler(self), name: "companion")
        // DraggableWebView (not plain WKWebView) so isMovableByWindowBackground below actually works;
        // see its doc comment.
        webView = DraggableWebView(frame: .zero, configuration: configuration)
        webView.uiDelegate = self
        webView.navigationDelegate = self
        WebViewTransparency.apply(to: webView)

        panel = CompanionPanel(contentSize: NSSize(width: 132, height: 36), autosaveName: environment.panelAutosaveName)
        panel.contentView = webView
        NotificationCenter.default.addObserver(self, selector: #selector(panelDidResize), name: NSWindow.didResizeNotification, object: panel)

        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        statusItem.button?.title = StatusTitle.render(pulse: .connecting, unseen: 0)
        let menu = NSMenu()
        toggleItem = NSMenuItem(title: "Hide Companion", action: #selector(togglePanel), keyEquivalent: "")
        toggleItem.target = self
        menu.addItem(toggleItem)
        let open = NSMenuItem(title: "Open Black Box", action: #selector(openBlackBox), keyEquivalent: "")
        open.target = self
        menu.addItem(open)
        // A manual escape hatch: a launch-time failure or a stuck retry loop is otherwise recoverable
        // only by quitting and relaunching.
        let reload = NSMenuItem(title: "Reload", action: #selector(reloadNow), keyEquivalent: "")
        reload.target = self
        menu.addItem(reload)
        menu.addItem(.separator())
        menu.addItem(NSMenuItem(title: "Quit", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q"))
        statusItem.menu = menu

        webView.load(URLRequest(url: options.url))
        panel.orderFrontRegardless()
        environment.onLaunched?(self)
    }

    @objc private func togglePanel() {
        if panel.isVisible {
            panel.orderOut(nil)
            toggleItem.title = "Show Companion"
        } else {
            panel.orderFrontRegardless()
            toggleItem.title = "Hide Companion"
        }
    }

    @objc private func openBlackBox() {
        guard var components = URLComponents(url: options.url, resolvingAgainstBaseURL: false) else { return }
        components.path = "/"
        components.query = nil
        if let url = components.url { environment.openExternal(url) }
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let parsed = BridgeMessage.parse(message.body) else { return }
        defer { environment.onBridgeMessage?(parsed) }
        switch parsed {
        case let .state(pulse, unseen):
            // Only the first `state` of a committed load is proof of recovery; repeats from an
            // already-ready page (including one kept alive after a rejected retry) are not.
            if readiness.isStale {
                retryAttempt = 0
                pendingRetry?.cancel()
                pendingRetry = nil
            }
            readiness.receivedState()
            readinessCheck?.cancel()
            readinessCheck = nil
            statusItem.button?.title = StatusTitle.render(pulse: pulse, unseen: unseen)
        case let .mode(name, width, height):
            applyMode(name: name, pageDefault: CGSize(width: width, height: height))
        }
    }

    // Prefers the user's remembered manual size for `name` over the page's own default, so a hand
    // resize survives the next level change.
    private func applyMode(name: String, pageDefault: CGSize) {
        currentMode = name
        let target = PanelSizeMemory.resolvedSize(mode: name, pageDefault: pageDefault, store: sizeStore)
        let screen = panel.screen?.visibleFrame ?? NSScreen.main?.visibleFrame ?? panel.frame
        let frame = PanelGeometry.frame(resizing: panel.frame, to: target, within: screen)
        resizeGuard.begin()
        panel.setFrame(frame, display: true, animate: true)
        // setFrame(animate: true) resizes over a short animation; hold the guard past it so the
        // notifications it fires are not recorded as a manual resize. A second mode message that
        // arrives before this fires holds its own begin()/end() pair, so the guard stays active
        // until every overlapping animation's grace period has elapsed.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { [weak self] in
            self?.resizeGuard.end()
        }
    }

    @objc private func panelDidResize(_ notification: Notification) {
        PanelSizeMemory.recordResize(panel.frame.size, forMode: currentMode, programmatic: resizeGuard.isActive, store: sizeStore)
    }

    // target="_blank" links open in the default browser instead of inside the panel. Only
    // http/https ever reach NSWorkspace; anything else is ignored rather than shelled out to.
    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        let url = navigationAction.request.url
        if LinkPolicy.isAllowedScheme(url), let url { environment.openExternal(url) }
        return nil
    }

    // A same-window navigation away from the companion origin (no target="_blank") opens externally
    // instead of replacing the companion page inside the panel.
    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        let url = navigationAction.request.url
        guard navigationAction.targetFrame?.isMainFrame == true, LinkPolicy.isExternalNavigation(to: url, from: options.url) else {
            decisionHandler(.allow)
            return
        }
        if LinkPolicy.isAllowedScheme(url), let url { environment.openExternal(url) }
        decisionHandler(.cancel)
    }

    // WebKit treats an HTTP error response as a *successful* navigation — didFinish fires below, not
    // didFail — so a 500 for /companion (server down at launch, or mid `mvn package` /
    // `launchctl kickstart` restart) or a failed JS asset otherwise left the panel blank and the
    // menubar stuck on "connecting" forever. Reject a non-2xx main-frame response here instead.
    func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse, decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        if let http = navigationResponse.response as? HTTPURLResponse,
           LoadFailurePolicy.isFailureResponse(statusCode: http.statusCode, isMainFrame: navigationResponse.isForMainFrame) {
            didRejectCurrentNavigationResponse = true
            decisionHandler(.cancel)
            handleLoadFailure()
            return
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        currentNavigation = navigation
    }

    // Commit, not provisional start, is when the new document replaces the old one: until then the
    // old page is still live and its `state` messages must not count as proof for this load. A
    // rejected non-2xx response never commits, so it leaves readiness alone.
    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        guard isCurrent(navigation) else { return }
        readiness.loadStarted()
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard isCurrent(navigation) else { return }
        // A pending retry is left alone: only a `state` proof cancels it. A failure reported while
        // this load was still in flight (a WebContent termination) would otherwise be forgotten,
        // leaving the menubar disconnected with nothing scheduled to recover it.
        // The page may already have sent `state` before its load event (an inline script while an
        // image is still loading); that proof stands and needs no grace period.
        if readiness.isStale { scheduleReadinessCheck() }
    }

    private func isCurrent(_ navigation: WKNavigation?) -> Bool {
        navigation == nil || navigation === currentNavigation
    }

    // Even a genuine 2xx main-frame response can render nothing (a broken JS bundle, a blank error
    // page from a proxy in front of the server): didFinish fires and the bridge never sends a
    // `state` message. Give the page a grace period to prove itself alive before treating a
    // silently-blank load the same as a real failure.
    private func scheduleReadinessCheck() {
        readinessCheck?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.readiness.isStale else { return }
            self.handleLoadFailure()
        }
        readinessCheck = work
        environment.schedule(Self.readinessTimeout, work)
    }

    // The server can be down at launch, or return 500s for the SPA's own assets mid `mvn package` /
    // `launchctl kickstart -k` cycle. With no handler at all here the panel — transparent, so a
    // failed load renders as nothing — and the menubar (stuck on the connecting glyph, since it only
    // ever updates from a bridge `state` message the page never got to send) both looked fine while
    // being silently dead, recoverable only by quitting and relaunching.
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        guard isCurrent(navigation) else { return }
        handleNavigationError(error)
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        guard isCurrent(navigation) else { return }
        handleNavigationError(error)
    }

    private func handleNavigationError(_ error: Error) {
        if didRejectCurrentNavigationResponse {
            // Already handled explicitly by decidePolicyFor navigationResponse above; WebKit's own
            // failure callback for that same cancelled navigation (if it delivers one at all) must
            // not schedule a second, redundant retry.
            didRejectCurrentNavigationResponse = false
            return
        }
        // reloadNow() cancelling a load already in flight (a manual Reload, or the retry timer
        // firing again before a slow prior attempt settled) surfaces here as NSURLErrorCancelled —
        // the shell cancelling itself on purpose, not a real failure. Flipping to disconnected and
        // scheduling another retry for it would be wrong on both counts.
        if LoadFailurePolicy.isIgnorableError(error) { return }
        handleLoadFailure()
    }

    // WebKit's WebContent process can be killed independently of the app (memory pressure, a helper
    // crash); without this, the page's JS — and so its bridge `state` messages — stops, leaving the
    // panel blank and the menubar frozen at its last pulse, which reads as quiet or live rather than
    // disconnected.
    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        handleLoadFailure()
    }

    private func handleLoadFailure() {
        readinessCheck?.cancel()
        readinessCheck = nil
        statusItem.button?.title = StatusTitle.render(pulse: .disconnected, unseen: 0)
        scheduleRetry()
    }

    private func scheduleRetry() {
        pendingRetry?.cancel()
        let delay = LoadRetryPolicy.delay(forAttempt: retryAttempt)
        retryAttempt += 1
        let work = DispatchWorkItem { [weak self] in self?.reloadNow() }
        pendingRetry = work
        environment.onRetryScheduled?(delay)
        environment.schedule(delay, work)
    }

    @objc private func reloadNow() {
        pendingRetry?.cancel()
        pendingRetry = nil
        readinessCheck?.cancel()
        readinessCheck = nil
        didRejectCurrentNavigationResponse = false
        webView.load(URLRequest(url: options.url))
    }
}
