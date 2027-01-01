import Foundation
import Network

/// 原生侧 /ws/client 长连接：断线退避重连，并把来电、短信与上下线事件转成本地通知。
@MainActor
final class RealtimeClient {
    private struct Host {
        var name: String
        var connected: Bool
        var callState: String
    }

    private struct Ringing {
        var number: String
        var detail: String
        var notifyTask: Task<Void, Never>?
    }

    var onStatus: ((Bool, String) -> Void)?
    var onSessionExpired: ((String) -> Void)?
    /// 每次心跳回调，用于检查静音保活是否仍在播放。
    var onHeartbeat: (() -> Void)?

    private(set) var connected = false
    private var config = ClientConfig()
    private var socket: URLSessionWebSocketTask?
    private var receiveTask: Task<Void, Never>?
    private var heartbeatTask: Task<Void, Never>?
    private var reconnectTask: Task<Void, Never>?
    private var attempt = 0
    private var running = false
    private var hosts: [String: Host] = [:]
    private var ringing: [String: Ringing] = [:]
    private let session = URLSession(configuration: .ephemeral)
    private let monitor = NWPathMonitor()
    private var lastPath: String?

    init() {
        monitor.pathUpdateHandler = { [weak self] path in
            let signature = "\(path.status)|" + path.availableInterfaces.map(\.name).joined(separator: ",")
            let usable = path.status == .satisfied
            Task { @MainActor in self?.pathChanged(signature, usable: usable) }
        }
        monitor.start(queue: DispatchQueue(label: "app.phonelink.path"))
    }

    func start(_ config: ClientConfig) {
        self.config = config
        running = true
        attempt = 0
        connect()
    }

    /// 只更新通知偏好，不影响现有连接。
    func updatePreferences(_ config: ClientConfig) { self.config = config }

    func stop(_ text: String) {
        running = false
        reconnectTask?.cancel()
        closeSocket()
        for id in Array(ringing.keys) { clearRinging(id) }
        hosts.removeAll()
        report(false, text)
    }

    /// 回到前台时调用：已断开则跳过退避立即重连。
    func reconnectIfNeeded() {
        guard running, !connected else { return }
        attempt = 0
        connect()
    }

    /// 离线时状态未知，允许尝试接听；在线时必须仍在振铃，避免点到过期通知后误接下一通电话。
    func canAnswer(hostId: String) -> Bool { !connected || ringing[hostId] != nil }

    private func pathChanged(_ signature: String, usable: Bool) {
        defer { lastPath = signature }
        guard let lastPath, lastPath != signature, running, usable else { return }
        scheduleReconnect("网络已切换", delay: 1)
    }

    private func connect() {
        reconnectTask?.cancel()
        closeSocket()
        guard running, config.isReady, let url = config.webSocketURL else { return }
        report(false, "正在连接…")
        let task = session.webSocketTask(with: url)
        socket = task
        task.resume()
        let token = config.token
        receiveTask = Task { [weak self] in
            do {
                let auth = try JSONSerialization.data(withJSONObject: ["t": "auth", "token": token])
                try await task.send(.string(String(decoding: auth, as: UTF8.self)))
                while !Task.isCancelled {
                    let message = try await task.receive()
                    guard let self, self.socket === task else { return }
                    if case .string(let text) = message { self.handle(text) }
                }
            } catch {
                guard let self, self.socket === task else { return }
                if task.closeCode.rawValue == 4003 {
                    self.expire("登录会话已失效，请重新登录")
                } else {
                    self.scheduleReconnect("连接中断")
                }
            }
        }
        heartbeatTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 25_000_000_000)
                guard !Task.isCancelled, let self, self.socket === task else { return }
                self.onHeartbeat?()
                if await !Self.ping(task), self.socket === task {
                    self.scheduleReconnect("心跳超时")
                    return
                }
            }
        }
    }

    private static func ping(_ task: URLSessionWebSocketTask) async -> Bool {
        await withCheckedContinuation { continuation in
            let once = Once(continuation)
            task.sendPing { once.finish($0 == nil) }
            DispatchQueue.global().asyncAfter(deadline: .now() + 10) { once.finish(false) }
        }
    }

    private func closeSocket() {
        connected = false
        receiveTask?.cancel()
        heartbeatTask?.cancel()
        let old = socket
        socket = nil
        old?.cancel(with: .goingAway, reason: nil)
    }

    private func scheduleReconnect(_ reason: String, delay: Double? = nil) {
        guard running else { return }
        closeSocket()
        attempt += 1
        let seconds = delay ?? min(30, 1.5 * pow(2, Double(min(attempt - 1, 5))))
        report(false, "\(reason)，\(Int(seconds.rounded(.up))) 秒后重连")
        reconnectTask?.cancel()
        reconnectTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            guard !Task.isCancelled else { return }
            self?.connect()
        }
    }

    private func expire(_ message: String) {
        stop(message)
        onSessionExpired?(message)
    }

    private func report(_ connected: Bool, _ text: String) {
        self.connected = connected
        onStatus?(connected, text)
    }

    private func reportOnline() {
        report(true, "已连接 · 在线线路 \(hosts.values.filter(\.connected).count)/\(hosts.count)")
    }

    // MARK: - 服务端消息

    private func handle(_ text: String) {
        guard let msg = (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] else { return }
        let hostId = msg["hostId"] as? String ?? ""
        switch msg["t"] as? String {
        case "auth_error":
            expire("登录会话已失效，请重新登录")
        case "ready":
            attempt = 0
            hosts.removeAll()
            for host in msg["hosts"] as? [[String: Any]] ?? [] {
                if let id = host["id"] as? String { applyHost(id, host) }
            }
            for id in Array(ringing.keys) where hosts[id]?.callState != "ringing" { clearRinging(id) }
            reportOnline()
        case "host_state":
            guard let host = msg["host"] as? [String: Any] else { return }
            applyHost(hostId, host)
            reportOnline()
        case "alert":
            handleAlert(hostId, msg)
        default:
            break
        }
    }

    private func applyHost(_ id: String, _ json: [String: Any]) {
        let call = json["call"] as? [String: Any]
        let state = call?["state"] as? String ?? "idle"
        hosts[id] = Host(name: json["name"] as? String ?? id, connected: json["connected"] as? Bool ?? false, callState: state)
        if state == "ringing" {
            ring(id, number: call?["number"] as? String ?? "", detail: "")
        } else {
            clearRinging(id)
        }
    }

    private func handleAlert(_ hostId: String, _ msg: [String: Any]) {
        let title = msg["title"] as? String ?? "PhoneLink 提醒"
        let body = msg["body"] as? String ?? ""
        switch msg["kind"] as? String {
        case "incoming_call":
            ring(hostId, number: msg["number"] as? String ?? "", detail: body)
        case "sms":
            guard config.notifySms else { return }
            let smsId = (msg["smsId"] as? NSNumber)?.int64Value ?? 0
            Notifier.showMessage(title: title, body: body, path: smsId > 0 ? "/sms?smsId=\(smsId)" : "/sms", hostId: hostId)
        case "host_offline", "host_online":
            guard config.notifyOffline else { return }
            Notifier.showMessage(title: title, body: body, path: "/status", hostId: hostId)
        default:
            break
        }
    }

    private func ring(_ hostId: String, number rawNumber: String, detail: String) {
        let number = rawNumber.trimmingCharacters(in: .whitespaces)
        if let current = ringing[hostId] {
            // 同一来电会先后经 host_state 与 alert 到达；仅在号码补全时重发通知。
            if !detail.isEmpty { ringing[hostId]?.detail = detail }
            guard !number.isEmpty, number != current.number else { return }
            ringing[hostId]?.number = number
            notifyRinging(hostId)
            return
        }
        ringing[hostId] = Ringing(number: number, detail: detail)
        notifyRinging(hostId)
    }

    /// 号码常在振铃后几十毫秒才到，而连续投递同一通知时系统可能丢弃后一条，故合并 300 毫秒内的变化。
    /// 通知铃声系统上限 30 秒，仍在振铃时续响。
    private func notifyRinging(_ hostId: String) {
        ringing[hostId]?.notifyTask?.cancel()
        ringing[hostId]?.notifyTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 300_000_000)
            while !Task.isCancelled {
                self?.showRinging(hostId)
                try? await Task.sleep(nanoseconds: 29_000_000_000)
            }
        }
    }

    private func showRinging(_ hostId: String) {
        guard let call = ringing[hostId] else { return }
        Notifier.showCall(hostId: hostId, hostName: hosts[hostId]?.name ?? hostId, number: call.number, detail: call.detail)
    }

    private func clearRinging(_ hostId: String) {
        guard let call = ringing.removeValue(forKey: hostId) else { return }
        call.notifyTask?.cancel()
        Notifier.clearCall(hostId: hostId)
    }
}

/// 保证 continuation 只恢复一次（pong 与超时竞争）。
private final class Once: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<Bool, Never>?

    init(_ continuation: CheckedContinuation<Bool, Never>) { self.continuation = continuation }

    func finish(_ value: Bool) {
        lock.lock()
        let pending = continuation
        continuation = nil
        lock.unlock()
        pending?.resume(returning: value)
    }
}
