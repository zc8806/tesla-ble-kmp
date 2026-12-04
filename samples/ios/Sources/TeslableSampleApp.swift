import SwiftUI
import UIKit

/// 支持仪表盘页动态锁定横屏、退出后自动恢复竖屏。
final class AppOrientationDelegate: NSObject, UIApplicationDelegate {
    static var orientationLock: UIInterfaceOrientationMask = .allButUpsideDown

    func application(
        _ application: UIApplication,
        supportedInterfaceOrientationsFor window: UIWindow?
    ) -> UIInterfaceOrientationMask {
        Self.orientationLock
    }

    @MainActor
    static func setOrientation(_ mask: UIInterfaceOrientationMask) {
        orientationLock = mask
        for scene in UIApplication.shared.connectedScenes {
            guard let windowScene = scene as? UIWindowScene else { continue }
            for window in windowScene.windows {
                window.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
            }
            windowScene.requestGeometryUpdate(.iOS(interfaceOrientations: mask)) { _ in }
        }
    }
}

@main
struct TeslableSampleApp: App {
    @UIApplicationDelegateAdaptor(AppOrientationDelegate.self) var appDelegate
    /// 앱 수명 동안 하나(SFR-010): 라이브러리, 연결 루프, 로그 쓰기가 화면과 함께 사라지지 않는다.
    @StateObject private var monitor = MonitorModel()

    var body: some Scene {
        WindowGroup { ContentView(monitor: monitor) }
    }
}
