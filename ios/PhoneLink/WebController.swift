import SwiftUI
import WebKit

/// 承载网页控制台，并提供与 Android 外壳同名的 window.PhoneLinkNative。
@MainActor
final class WebController: NSObject, WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler {
    private static let handlerName = "phonelink"
    let webView: WKWebView
    private var callActive = false

    override init() {
        let configuration = WKWebViewConfiguration()
        configuration.allowsInlineMediaPlayback = true
        configuration.mediaTypesRequiringUserActionForPlayback = []
        webView = WKWebView(frame: .zero, configuration: configuration)
        super.init()
        configuration.userContentController.add(self, name: Self.handlerName)
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = true
        webView.isOpaque = false
        webView.backgroundColor = .clear
        webView.scrollView.bounces = false
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        #if DEBUG
        if #available(iOS 16.4, *) { webView.isInspectable = true }
        #endif
    }

    private var config: ClientConfig { AppModel.shared.config }

    func open(path: String, hostId: String? = nil, autoAnswer: Bool = false) {
        let config = config
        guard let url = config.webURL(path: path, hostId: hostId, autoAnswer: autoAnswer), let origin = config.originURL else { return }
        // 整页加载会断开正在进行的通话，通话中只做站内跳转。
        if callActive {
            let target = config.webURL(path: path).map { $0.path + ($0.query.map { "?\($0)" } ?? "") } ?? "/"
            webView.callAsyncJavaScript(
                "history.pushState(null, '', target); dispatchEvent(new PopStateEvent('popstate'));",
                arguments: ["target": target], in: nil, in: .page
            )
            return
        }
        installBridge()
        var properties: [HTTPCookiePropertyKey: Any] = [
            .name: "phonelink_session", .value: config.token, .path: "/", .domain: origin.host ?? "",
            .maximumAge: "31536000", .sameSitePolicy: HTTPCookieStringPolicy.sameSiteLax,
        ]
        if origin.scheme == "https" { properties[.secure] = "TRUE" }
        guard let cookie = HTTPCookie(properties: properties) else { return }
        webView.configuration.websiteDataStore.httpCookieStore.setCookie(cookie) { [webView] in
            webView.load(URLRequest(url: url))
        }
    }

    func reset() {
        setCallActive(false)
        webView.stopLoading()
        let store = webView.configuration.websiteDataStore.httpCookieStore
        store.getAllCookies { cookies in
            for cookie in cookies where cookie.name == "phonelink_session" { store.delete(cookie) }
        }
        webView.loadHTMLString("", baseURL: nil)
    }

    // MARK: - JS Bridge

    private var statusJSON: String {
        let model = AppModel.shared
        let payload: [String: Any] = [
            "enabled": model.config.keepAliveEnabled,
            "connected": model.connected,
            "statusText": model.statusText,
            "versionName": AppModel.version,
            "origin": model.config.origin,
            "username": model.config.username,
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: payload) else { return "{}" }
        return String(decoding: data, as: UTF8.self)
    }

    /// WKWebView 没有同步返回值的桥接，读取类方法返回注入时的状态快照，变化时由 pushStatus 更新。
    /// 不提供免提接口：网页通话的音频会话属于 WebKit 进程，App 无法切换其路由，网页会据此隐藏免提按钮。
    private func installBridge() {
        let source = """
        (() => {
          if (location.origin !== \(Self.jsString(config.origin))) return;
          let state = \(statusJSON);
          const post = (method, value) => window.webkit.messageHandlers.\(Self.handlerName).postMessage({ method, value });
          window.__phonelinkNativeUpdate = next => {
            state = next;
            window.__phonelinkNativeStatus?.(next);
          };
          window.PhoneLinkNative = {
            isNative: () => true,
            getPlatform: () => 'ios',
            getVersionName: () => state.versionName,
            getOrigin: () => state.origin,
            getUsername: () => state.username,
            isKeepAliveEnabled: () => state.enabled,
            isKeepAliveConnected: () => state.connected,
            getKeepAliveStatus: () => state.statusText,
            setKeepAliveEnabled: value => post('setKeepAliveEnabled', value),
            openSettings: () => post('openSettings'),
            logout: () => post('logout'),
            setTheme: value => post('setTheme', value),
            setCallAudioActive: value => post('setCallAudioActive', value),
          };
        })();
        """
        let controller = webView.configuration.userContentController
        controller.removeAllUserScripts()
        controller.addUserScript(WKUserScript(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    }

    private static func jsString(_ value: String) -> String {
        guard let data = try? JSONEncoder().encode(value) else { return "\"\"" }
        return String(decoding: data, as: UTF8.self)
    }

    func pushStatus() {
        guard config.isReady else { return }
        installBridge() // 网页自行刷新时也能拿到最新快照
        webView.evaluateJavaScript("window.__phonelinkNativeUpdate?.(\(statusJSON));")
    }

    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.frameInfo.isMainFrame, let url = message.frameInfo.request.url, isOwnOrigin(url),
              let body = message.body as? [String: Any], let method = body["method"] as? String else { return }
        let model = AppModel.shared
        switch method {
        case "setKeepAliveEnabled": model.setKeepAlive(body["value"] as? Bool ?? false)
        case "openSettings": model.showSettings = true
        case "logout": model.signOut()
        case "setTheme": model.setTheme(body["value"] as? String ?? "")
        case "setCallAudioActive": setCallActive(body["value"] as? Bool ?? false)
        default: break
        }
    }

    /// 自动锁屏会让网页麦克风静音，通话期间保持亮屏。
    private func setCallActive(_ active: Bool) {
        callActive = active
        UIApplication.shared.isIdleTimerDisabled = active
    }

    // MARK: - WebKit

    private func isOwnOrigin(_ url: URL) -> Bool {
        ClientConfig.normalizeOrigin(url.absoluteString) == config.origin
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async -> WKNavigationActionPolicy {
        guard let url = action.request.url, action.targetFrame?.isMainFrame != false else { return .allow }
        if url.scheme == "about" || isOwnOrigin(url) { return .allow }
        await UIApplication.shared.open(url)
        return .cancel
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        setCallActive(false)
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if (error as NSError).code == NSURLErrorCancelled { return }
        let message = error.localizedDescription
            .replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "<", with: "&lt;")
        webView.loadHTMLString("""
        <meta name="viewport" content="width=device-width">
        <body style="font:16px -apple-system;background:#0B1120;color:#e2e8f0;text-align:center;padding:35vh 24px 0">
        <p>无法打开控制台</p><p style="color:#94a3b8;font-size:14px">\(message)</p>
        <a href="\(config.origin)/" style="color:#38bdf8">重试</a></body>
        """, baseURL: nil)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        setCallActive(false)
        if config.isReady { open(path: "/") }
    }

    func webView(_ webView: WKWebView, decideMediaCapturePermissionsFor origin: WKSecurityOrigin,
                 initiatedBy frame: WKFrameInfo, type: WKMediaCaptureType) async -> WKPermissionDecision {
        guard frame.isMainFrame, type == .microphone, origin.host == config.originURL?.host else { return .deny }
        return .grant
    }

    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let url = action.request.url { UIApplication.shared.open(url) }
        return nil
    }
}

struct WebConsole: UIViewRepresentable {
    let controller: WebController
    func makeUIView(context: Context) -> WKWebView { controller.webView }
    func updateUIView(_ view: WKWebView, context: Context) {}
}
