import SwiftUI
import UserNotifications

struct SettingsView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var authorization: UNAuthorizationStatus = .notDetermined
    @State private var testing = false

    var body: some View {
        NavigationView {
            Form {
                Section("状态") {
                    row("后台连接", model.statusText)
                    row("通知权限", authorization == .authorized ? "已允许" : "未允许")
                    if authorization != .authorized {
                        Button("开启通知权限") { Task { await enableNotifications() } }
                    }
                }
                Section("通知") {
                    Toggle("短信", isOn: Binding(get: { model.config.notifySms }, set: { model.setNotifications(sms: $0) }))
                    Toggle("线路上下线", isOn: Binding(get: { model.config.notifyOffline }, set: { model.setNotifications(offline: $0) }))
                }
                Section {
                    Button(testing ? "请立即锁屏，5 秒后响铃" : "5 秒后触发锁屏来电测试") {
                        testing = true
                        model.scheduleTestCall()
                        Task {
                            try? await Task.sleep(nanoseconds: 6_000_000_000)
                            testing = false
                        }
                    }
                    .disabled(testing || authorization != .authorized)
                } footer: {
                    Text("""
                    • 不要在多任务界面上划关闭 PhoneLink，否则收不到来电和短信；手机重启后需手动打开一次。
                    • 静音开关、专注模式会让来电不响铃，请在专注模式中允许 PhoneLink。
                    • 通话时请停留在本 App 且不要锁屏，否则麦克风可能被系统静音。
                    • 后台连接依靠循环播放静音维持，会增加一定耗电。
                    """)
                }
            }
            .navigationTitle("后台与来电")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } } }
        }
        .navigationViewStyle(.stack)
        .task { await refresh() }
        .onChange(of: scenePhase) { _ in Task { await refresh() } }
    }

    private func row(_ title: String, _ value: String) -> some View {
        HStack {
            Text(title)
            Spacer()
            Text(value).foregroundColor(.secondary).multilineTextAlignment(.trailing)
        }
    }

    private func refresh() async {
        authorization = await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
    }

    private func enableNotifications() async {
        if authorization == .notDetermined {
            await Notifier.requestPermission()
        } else if let url = URL(string: UIApplication.openSettingsURLString) {
            await UIApplication.shared.open(url)
        }
        await refresh()
    }
}
