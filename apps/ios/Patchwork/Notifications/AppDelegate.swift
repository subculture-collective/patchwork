import UIKit
import UserNotifications

/// Receives what iOS tells about notifications. SwiftUI has no way to be told these things.
final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    private let push = PushInstallation.onThisPhone
    private let arrivals = Arrivals.onThisPhone

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        // Before the launch ends, or iOS does not deliver the tap that started the app.
        UNUserNotificationCenter.current().delegate = self
        push.start()
        if let id = AppConfiguration.current.testTappedNotification {
            arrivals.tapped(["notificationId": id], owner: push.owner)
        }
        return true
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken token: Data) {
        push.received(token)
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        push.failed()
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler show: @escaping (UNNotificationPresentationOptions) -> Void) {
        show(push.arrived() ? [.banner, .list, .sound] : [])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler done: @escaping () -> Void) {
        if response.actionIdentifier == UNNotificationDefaultActionIdentifier {
            arrivals.tapped(response.notification.request.content.userInfo, owner: push.owner)
        }
        done()
    }
}

extension Arrivals {
    /// The delegate fills it, possibly before there is any screen.
    static let onThisPhone = Arrivals()
}

extension PushInstallation {
    static let onThisPhone = PushInstallation(
        file: KeychainRecord(service: "push-installation-v1", marker: "pushInstallationStored"),
        phone: ApplePush(environment: AppConfiguration.current.pushEnvironment))
}

/// The system's own calls.
private struct ApplePush: PushPhone {
    let environment: PushEnvironment?

    func permission() async -> PushPermission {
        switch await UNUserNotificationCenter.current().notificationSettings().authorizationStatus {
        case .notDetermined: return .notAsked
        case .denied: return .denied
        default: return .allowed
        }
    }

    func ask() async -> PushPermission {
        let allowed = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])
        return allowed == true ? .allowed : await permission()
    }

    func register() { UIApplication.shared.registerForRemoteNotifications() }
    func unregister() { UIApplication.shared.unregisterForRemoteNotifications() }
    func clearShown() { UNUserNotificationCenter.current().removeAllDeliveredNotifications() }
}
