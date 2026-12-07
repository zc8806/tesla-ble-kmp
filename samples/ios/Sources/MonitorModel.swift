import Combine
import Foundation
import SwiftUI
import Teslable
import UIKit

/// 앱 수명 동안 하나만 있는 모니터 객체(SFR-010). `MonitorEngine` 이 라이브러리·연결 루프·로그를 가지고, 이 객체는 화면이 읽는 값만 모아 둔다.
/// Control 탭의 상태(`SampleModel`)와 키·제어 탭의 상태(`KeyControlModel`)도 여기서 만든다(탭이 바뀌어도 사라지지 않게).
@MainActor
final class MonitorModel: ObservableObject {
    let engine: MonitorEngine
    let control: SampleModel
    /// 키·제어 탭(SFR-018)의 상태. 연결·키·VIN 의 변화는 `apply` 가 알려 준다.
    let keyControl: KeyControlModel
    /// Query 탭의 상태 진단(SFR-023). 연결·등록·수면 상태의 변화는 `apply` 와 `keyControl` 이 알려 준다.
    let diagnostics: StateDiagnosticsModel

    @Published var link: LinkState<VehicleBox> = .idle
    @Published var live = LiveState()
    @Published var queries: [String: QueryResult] = [:]
    @Published var sessions = L("세션: 연결 안 됨")
    @Published var keyStatus = KeyStatus()
    @Published var savedVin: String?
    /// 엔진이 저장된 VIN 을 알려 주었는지. 그 전의 `savedVin == nil` 은 "VIN 없음"이 아니라 "아직 모름"이다.
    @Published var vinKnown = false
    @Published var pollSeconds = MonitorEngine.defaultPollSeconds
    @Published var logStats = LogStats()

    private var started = false
    /// App 在前台（scenePhase == active）。只在前台保持 DriveState 订阅。
    private var isActive = true
    /// 横屏仪表盘是否处于可见状态：仅仪表盘打开时才拉取温度/音乐/胎压/续航，Live 与测速页 100% 让出 BLE 带宽给车速。
    var dashboardVisible = false
    /// 加速测速页是否处于可见状态：打开期间彻底禁止任何辅助轮询，100% 独占 BLE 带宽。
    var accelTestVisible = false
    private var unlockObserver: NSObjectProtocol?
    private var lockObserver: NSObjectProtocol?
    private var enrollmentSubscription: AnyCancellable?

    /// 단위 테스트가 앱을 띄울 때는 자동 연결과 키 읽기를 하지 않는다.
    private static var runningTests: Bool { ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] != nil }

    init() {
        let engine = MonitorEngine()
        self.engine = engine
        let control = SampleModel(engine: engine)
        let keyControl = KeyControlModel(engine: engine)
        self.control = control
        self.keyControl = keyControl
        // 다른 탭의 동작(Control 탭의 호출, 키·제어 탭의 호출)이 도는 동안은 진단 조회를 시작하지 않는다.
        let diagnostics = StateDiagnosticsModel(engine: engine, otherOperationRunning: { [weak control, weak keyControl] in
            (control?.busy ?? false) || (keyControl?.inputs.busy ?? false)
        })
        self.diagnostics = diagnostics
        control.onEnrollmentChange = { [weak keyControl] change in keyControl?.enrollmentChangedElsewhere(change) }
        keyControl.onKeyReplaced = { [weak control] in control?.keyReplaced() }
        // 등록 상태는 키·제어 탭이 확인한다. 진단 버튼은 등록이 확인된 키가 있을 때만 켠다.
        enrollmentSubscription = keyControl.$inputs.sink { diagnostics.enrollmentChanged($0.enrollment == .enrolled) }
        let updates = engine.updates
        Task { [weak self] in
            for await update in updates { self?.apply(update) }
        }
    }

    /// 화면이 처음 나타날 때 한 번. 저장된 VIN 이 있으면 스캔하고 연결한다(SFR-011).
    func start() {
        guard !started else { return }
        started = true
        engine.publishAll()
        if Self.runningTests { return }
        // 잠금 해제로 키 저장소가 열리면 기다리던 재연결을 바로 시도한다(`13-lib-pairing.md` §Key accessibility).
        let engine = engine
        unlockObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil, queue: .main
        ) { _ in engine.protectedDataBecameAvailable() }
        // 잠기는 때도 남긴다: 잠금 중에 재연결이 멈추는지 읽으려면 잠금 시각이 필요하다.
        lockObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.protectedDataWillBecomeUnavailableNotification, object: nil, queue: .main
        ) { _ in engine.noteProtectedData(available: false) }
        engine.autoConnectIfSaved()
        // 车速与行驶数据：使用 VehicleDataSubscription 主动推送（50ms 上限，约 60–90ms 实车帧率），
        // 自动建链、每 90 秒续订、超 6 秒静默或异常自动重建，完全不占轮询带宽。
        Task { [weak self] in
            await self?.runDriveSubscriptionLoop()
        }
        // 仪表盘低频辅助数据：车速优先级大于一切——仅在横屏仪表盘可见、非测速页、车速稳定无加减速且未处于超时退避期时极低频单发；
        // 一旦遇到任何 BLE 超时/失败立即退避 10 秒，绝不连续塞请求阻塞车机推送队列。
        Task { [weak self] in
            var lastClimateAt = Date.distantPast
            var lastMediaAt = Date.distantPast
            var lastMediaDetailAt = Date.distantPast
            var lastTireAt = Date.distantPast
            var lastChargeAt = Date.distantPast
            var auxBackoffUntil = Date.distantPast
            while let self {
                try? await Task.sleep(nanoseconds: 3_500_000_000)
                let now = Date()
                guard self.isActive,
                      self.dashboardVisible,
                      !self.accelTestVisible,
                      now >= auxBackoffUntil,
                      StateDiagnostics.buttonsEnabled(self.diagnostics.inputs),
                      !self.diagnostics.isSpeedActivelyChanging(now: now) else { continue }
                let category: DiagnosticCategory?
                if now.timeIntervalSince(lastMediaAt) >= 20 {
                    lastMediaAt = now
                    category = .media
                } else if now.timeIntervalSince(lastMediaDetailAt) >= 25 {
                    lastMediaDetailAt = now
                    category = .mediaDetail
                } else if now.timeIntervalSince(lastClimateAt) >= 45 {
                    lastClimateAt = now
                    category = .climate
                } else if now.timeIntervalSince(lastTireAt) >= 60 {
                    lastTireAt = now
                    category = .tirePressure
                } else if now.timeIntervalSince(lastChargeAt) >= 60 {
                    lastChargeAt = now
                    category = .charge
                } else {
                    category = nil
                }
                if let category, await self.diagnostics.pollAuxiliary(category) == .failed {
                    auxBackoffUntil = Date().addingTimeInterval(10)
                }
            }
        }
    }

    private func apply(_ update: MonitorUpdate) {
        switch update {
        case .link(let state):
            link = state
            var hasKey = false
            if case .connected(let box) = state { hasKey = box.vehicle.hasKey }
            keyControl.connectionChanged(connected: isConnected, hasKey: hasKey)
            diagnostics.connectionChanged(connected: isConnected, hasKey: hasKey)
        case .live(let state):
            live = state
            if let broadcastSleep = state.items[.sleep]?.value,
               broadcastSleep == "AWAKE" || broadcastSleep == "ASLEEP" {
                diagnostics.sleepQueried(broadcastSleep)
            }
        case .queries(let results): queries = results
        case .sessions(let text): sessions = text
        case .key(let status):
            keyStatus = status
            keyControl.keyChanged(status.state)
        case .vin(let vin):
            savedVin = vin
            if !vinKnown { vinKnown = true }
            keyControl.vinChanged(saved: vin != nil)
        case .pollSeconds(let seconds): pollSeconds = seconds
        case .log(let stats): logStats = stats
        case .sleep(let name): diagnostics.sleepQueried(name)
        }
    }

    /// 앱 화면 상태가 바뀌었다(`ContentView` 가 부른다). 시험 중에는 기록하지 않는다.
    func scenePhaseChanged(_ phase: String) {
        isActive = phase == "active"
        if Self.runningTests { return }
        engine.noteScenePhase(phase)
    }

    // MARK: - 사용자 동작

    /// VIN 을 저장한다. 형식이 틀리면 `false`.
    func saveVin(_ text: String) -> Bool { engine.saveVin(text) }

    /// 연결 버튼. 기다리지 않고 바로 시도한다. VIN 이 없으면 `false`.
    func connect() -> Bool { engine.connectNow() }

    func disconnect() async { await engine.disconnect() }

    func clearVin() async { await engine.clearVin() }

    func setPollSeconds(_ seconds: Int) { engine.setPollSeconds(seconds) }

    func queryNow() { engine.requestQuery() }

    func mark(_ memo: String) { engine.mark(memo) }

    func newLogFile() { engine.newLogFile() }

    /// 화면에는 가린 VIN 만 보인다(스크린샷으로 새지 않게).
    var maskedVin: String? { savedVin.map(VinMask.maskText) }

    var isConnected: Bool { if case .connected = link { return true } else { return false } }

    var isStopped: Bool { link == .stopped }

    // MARK: - DriveState 自动订阅推送（VehicleDataSubscription）

    /// 当 App 在前台、已连接且车辆唤醒并登记钥匙时，自动维持 120s 极速订阅（20ms 上限，若被拒自动回退 50ms）并每 90s 续订；
    /// 若检测到推送帧含未解开的 PII 加密字段，则不中断监听流、原地平滑升级协商 PII 公钥，超过 20s 无任何推送帧才重建订阅。
    private func runDriveSubscriptionLoop() async {
        while !Task.isCancelled {
            guard isActive,
                  !engine.keyGate.isReplaceWanted,
                  case .connected(let box) = link,
                  StateDiagnostics.buttonsEnabled(diagnostics.inputs) else {
                try? await Task.sleep(nanoseconds: 500_000_000)
                continue
            }
            let vehicle = box.vehicle
            do {
                let domains: Set<VehicleDomain> = [VehicleDomain.infotainment]
                let sess = try await vehicle.startSession(domains: domains, timeout: nil)
                guard case .success = onEnum(of: sess) else {
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                    continue
                }
                diagnostics.markInfotainmentSessionReady()

                var lastAnyPushAt = Date()
                var lastFrameAt: Date?
                let listener = Task { [weak self] in
                    nonisolated(unsafe) let stream = vehicle.drivePushEvents
                    for await data in stream {
                        guard let self, !Task.isCancelled else { break }
                        let now = Date()
                        lastAnyPushAt = now
                        if data.climate_state != nil {
                            self.diagnostics.applyPushedAuxiliary(.climate, fields: StateFields.extract(.climate, from: data))
                        }
                        if data.charge_state != nil {
                            self.diagnostics.applyPushedAuxiliary(.charge, fields: StateFields.extract(.charge, from: data))
                        }
                        if data.media_state != nil {
                            self.diagnostics.applyPushedAuxiliary(.media, fields: StateFields.extract(.media, from: data))
                        }
                        if data.media_detail_state != nil {
                            self.diagnostics.applyPushedAuxiliary(.mediaDetail, fields: StateFields.extract(.mediaDetail, from: data))
                        }
                        if data.tire_pressure_state != nil {
                            self.diagnostics.applyPushedAuxiliary(.tirePressure, fields: StateFields.extract(.tirePressure, from: data))
                        }
                        guard data.drive_state != nil else { continue }
                        self.engine.notePushActivity()
                        let gapMs = lastFrameAt.map { Int((now.timeIntervalSince($0) * 1000).rounded()) } ?? 0
                        lastFrameAt = now
                        let incoming = StateFields.driveValues(from: data)
                        let vcsecGear = self.live.items[.gear]?.value
                        self.diagnostics.applyPushedDrive(values: incoming, vcsecGear: vcsecGear, intervalMs: gapMs, now: now)
                    }
                }
                defer { listener.cancel() }

                let sub = try await vehicle.subscribeDriveState(durationSeconds: 60, maxUpdateRateMs: 20, timeout: nil)
                guard case .success = onEnum(of: sub) else {
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                    continue
                }

                var subscribedAt = Date()
                var lastUpgradeAt = Date.distantPast
                lastAnyPushAt = subscribedAt
                while !Task.isCancelled,
                      isActive,
                      !engine.keyGate.isReplaceWanted,
                      case .connected(let cur) = link,
                      cur.vehicle === vehicle,
                      diagnostics.sleepStatus == "AWAKE" {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    let now = Date()
                    // 检测到加密字段需要升级协商 PII 公钥：不断开监听流，每 3 秒原地平滑升级下一个公钥格式（试完即止，不死循环）。
                    if vehicle.needsDriveSubscriptionUpgrade && now.timeIntervalSince(lastUpgradeAt) >= 3 {
                        lastUpgradeAt = now
                        let upgrade = try await vehicle.subscribeDriveState(durationSeconds: 60, maxUpdateRateMs: 20, timeout: nil)
                        if case .success = onEnum(of: upgrade) {
                            subscribedAt = Date()
                        }
                        continue
                    }
                    // 超过 20 秒未收到任何推送帧（大于 pingSeconds=15s，避免停车静止误判），跳出重建订阅。
                    if now.timeIntervalSince(lastAnyPushAt) > 20 {
                        break
                    }
                    // 每 45 秒提前续订一次（60 秒有效期留 15 秒余量），仅明确成功才重置计时。
                    if now.timeIntervalSince(subscribedAt) >= 45 {
                        let renew = try await vehicle.subscribeDriveState(durationSeconds: 60, maxUpdateRateMs: 20, timeout: nil)
                        guard case .success = onEnum(of: renew) else {
                            break
                        }
                        subscribedAt = Date()
                    }
                }
                // 退到后台或主动让出钥匙时，尽力发送一次短超时取消订阅，避免车机继续空推残留大包挤占 BLE。
                if !isActive || engine.keyGate.isReplaceWanted,
                   case .connected(let cur) = link,
                   cur.vehicle === vehicle {
                    _ = try? await vehicle.cancelDriveSubscription(timeout: Timeouts.shared.seconds(seconds: 1.0))
                }
            } catch {
                try? await Task.sleep(nanoseconds: 1_500_000_000)
            }
        }
    }
}
