import SwiftUI
import UserNotifications

@main
struct PhoneLinkApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var model = AppModel.shared

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(model)
                .preferredColorScheme(model.config.theme == "light" ? .light : .dark)
        }
        .onChange(of: scenePhase) { phase in
            if phase == .active { model.didBecomeActive() }
        }
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        Notifier.setUp(delegate: self)
        AppModel.shared.start()
        return true
    }

    /// 前台时网页已有横幅，系统通知只负责响铃与留存来电记录。
    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        let info = notification.request.content.userInfo
        if info["hostId"] as? String == Notifier.testHostId { return [.banner, .list, .sound] }
        return info["kind"] as? String == "call" ? [.list, .sound] : [.sound]
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        await AppModel.shared.handleNotification(action: response.actionIdentifier,
                                                 userInfo: response.notification.request.content.userInfo)
    }
}

struct RootView: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        ZStack {
            Color(model.config.theme == "light" ? "PageLight" : "PageDark").ignoresSafeArea()
            if model.config.isReady {
                WebConsole(controller: model.web)
                    .ignoresSafeArea(.container, edges: .bottom)
                    .ignoresSafeArea(.keyboard)
            } else {
                LoginView()
            }
        }
        .sheet(isPresented: $model.showSettings) { SettingsView() }
    }
}
