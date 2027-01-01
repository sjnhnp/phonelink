import UserNotifications

enum Notifier {
    static let callCategory = "INCOMING_CALL"
    static let answerAction = "ANSWER"
    static let hangupAction = "HANGUP"
    static let testHostId = "__test__"

    static func setUp(delegate: UNUserNotificationCenterDelegate) {
        let center = UNUserNotificationCenter.current()
        center.delegate = delegate
        center.setNotificationCategories([
            UNNotificationCategory(
                identifier: callCategory,
                actions: [
                    UNNotificationAction(identifier: answerAction, title: "接听", options: [.foreground]),
                    UNNotificationAction(identifier: hangupAction, title: "挂断", options: [.destructive]),
                ],
                intentIdentifiers: []
            ),
        ])
    }

    static func requestPermission() async {
        _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])
    }

    private static func callId(_ hostId: String) -> String { "call-\(hostId)" }

    static func showCall(hostId: String, hostName: String, number: String, detail: String) {
        let content = UNMutableNotificationContent()
        content.title = "来电 · " + (number.isEmpty ? "未知号码" : number)
        // 服务端 alert 正文已含线路名；仅由 host_state 触发时才需要补上。
        content.body = detail.contains(hostName) ? detail : [hostName, detail].filter { !$0.isEmpty }.joined(separator: " · ")
        content.categoryIdentifier = callCategory
        content.sound = UNNotificationSound(named: UNNotificationSoundName("ringtone.caf"))
        content.userInfo = ["kind": "call", "hostId": hostId]
        post(callId(hostId), content)
    }

    static func clearCall(hostId: String) {
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: [callId(hostId)])
        center.removeDeliveredNotifications(withIdentifiers: [callId(hostId)])
    }

    static func showMessage(title: String, body: String, path: String, hostId: String) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        content.threadIdentifier = hostId
        content.userInfo = ["kind": "message", "hostId": hostId, "path": path]
        post(UUID().uuidString, content)
    }

    private static func post(_ id: String, _ content: UNNotificationContent) {
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: id, content: content, trigger: nil)) { error in
            if let error { NSLog("[phonelink] 通知投递失败: %@", String(describing: error)) }
        }
    }
}
