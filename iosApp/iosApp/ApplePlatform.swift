import Foundation
import Network
import UserNotifications
import Darwin
import UIKit
import WebKit
import Security
import UniTrading

final class ApplePlatform: NSObject, NativeLoginPresenter, NativeCredentialStorage, NativeAlertHost, UNUserNotificationCenterDelegate {
    let bridge = NativePlatformBridge()
    let livePnl = AppleLivePnl()
    weak var presentingController: UIViewController?
    private var loginWindow: UINavigationController?
    private let keychain = SessionKeychain(service: "com.unitrading.credentials.v1")
    private let license = KeychainCredentialStorage(SessionKeychain(service: "com.unitrading.license.v1", account: "license"))

    override init() {
        super.init()
        bridge.presenter = self
        bridge.storage = self
        bridge.licenseStorage = license
        bridge.livePnl = livePnl
        bridge.alertStorage = KeychainCredentialStorage(SessionKeychain(service: "com.unitrading.alert.channels.v1", account: "channels"))
        bridge.alertHost = self
        UNUserNotificationCenter.current().delegate = self
    }

    func postNotice(title: String, body: String, result: NativeNoticeResult) {
        let center = UNUserNotificationCenter.current()
        center.requestAuthorization(options: [.alert]) { allowed, _ in
            guard allowed else { result.noticeFinished(accepted: false); return }
            let content = UNMutableNotificationContent()
            content.title = title
            content.body = body
            center.add(UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)) {
                result.noticeFinished(accepted: $0 == nil)
            }
        }
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .list])
    }

    func openMail(hostname: String, port: Int32) -> NativeMailSocket? {
        guard let number = UInt16(exactly: port), let destination = NWEndpoint.Port(rawValue: number) else { return nil }
        return AppleAlertMail(host: hostname, port: destination)
    }

    func open(environment: String, script: String) {
        guard loginWindow == nil, let presenter = presentingController else {
            bridge.finish(cancelled: true)
            return
        }
        let login = TradovateWebLogin(environment: environment, script: script, bridge: bridge)
        let navigation = UINavigationController(rootViewController: login)
        navigation.modalPresentationStyle = .fullScreen
        navigation.isModalInPresentation = true
        loginWindow = navigation
        var active = presenter.viewIfLoaded?.window?.windowScene?.windows.first(where: { $0.isKeyWindow })?.rootViewController ?? presenter
        while let presented = active.presentedViewController { active = presented }
        active.present(navigation, animated: true)
    }

    func close() {
        loginWindow?.dismiss(animated: true)
        loginWindow = nil
    }
    func read() -> NativeStorageResult { keychain.read() }
    func write(value: String) -> NativeStorageResult { keychain.write(value) }
    func clear_() -> NativeStorageResult { keychain.clear() }

    #if DEBUG
    private func reportUI(_ event: String) {
        FileHandle.standardError.write(Data(("NATIVE_UI_SELF_TEST " + event + "\n").utf8))
    }

    // Keep the main queue free while UIKit completes its transitions on slower simulators.
    private func waitForUI(_ failure: String, attempts: Int = 150,
                           until ready: @escaping () -> Bool, then next: @escaping () -> Void) {
        if ready() { next(); return }
        precondition(attempts > 0, failure)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
            self.waitForUI(failure, attempts: attempts - 1, until: ready, then: next)
        }
    }

    // The first key responder can appear before Compose attaches the field.
    // Wait for a live text selection, then check document lengths only.
    private func focusedEditor(in view: UIView) -> UITextInput? {
        if view.isFirstResponder, let editor = view as? UITextInput, editor.selectedTextRange != nil {
            return editor
        }
        for child in view.subviews {
            if let editor = focusedEditor(in: child) { return editor }
        }
        return nil
    }

    private var launchEditor: UITextInput? {
        guard let root = presentingController?.viewIfLoaded else { return nil }
        return focusedEditor(in: root)
    }

    private var inputLength: Int? {
        guard let editor = launchEditor else { return nil }
        return editor.offset(from: editor.beginningOfDocument, to: editor.endOfDocument)
    }

    private func checkActivationInput(step: Int = 0) {
        // Opening the keyboard can replace the initial field with the compact layout.
        // Allow it to settle, then reacquire the live editor for each operation.
        let expected = [0, 3, 2, 3][step]
        waitForUI("Activation field failed at step \(step)", until: { self.inputLength == expected }) {
            DispatchQueue.main.asyncAfter(deadline: .now() + (step == 0 ? 1.5 : 0.4)) {
                guard let editor = self.launchEditor, self.inputLength == expected else {
                    preconditionFailure("Activation editor lost state at step \(step)")
                }
                switch step {
                case 0:
                    self.reportUI("activation editor ready")
                    editor.insertText("221")
                case 1:
                    self.reportUI("activation input received")
                    editor.deleteBackward()
                case 2:
                    self.reportUI("activation character deleted")
                    editor.insertText("0")
                default:
                    self.reportUI("activation input edited")
                    self.checkLoginWindow()
                    return
                }
                self.checkActivationInput(step: step + 1)
            }
        }
    }

    func runUISelfTest() {
        reportUI("waiting for foreground scene")
        waitForUI("Compose root did not become active", until: {
            guard let root = self.presentingController, let window = root.viewIfLoaded?.window else { return false }
            return window.windowScene?.activationState == .foregroundActive &&
                root.transitionCoordinator == nil && !window.isHidden
        }) {
            self.reportUI("foreground scene ready")
            self.checkActivationInput()
        }
    }

    // Exercise the exported presenter protocol and the real WebKit controller without account credentials.
    private func checkLoginWindow() {
        self.bridge.presenter?.open(environment: "demo", script: "/* UI host smoke test */")
        guard let window = self.loginWindow, let login = window.topViewController as? TradovateWebLogin else {
            preconditionFailure("Native login controller was not created")
        }
        self.waitForUI("Native login presentation did not finish", until: {
            window.presentingViewController != nil && login.viewIfLoaded?.window != nil &&
                !window.isBeingPresented && window.transitionCoordinator == nil
        }) {
            precondition(window.view.window != nil && login.bridgeIsInstalled, "Login bridge missing")
            self.reportUI("login presented and bridge installed")
            self.close()
            self.waitForUI("Native login dismissal did not return to the app", until: {
                self.loginWindow == nil && window.presentingViewController == nil &&
                    window.viewIfLoaded?.window == nil && self.presentingController?.viewIfLoaded?.window != nil
            }) {
                self.reportUI("login dismissed")
                DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                    precondition(self.loginWindow == nil && window.presentingViewController == nil &&
                                 self.presentingController?.viewIfLoaded?.window != nil, "App lost after closing login")
                    self.reportUI("PASS")
                    exit(0)
                }
            }
        }
    }
    #endif
}

/// Keychain item behind a Kotlin `NativeCredentialStorage` other than the saved logins (the license activation record).
final class KeychainCredentialStorage: NSObject, NativeCredentialStorage {
    private let keychain: SessionKeychain
    init(_ keychain: SessionKeychain) { self.keychain = keychain }
    func read() -> NativeStorageResult { keychain.read() }
    func write(value: String) -> NativeStorageResult { keychain.write(value) }
    func clear_() -> NativeStorageResult { keychain.clear() }
}

final class SessionKeychain {
    private let service: String
    private let account: String
    init(service: String, account: String = "tradovate") { self.service = service; self.account = account }
    private var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
         kSecAttrAccount as String: account, kSecAttrSynchronizable as String: false]
    }
    func read() -> NativeStorageResult {
        var request = query
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return NativeStorageResult(value: nil, error: nil) }
        guard status == errSecSuccess, let data = result as? Data, let value = String(data: data, encoding: .utf8) else {
            return NativeStorageResult(value: nil, error: "Keychain read failed (OSStatus \(status))")
        }
        return NativeStorageResult(value: value, error: nil)
    }
    func write(_ value: String) -> NativeStorageResult {
        let attributes: [String: Any] = [kSecValueData as String: Data(value.utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        var status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound {
            status = SecItemAdd(query.merging(attributes) { _, new in new } as CFDictionary, nil)
        }
        return NativeStorageResult(value: nil, error: status == errSecSuccess ? nil : "Keychain write failed (OSStatus \(status))")
    }
    func clear() -> NativeStorageResult {
        let status = SecItemDelete(query as CFDictionary)
        return NativeStorageResult(value: nil, error: status == errSecSuccess || status == errSecItemNotFound ? nil : "Keychain delete failed (OSStatus \(status))")
    }
}

enum OfficialLoginPolicy {
    static func navigationAllowed(_ url: URL?) -> Bool {
        guard let url = url, url.scheme?.lowercased() == "https", url.user == nil, url.password == nil,
              url.port == nil || url.port == 443 else { return false }
        return ["trader.tradovate.com", "auth.tradovate.com", "login.tradovate.com"].contains(url.host?.lowercased() ?? "")
    }
    static func messageAllowed(protocolName: String, host: String, port: Int, mainFrame: Bool, currentURL: URL?) -> Bool {
        mainFrame && protocolName == "https" && host == "trader.tradovate.com" && (port == 0 || port == 443) &&
        navigationAllowed(currentURL) && currentURL?.host == "trader.tradovate.com"
    }
}

final class TradovateWebLogin: UIViewController, WKScriptMessageHandler, WKNavigationDelegate, WKUIDelegate {
    private let environment: String
    private let script: String
    private let bridge: NativePlatformBridge
    private var web: WKWebView!
    private var completed = false
    private var captured = false
    private var automaticReturn: DispatchWorkItem?
    #if DEBUG
    var bridgeIsInstalled: Bool {
        guard let web = web else { return false }
        let scripts = web.configuration.userContentController.userScripts
        return !web.configuration.websiteDataStore.isPersistent && scripts.count == 1 &&
            scripts[0].isForMainFrameOnly && scripts[0].injectionTime == .atDocumentStart
    }
    #endif

    init(environment: String, script: String, bridge: NativePlatformBridge) {
        self.environment = environment; self.script = script; self.bridge = bridge
        super.init(nibName: nil, bundle: nil)
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }
    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Tradovate \(environment)"
        navigationItem.leftBarButtonItem = UIBarButtonItem(title: bridge.englishInterface ? "Cancel" : "取消", style: .plain, target: self, action: #selector(cancel))
        navigationItem.rightBarButtonItem = UIBarButtonItem(title: bridge.englishInterface ? "Return" : "返回", style: .done, target: self, action: #selector(done))
        navigationItem.rightBarButtonItem?.isEnabled = false
        let configuration = WKWebViewConfiguration()
        // Authentication cookies never cross login attempts; the app persists the returned session in Keychain.
        configuration.websiteDataStore = .nonPersistent()
        configuration.preferences.javaScriptCanOpenWindowsAutomatically = false
        let content = configuration.userContentController
        content.add(self, name: "uniTradingAuth")
        let bridgeScript = "window.UniTradingAuth = {postMessage: function(m) { window.webkit.messageHandlers.uniTradingAuth.postMessage(m); }};\n"
        content.addUserScript(WKUserScript(source: bridgeScript + script, injectionTime: .atDocumentStart, forMainFrameOnly: true))
        web = WKWebView(frame: .zero, configuration: configuration)
        web.navigationDelegate = self; web.uiDelegate = self
        web.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(web)
        NSLayoutConstraint.activate([web.leadingAnchor.constraint(equalTo: view.leadingAnchor), web.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            web.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor), web.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor)])
        web.load(URLRequest(url: URL(string: "https://trader.tradovate.com/welcome")!))
    }
    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        let origin = message.frameInfo.securityOrigin
        guard !completed, message.name == "uniTradingAuth", message.webView === web,
              OfficialLoginPolicy.messageAllowed(protocolName: origin.protocol, host: origin.host, port: origin.port,
                  mainFrame: message.frameInfo.isMainFrame, currentURL: web.url),
              let payload = message.body as? String, payload.utf8.count <= 131072 else { return }
        if bridge.accept(message: payload, origin: "https://trader.tradovate.com", isMainFrame: true), !captured {
            captured = true
            title = bridge.englishInterface ? "Signed in. Returning…" : "登录成功，正在返回"
            navigationItem.rightBarButtonItem?.isEnabled = true
            let item = DispatchWorkItem { [weak self] in self?.done() }
            automaticReturn = item
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.5, execute: item)
        }
    }
    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        if navigationAction.shouldPerformDownload { decisionHandler(.cancel); return }
        // Subresources are isolated by WebKit; top-level destinations require an explicit official host.
        let top = navigationAction.targetFrame?.isMainFrame ?? true
        decisionHandler(!top || OfficialLoginPolicy.navigationAllowed(navigationAction.request.url) ? .allow : .cancel)
    }
    func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse, decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        decisionHandler(navigationResponse.canShowMIMEType ? .allow : .cancel)
    }
    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if OfficialLoginPolicy.navigationAllowed(navigationAction.request.url) { web.load(navigationAction.request) }
        return nil
    }
    func webView(_ webView: WKWebView, didReceive challenge: URLAuthenticationChallenge, completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        completionHandler(.performDefaultHandling, nil)
    }
    @objc private func cancel() { finish(cancelled: true) }
    @objc private func done() { if captured { finish(cancelled: false) } }
    private func finish(cancelled: Bool) {
        guard !completed else { return }
        completed = true; automaticReturn?.cancel()
        web.stopLoading(); web.configuration.userContentController.removeScriptMessageHandler(forName: "uniTradingAuth")
        bridge.finish(cancelled: cancelled)
    }
    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        automaticReturn?.cancel()
        web?.stopLoading()
        web?.configuration.userContentController.removeScriptMessageHandler(forName: "uniTradingAuth")
        if !completed { completed = true; bridge.finish(cancelled: true) }
    }
}

#if DEBUG
enum NativePlatformSelfTest {
    static func run() {
        let service = "com.unitrading.tests.\(UUID().uuidString)"
        let store = SessionKeychain(service: service)
        let license = SessionKeychain(service: service, account: "license")
        defer { _ = store.clear(); _ = license.clear() }
        let initial = store.read()
        precondition(initial.value == nil && initial.error == nil, initial.error ?? "Unexpected existing test item")
        let firstWrite = store.write("synthetic-platform-test")
        precondition(firstWrite.error == nil, firstWrite.error ?? "")
        precondition(store.read().value == "synthetic-platform-test")
        precondition(store.write("synthetic-platform-update").error == nil)
        precondition(store.read().value == "synthetic-platform-update")
        precondition(store.clear().error == nil && store.read().value == nil)
        // Items under one service are kept apart by account, as the license record is from the saved logins.
        precondition(license.write("synthetic-license-test").error == nil && store.read().value == nil)
        precondition(license.read().value == "synthetic-license-test" && license.clear().error == nil)
        let official = URL(string: "https://trader.tradovate.com/welcome")!
        precondition(OfficialLoginPolicy.navigationAllowed(official))
        for rejected in ["http://trader.tradovate.com", "https://trader.tradovate.com.evil.example", "https://user@trader.tradovate.com", "https://trader.tradovate.com:8443"] {
            precondition(!OfficialLoginPolicy.navigationAllowed(URL(string: rejected)))
        }
        precondition(OfficialLoginPolicy.messageAllowed(protocolName: "https", host: "trader.tradovate.com", port: 443, mainFrame: true, currentURL: official))
        precondition(!OfficialLoginPolicy.messageAllowed(protocolName: "https", host: "trader.tradovate.com", port: 443, mainFrame: false, currentURL: official))
        precondition(!OfficialLoginPolicy.messageAllowed(protocolName: "https", host: "evil.example", port: 443, mainFrame: true, currentURL: official))
        precondition(!OfficialLoginPolicy.messageAllowed(protocolName: "https", host: "trader.tradovate.com", port: 8443, mainFrame: true, currentURL: official))
        precondition(!OfficialLoginPolicy.messageAllowed(protocolName: "https", host: "trader.tradovate.com", port: 443, mainFrame: true, currentURL: URL(string: "https://auth.tradovate.com")))
        precondition(AppleLivePnl.date(fromMillis: 1_700_000_000_500).timeIntervalSince1970 == 1_700_000_000.5)
        if #available(iOS 16.1, *) {
            // The widget extension decodes exactly what the app encodes.
            let state = LivePnlAttributes.ContentState(pnl: "+1.00 USD", detail: "净值 1.00 · 持仓 0", trend: 1, updatedAt: Date(timeIntervalSince1970: 1_700_000_000))
            let encoded = try! JSONEncoder().encode(state)
            precondition(try! JSONDecoder().decode(LivePnlAttributes.ContentState.self, from: encoded) == state)
        }
    }
}
#endif

/// Used from the Kotlin IO dispatcher only. Network.framework performs hostname and certificate checks.
private final class AppleAlertMail: NSObject, NativeMailSocket {
    private let connection: NWConnection
    private var pending = Data()
    private let deadline = DispatchTime.now() + .seconds(23)

    init(host: String, port: NWEndpoint.Port) {
        connection = NWConnection(host: NWEndpoint.Host(host), port: port, using: .tls)
        super.init()
        connection.start(queue: DispatchQueue(label: "com.unitrading.alert.smtp"))
    }

    func responseLine() -> String? {
        while true {
            if let end = pending.firstIndex(of: 10) {
                let line = pending[..<end]
                pending.removeSubrange(...end)
                return String(decoding: line, as: UTF8.self).trimmingCharacters(in: .newlines)
            }
            guard pending.count < 2048 else { return nil }
            let ready = DispatchSemaphore(value: 0)
            var received: Data?
            connection.receive(minimumIncompleteLength: 1, maximumLength: 2048) { data, _, _, error in
                if error == nil { received = data }
                ready.signal()
            }
            guard ready.wait(timeout: min(deadline, .now() + .seconds(8))) == .success,
                  let data = received, !data.isEmpty else { return nil }
            pending.append(data)
        }
    }

    func sendData(data: String) -> Bool {
        let done = DispatchSemaphore(value: 0)
        var sent = false
        connection.send(content: Data(data.utf8), completion: .contentProcessed { error in
            sent = error == nil
            done.signal()
        })
        return done.wait(timeout: min(deadline, .now() + .seconds(8))) == .success && sent
    }

    func negotiateTls() -> Bool { false } // Implicit TLS only.
    func disconnectMail() { connection.cancel() }
}
