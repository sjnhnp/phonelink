import SwiftUI
import UserNotifications

@MainActor
final class AppModel: ObservableObject {
    static let shared = AppModel()
    static let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? ""

    @Published private(set) var config = ClientConfig.load()
    @Published private(set) var statusText = ""
    @Published private(set) var loginNotice: String?
    @Published var showSettings = false

    let web = WebController()
    private(set) var connected = false
    private let realtime = RealtimeClient()
    private let audio = KeepAliveAudio()
    private var started = false

    func start() {
        guard !started else { return }
        started = true
        realtime.onStatus = { [weak self] connected, text in
            guard let self else { return }
            self.connected = connected
            self.statusText = text
            self.web.pushStatus()
        }
        realtime.onSessionExpired = { [weak self] message in self?.signOut(notice: message) }
        realtime.onHeartbeat = { [weak self] in self?.audio.ensurePlaying() }
        applyKeepAlive()
        if config.isReady { web.open(path: "/") }
    }

    func didBecomeActive() {
        realtime.reconnectIfNeeded()
    }

    func login(origin raw: String, username: String, password: String) async throws {
        guard let origin = ClientConfig.normalizeOrigin(raw) else { throw APIError(message: "服务端地址格式无效") }
        let result = try await APIClient.login(origin: origin, username: username, password: password)
        config.origin = origin
        config.token = result.token
        config.username = result.username
        config.save()
        loginNotice = nil
        applyKeepAlive()
        web.open(path: "/")
        await Notifier.requestPermission()
    }

    func signOut(notice: String? = nil) {
        guard config.isReady else { return }
        config.token = ""
        config.save()
        loginNotice = notice
        showSettings = false
        applyKeepAlive()
        web.reset()
    }

    func setKeepAlive(_ enabled: Bool) {
        config.keepAliveEnabled = enabled
        config.save()
        applyKeepAlive()
    }

    func setNotifications(sms: Bool? = nil, offline: Bool? = nil) {
        if let sms { config.notifySms = sms }
        if let offline { config.notifyOffline = offline }
        config.save()
        realtime.updatePreferences(config)
    }

    func setTheme(_ theme: String) {
        guard ["light", "dark"].contains(theme), theme != config.theme else { return }
        config.theme = theme
        config.save()
    }

    private func applyKeepAlive() {
        if config.isReady && config.keepAliveEnabled {
            audio.start()
            realtime.start(config)
        } else {
            audio.stop()
            realtime.stop(config.isReady ? "通知与保活已关闭" : "未登录")
        }
    }

    func scheduleTestCall() {
        Task {
            try? await Task.sleep(nanoseconds: 5_000_000_000)
            Notifier.showCall(hostId: Notifier.testHostId, hostName: "PhoneLink", number: "10086", detail: "锁屏来电测试")
        }
    }

    func handleNotification(action: String, userInfo: [AnyHashable: Any]) async {
        guard config.isReady, let hostId = userInfo["hostId"] as? String, hostId != Notifier.testHostId else { return }
        if userInfo["kind"] as? String == "call" {
            switch action {
            case Notifier.hangupAction:
                do {
                    try await APIClient.hangup(config: config, hostId: hostId)
                } catch {
                    Notifier.showMessage(title: "挂断失败", body: error.localizedDescription, path: "/", hostId: hostId)
                }
            case Notifier.answerAction, UNNotificationDefaultActionIdentifier:
                showSettings = false
                web.open(path: "/", hostId: hostId, autoAnswer: realtime.canAnswer(hostId: hostId))
            default:
                break
            }
        } else if action == UNNotificationDefaultActionIdentifier {
            showSettings = false
            web.open(path: userInfo["path"] as? String ?? "/", hostId: hostId)
        }
    }
}
