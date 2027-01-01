import Foundation

/// 登录态与通知偏好。令牌存放在不参与备份的私有文件，不依赖 Keychain 访问组，兼容各种重签名方式。
struct ClientConfig: Codable, Equatable {
    var origin = ""
    var token = ""
    var username = ""
    var notifySms = true
    var notifyOffline = true
    var keepAliveEnabled = true
    var theme = "dark"

    var isReady: Bool { !origin.isEmpty && !token.isEmpty }

    var originURL: URL? { URL(string: origin) }

    var webSocketURL: URL? {
        guard var parts = URLComponents(string: origin) else { return nil }
        parts.scheme = parts.scheme == "http" ? "ws" : "wss"
        parts.path = "/ws/client"
        return parts.url
    }

    func webURL(path: String, hostId: String? = nil, autoAnswer: Bool = false) -> URL? {
        guard var parts = URLComponents(string: origin + path) else { return nil }
        var items = parts.queryItems ?? []
        if let hostId, !hostId.isEmpty { items.append(URLQueryItem(name: "host", value: hostId)) }
        if autoAnswer { items.append(URLQueryItem(name: "autoAnswer", value: "1")) }
        parts.queryItems = items.isEmpty ? nil : items
        return parts.url
    }

    /// 仅保留 scheme://host[:port]；缺省补 https。格式无效返回 nil。
    static func normalizeOrigin(_ raw: String) -> String? {
        var text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if !text.contains("://") { text = "https://" + text }
        guard let parts = URLComponents(string: text),
              let scheme = parts.scheme?.lowercased(), ["http", "https"].contains(scheme),
              let host = parts.host, !host.isEmpty else { return nil }
        return "\(scheme)://\(host.lowercased())" + (parts.port.map { ":\($0)" } ?? "")
    }

    private static var fileURL: URL {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir.appendingPathComponent("client.json")
    }

    static func load() -> ClientConfig {
        guard let data = try? Data(contentsOf: fileURL) else { return ClientConfig() }
        return (try? JSONDecoder().decode(ClientConfig.self, from: data)) ?? ClientConfig()
    }

    func save() {
        guard let data = try? JSONEncoder().encode(self) else { return }
        var url = Self.fileURL
        do {
            // 锁屏后仍要能读取，否则后台重连拿不到令牌。
            try data.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try url.setResourceValues(values)
        } catch {
            NSLog("[phonelink] 保存配置失败: %@", String(describing: error))
        }
    }
}
