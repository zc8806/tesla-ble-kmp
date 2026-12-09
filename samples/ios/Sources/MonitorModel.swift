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
    /// 经低延迟浮点速度微外推补偿后的实时整 km/h（0ms 直出，驻车/未连接为 nil）。
    @Published var liveSpeedKmh: Int? = nil

    private var lastRawSpeedKmh: Double?
    private var lastRawSpeedAt: Date?
    private var smoothedAccelKmhPerSec: Double = 0
    private var lastDriveRttMs: Int = 130
    private var speedTickerTask: Task<Swift.Void, Never>?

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
        // 车速优先 + 单通道串行交错辅助数据（参考 TPLAYER 实测策略）：
        // 严格 1-in-flight 零排队，P 挡不轮询车速、D/R 挡车速绝对优先并在帧间按需插入单包辅助状态。
        Task { [weak self] in
            await self?.runDriveSubscriptionLoop()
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
        isActive = phase != "background"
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

    private func logObserve(_ text: String) {
        engine.log.write(LogLine.observe(ts: engine.log.stamp(), text: text))
    }

    // MARK: - DriveState 0排队单路直读 + 浮点速度微外推补偿

    /// 更新原始浮点车速样本并计算平滑加速度（km/h/s），用于抵消 BLE 半程传输延迟（约 60~110ms）。
    private func updateSpeedSample(values: DriveValues, rttMs: Int, now: Date) {
        lastDriveRttMs = rttMs
        let rawMph: Double? = values.speedFloat.map(Double.init) ?? values.speed.map(Double.init)
        guard let mph = rawMph else { return }
        let kmh = max(0, mph * 1.609344)
        if kmh < 0.5 || live.items[.gear]?.value == "PARK" {
            lastRawSpeedKmh = 0
            lastRawSpeedAt = now
            smoothedAccelKmhPerSec = 0
            liveSpeedKmh = 0
            return
        }
        if let prevKmh = lastRawSpeedKmh, let prevAt = lastRawSpeedAt {
            let dt = now.timeIntervalSince(prevAt)
            if dt >= 0.04 && dt <= 0.6 {
                let instAccel = max(-35.0, min(35.0, (kmh - prevKmh) / dt))
                // 加减速换向时立刻跟随，避免松电门/刹车过冲
                if (instAccel > 0 && smoothedAccelKmhPerSec < 0) || (instAccel < 0 && smoothedAccelKmhPerSec > 0) {
                    smoothedAccelKmhPerSec = instAccel
                } else {
                    smoothedAccelKmhPerSec = smoothedAccelKmhPerSec * 0.45 + instAccel * 0.55
                }
            } else if dt > 0.6 {
                smoothedAccelKmhPerSec = 0
            }
        }
        lastRawSpeedKmh = kmh
        lastRawSpeedAt = now
        refreshProjectedSpeed(now: now)
    }

    private func refreshProjectedSpeed(now: Date) {
        guard let baseKmh = lastRawSpeedKmh, let baseAt = lastRawSpeedAt else { return }
        if baseKmh < 0.5 || live.items[.gear]?.value == "PARK" {
            if liveSpeedKmh != 0 { liveSpeedKmh = 0 }
            return
        }
        let elapsed = max(0, now.timeIntervalSince(baseAt))
        // 超过 0.5s 没收到新包时停止外推，防止漂移
        guard elapsed <= 0.5 else { return }
        let halfRttSec = min(0.11, Double(lastDriveRttMs) / 2000.0)
        let leadSec = min(0.16, halfRttSec + elapsed)
        let projected = max(0.0, baseKmh + smoothedAccelKmhPerSec * leadSec)
        let rounded = Int(projected.rounded())
        if liveSpeedKmh != rounded {
            liveSpeedKmh = rounded
        }
    }

    private func ensureSpeedTicker(running: Bool) {
        if running {
            guard speedTickerTask == nil else { return }
            speedTickerTask = Task<Swift.Void, Never> { [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 33_000_000) // 30Hz 帧间平滑步进
                    guard let self else { break }
                    self.refreshProjectedSpeed(now: Date())
                }
            }
        } else {
            speedTickerTask?.cancel()
            speedTickerTask = nil
        }
    }

    /// 零排队单路直读：
    /// - P 挡驻车：仅连上/切回 P 挡读 1 次，之后 0 轮询（等待 VCSEC 0ms 换挡广播唤醒）；
    /// - D/R 挡行驶（或打开测速页）：严格 1 路在途、0ms 无缝连发 `getState(DRIVE)`，杜绝车机内部排队，
    ///   同时启用 30Hz 浮点加速度微外推抵消最后 ~70ms 传输半程延迟。
    private func runDriveSubscriptionLoop() async {
        while !Task.isCancelled {
            guard isActive,
                  !engine.keyGate.isReplaceWanted,
                  case .connected(let box) = link,
                  StateDiagnostics.buttonsEnabled(diagnostics.inputs) else {
                ensureSpeedTicker(running: false)
                try? await Task.sleep(nanoseconds: 250_000_000)
                continue
            }
            let vehicle = box.vehicle
            do {
                let domains: Set<VehicleDomain> = [VehicleDomain.infotainment]
                let sess = try await vehicle.startSession(domains: domains, timeout: nil)
                switch onEnum(of: sess) {
                case .success:
                    logObserve("[app:drive] startSession=Success")
                case .failure(let f):
                    logObserve("[app:drive] startSession=Failure(\(f.error.message))")
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    continue
                case .uncertain(let u):
                    logObserve("[app:drive] startSession=Uncertain(\(u.error.message))")
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    continue
                }
                diagnostics.markInfotainmentSessionReady()

                var frameCount = 0
                var lastFrameAt: Date?
                var parkedSeeded = false
                var sessionBroken = false
                var driveFramesSinceAux = 0
                var auxLastAt: [DiagnosticCategory: Date] = [:]
                var auxBackoffUntil: [DiagnosticCategory: Date] = [:]
                var lastMediaTitle: String?

                // 首屏铺底顺序 + 行驶巡航刷新周期（秒）：速度绝对优先，低频串行交错不排队
                let auxOrder: [(DiagnosticCategory, TimeInterval)] = [
                    (.charge, 25),
                    (.climate, 25),
                    (.media, 8),
                    (.mediaDetail, 20),
                    (.tirePressure, 45),
                ]

                func nextDueAux(now: Date) -> (category: DiagnosticCategory, isInitial: Bool, overdue: TimeInterval)? {
                    guard dashboardVisible, !accelTestVisible else { return nil }
                    // 1. 优先补齐首屏缺失项（让仪表盘各卡片尽快亮起）
                    for (cat, _) in auxOrder {
                        if auxLastAt[cat] == nil, now >= (auxBackoffUntil[cat] ?? .distantPast) {
                            return (cat, true, .greatestFiniteMagnitude)
                        }
                    }
                    // 2. 巡航期挑超期最久的单个分类
                    var best: (DiagnosticCategory, TimeInterval)?
                    for (cat, interval) in auxOrder {
                        guard now >= (auxBackoffUntil[cat] ?? .distantPast) else { continue }
                        let elapsed = now.timeIntervalSince(auxLastAt[cat] ?? .distantPast)
                        if elapsed >= interval {
                            let overdue = elapsed - interval
                            if best == nil || overdue > best!.1 {
                                best = (cat, overdue)
                            }
                        }
                    }
                    return best.map { ($0.0, false, $0.1) }
                }

                func runOneAux(_ cat: DiagnosticCategory, timeoutMs: Int64) async {
                    let startedAt = Date()
                    let outcome = await diagnostics.pollAuxiliary(cat, timeoutMs: timeoutMs)
                    let doneAt = Date()
                    let rtt = max(1, Int((doneAt.timeIntervalSince(startedAt) * 1000).rounded()))
                    switch outcome {
                    case .succeeded:
                        let wasInitial = auxLastAt[cat] == nil
                        auxLastAt[cat] = doneAt
                        auxBackoffUntil[cat] = nil
                        engine.notePushActivity()
                        if cat == .media {
                            let title = diagnostics.lastMedia?.fields.first(where: { $0.label == "now_playing_title" })?.value
                            if title != lastMediaTitle {
                                lastMediaTitle = title
                                // 切歌时下次槽位立即补拉专辑/总时长/进度
                                auxLastAt[.mediaDetail] = .distantPast
                            }
                        }
                        if wasInitial {
                            logObserve("[app:aux] init category=\(cat.logName) rtt=\(rtt)ms")
                        }
                    case .failed:
                        auxBackoffUntil[cat] = doneAt.addingTimeInterval(10)
                        logObserve("[app:aux] category=\(cat.logName) outcome=failed rtt=\(rtt)ms backoff=10s")
                    case .skipped:
                        break
                    }
                }

                while !Task.isCancelled,
                      isActive,
                      !sessionBroken,
                      !engine.keyGate.isReplaceWanted,
                      case .connected(let cur) = link,
                      cur.vehicle === vehicle,
                      diagnostics.sleepStatus == "AWAKE" {
                    let gear = live.items[.gear]?.value
                    let activeDriving = (gear != nil && gear != "PARK") || accelTestVisible
                    if !activeDriving {
                        ensureSpeedTicker(running: false)
                        if !parkedSeeded {
                            parkedSeeded = true
                            let reqStart = Date()
                            let res = try? await vehicle.getState(
                                category: StateCategory.drive,
                                timeout: Timeouts.shared.seconds(seconds: 1.5)
                            )
                            if let res {
                                switch onEnum(of: res) {
                                case .success(let s):
                                    if let vd = s.value as? VehicleData {
                                        let now = Date()
                                        let rtt = max(1, Int((now.timeIntervalSince(reqStart) * 1000).rounded()))
                                        engine.notePushActivity()
                                        let incoming = StateFields.driveValues(from: vd)
                                        diagnostics.applyPushedDrive(
                                            values: incoming, vcsecGear: live.items[.gear]?.value,
                                            intervalMs: rtt, now: now
                                        )
                                        updateSpeedSample(values: incoming, rttMs: rtt, now: now)
                                    }
                                case .failure(let f):
                                    if f.error is VehicleErrorNoSession { sessionBroken = true }
                                case .uncertain:
                                    break
                                }
                            }
                            continue
                        }
                        // P 挡驻车：单通道串行刷新仪表盘辅助数据（车速 0 轮询），首屏 1 秒内全部亮起
                        if let due = nextDueAux(now: Date()) {
                            await runOneAux(due.category, timeoutMs: StateDiagnosticsModel.auxiliaryTimeoutMs)
                            continue
                        }
                        try? await Task.sleep(nanoseconds: 50_000_000)
                        continue
                    }

                    parkedSeeded = false
                    ensureSpeedTicker(running: true)
                    let reqStart = Date()
                    let res = try? await vehicle.getState(
                        category: StateCategory.drive,
                        timeout: Timeouts.shared.seconds(seconds: 0.45)
                    )
                    guard let res else { continue }
                    switch onEnum(of: res) {
                    case .success(let s):
                        guard let vd = s.value as? VehicleData else { continue }
                        let doneAt = Date()
                        let rtt = max(1, Int((doneAt.timeIntervalSince(reqStart) * 1000).rounded()))
                        let gapMs = lastFrameAt.map { max(1, Int((doneAt.timeIntervalSince($0) * 1000).rounded())) } ?? rtt
                        lastFrameAt = doneAt
                        frameCount += 1
                        driveFramesSinceAux += 1
                        engine.notePushActivity()
                        let incoming = StateFields.driveValues(from: vd)
                        diagnostics.applyPushedDrive(
                            values: incoming, vcsecGear: live.items[.gear]?.value,
                            intervalMs: rtt, now: doneAt
                        )
                        updateSpeedSample(values: incoming, rttMs: rtt, now: doneAt)
                        if frameCount == 1 || frameCount % 20 == 0 {
                            logObserve("[app:drive] n=\(frameCount) rtt=\(rtt)ms gap=\(gapMs)ms")
                        }
                        // 车速绝对优先门控：
                        // 1) 蓝牙链路健康（本帧 DRIVE RTT <= 320ms）才允许插帧；
                        // 2) 急加速/刹车（|accel| >= 2.0 km/h/s）时 100% 让给车速，仅首屏超 12 帧或巡航严重超期（>=60s）才兜底 1 帧；
                        // 3) 匀速/停稳时：首屏每 5 帧插 1 包、巡航每 10 帧最多插 1 包（速度占比 > 91%），短超时 450ms。
                        if rtt <= 320, let due = nextDueAux(now: doneAt) {
                            let speedChanging = abs(smoothedAccelKmhPerSec) >= 2.0
                            let allowAux: Bool
                            if speedChanging {
                                allowAux = (due.isInitial && driveFramesSinceAux >= 12)
                                    || (!due.isInitial && due.overdue >= 60 && driveFramesSinceAux >= 15)
                            } else {
                                let minGap = due.isInitial ? 5 : 10
                                allowAux = driveFramesSinceAux >= minGap
                            }
                            if allowAux {
                                driveFramesSinceAux = 0
                                await runOneAux(due.category, timeoutMs: 450)
                            }
                        }
                    case .failure(let f):
                        if f.error is VehicleErrorNoSession {
                            sessionBroken = true
                        } else {
                            try? await Task.sleep(nanoseconds: 50_000_000)
                        }
                    case .uncertain:
                        break
                    }
                }
                ensureSpeedTicker(running: false)
            } catch {
                ensureSpeedTicker(running: false)
                try? await Task.sleep(nanoseconds: 500_000_000)
            }
        }
    }
}
