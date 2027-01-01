import Foundation

struct APIError: LocalizedError {
    let message: String
    var errorDescription: String? { message }
}

enum APIClient {
    private static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 20
        config.httpShouldSetCookies = false
        return URLSession(configuration: config)
    }()

    private static func post(_ origin: String, _ path: String, token: String? = nil, body: [String: Any]) async throws -> [String: Any] {
        guard let url = URL(string: origin + path) else { throw APIError(message: "服务端地址无效") }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if let token { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, response) = try await session.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
        guard (200..<300).contains(status), json["ok"] as? Bool != false else {
            throw APIError(message: json["error"] as? String ?? "请求失败（HTTP \(status)）")
        }
        return json
    }

    static func login(origin: String, username: String, password: String) async throws -> (token: String, username: String) {
        let json = try await post(origin, "/api/auth/login",
                                  body: ["username": username, "password": password, "persistent": true])
        guard let token = json["token"] as? String, !token.isEmpty else {
            throw APIError(message: "服务端未返回设备令牌，请确认地址指向 PhoneLink 且版本已更新")
        }
        return (token, json["username"] as? String ?? username)
    }

    static func hangup(config: ClientConfig, hostId: String) async throws {
        let id = hostId.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? hostId
        _ = try await post(config.origin, "/api/hosts/\(id)/call/hangup", token: config.token, body: [:])
    }
}
