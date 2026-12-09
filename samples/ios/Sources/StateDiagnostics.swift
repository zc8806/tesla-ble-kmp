import Foundation

// Query 탭의 상태 진단(SFR-023): 사용자가 버튼을 눌렀을 때만 `getState` 를 한 번 보내고, 값은 화면에만 보여 준다.
// 이 파일은 라이브러리(Kotlin) 타입이 없는 순수 규칙과 화면 상태다. 규칙의 정본: `samples/documents/md/04-monitor-app.md` §State diagnostics.
// 라이브러리 호출 순서의 정본: `documents/md/14-lib-reading-state.md` A8.2(`getState` 는 세션을 만들지도 차를 깨우지도 않는다).

/// 진단 버튼. `StateCategory` 12개 전부이고 순서는 `14-lib-reading-state.md` A8.1 의 표가 아니라 화면 순서다(기존 셋이 앞).
/// 한 번에 한 범주만 보낸다(여러 범주를 합친 요청은 없다, A8).
enum DiagnosticCategory: String, CaseIterable, Sendable, Identifiable {
    case drive, media, mediaDetail
    case charge, climate, location, closures, tirePressure, softwareUpdate
    case chargeSchedule, preconditioningSchedule, parentalControls

    var id: Self { self }

    var title: String {
        switch self {
        case .drive: return "Drive"
        case .media: return "Media"
        case .mediaDetail: return "MediaDetail"
        case .charge: return "Charge"
        case .climate: return "Climate"
        case .location: return "Location"
        case .closures: return "Closures"
        case .tirePressure: return "TirePressure"
        case .softwareUpdate: return "SoftwareUpdate"
        case .chargeSchedule: return "ChargeSchedule"
        case .preconditioningSchedule: return "PreconditioningSchedule"
        case .parentalControls: return "ParentalControls"
        }
    }

    /// 로그에 쓰는 이름(`StateCategory` 의 Kotlin 이름).
    var logName: String {
        switch self {
        case .drive: return "DRIVE"
        case .media: return "MEDIA"
        case .mediaDetail: return "MEDIA_DETAIL"
        case .charge: return "CHARGE"
        case .climate: return "CLIMATE"
        case .location: return "LOCATION"
        case .closures: return "CLOSURES"
        case .tirePressure: return "TIRE_PRESSURE"
        case .softwareUpdate: return "SOFTWARE_UPDATE"
        case .chargeSchedule: return "CHARGE_SCHEDULE"
        case .preconditioningSchedule: return "PRECONDITIONING_SCHEDULE"
        case .parentalControls: return "PARENTAL_CONTROLS"
        }
    }
}

/// 화면에 보이는 한 줄. 값은 화면에만 간다(로그와 `observe` 줄로는 가지 않는다, FR-112).
/// `presentKeys` 는 이 줄을 만든 proto 필드 중 **차가 보낸 것**의 이름이다(이름만, 값 아님). 로그에는 이 이름만 간다.
struct StateField: Equatable, Sendable {
    let label: String
    let value: String
    let presentKeys: [String]

    init(label: String, value: String, presentKeys: [String] = []) {
        self.label = label
        self.value = value
        self.presentKeys = presentKeys
    }
}

/// 조회가 끝나지 않은 이유. 오류 문구는 **종류**만 담는다(차량이 보낸 글은 담지 않는다).
enum StateFault: Equatable, Sendable {
    /// `Uncertain(ProtocolFault(RESPONSE_MTU_EXCEEDED))`: 차가 요청을 받았고 응답이 너무 커서 데이터가 오지 않았다.
    case responseTooLarge
    /// `Timeout`: `afterSend` 가 참이면 첫 BLE 쓰기를 시작한 뒤 응답이 없었다(보냈을 수 있음). 거짓이면 쓰기를 시작하기 전(또는 차가 재시도를 요청한 뒤 기다리는 중)에 시간이 다했다. `TimeoutNote` 참고.
    case noReply(afterSend: Bool)
    /// `Failure(NoSession)`: 요청을 보내지 않았다(세션이 없거나 차가 캐시된 세션을 받아들이지 않았다).
    case noSession
    /// 그 밖의 오류. 값은 오류 타입 이름이다.
    case other(String)

    /// 로그에 남는 이름(오류 종류만).
    var logName: String {
        switch self {
        case .responseTooLarge: return "ResponseTooLarge"
        case .noReply(let afterSend): return "Timeout(afterSend=\(afterSend))"
        case .noSession: return "NoSession"
        case .other(let name): return name
        }
    }

    var text: String {
        switch self {
        case .responseTooLarge:
            return L("차량이 응답했지만 응답이 너무 커서 데이터가 오지 않았습니다(RESPONSE_MTU_EXCEEDED). 차량은 닿는 상태입니다")
        case .noReply(let afterSend):
            return afterSend
                ? L("시간 안에 응답이 없습니다(수면 중이거나, 응답이 사라졌거나, 링크가 끊겼을 수 있습니다). \(TimeoutNote.read(afterSend: true))")
                : L("시간이 다했습니다. \(TimeoutNote.read(afterSend: false))")
        case .noSession:
            return L("Infotainment 세션이 없어 보내지 않았습니다. 다시 누르면 세션을 새로 시작합니다")
        case .other(let name):
            return L("오류: \(name)")
        }
    }
}

/// 요청을 차량에 보내지 않은 이유.
enum NotSentReason: Equatable, Sendable {
    case asleep
    case sleepUnknown
    case sleepReadFailed(StateFault)
    case sessionFailed(StateFault)

    var logName: String {
        switch self {
        case .asleep: return "asleep"
        case .sleepUnknown: return "sleepUnknown"
        case .sleepReadFailed(let f): return "sleepReadFailed:\(f.logName)"
        case .sessionFailed(let f): return "sessionFailed:\(f.logName)"
        }
    }

    var text: String {
        switch self {
        case .asleep:
            return L("차량이 수면 중입니다. 요청을 보내지 않았습니다")
        case .sleepUnknown:
            return L("수면 상태를 알 수 없습니다(UNKNOWN). 요청을 보내지 않았습니다")
        case .sleepReadFailed(let f):
            return L("수면 상태를 읽지 못해 요청을 보내지 않았습니다. \(f.text)")
        case .sessionFailed(let f):
            return L("Infotainment 세션을 시작하지 못해 요청을 보내지 않았습니다. \(f.text)")
        }
    }
}

/// 조회 한 번의 결과. `Success` / `Uncertain` / `Failure` 는 라이브러리 결과이고 `NotSent` 는 샘플이 보내기 전에 멈춘 경우다.
enum StateOutcome: Equatable, Sendable {
    case success
    case uncertain(StateFault)
    case failure(StateFault)
    case notSent(NotSentReason)

    var kind: String {
        switch self {
        case .success: return "Success"
        case .uncertain: return "Uncertain"
        case .failure: return "Failure"
        case .notSent: return "NotSent"
        }
    }

    var text: String {
        switch self {
        case .success: return L("성공")
        case .uncertain(let f): return L("불확실: \(f.text). 다시 보내지 않았습니다")
        case .failure(let f): return L("실패: \(f.text)")
        case .notSent(let r): return L("보내지 않음: \(r.text)")
        }
    }
}

/// 로그에 남는 것의 전부: 범주, 결과, 소요 시간, 오류 종류, (성공이면) 차가 보낸 필드의 **이름**. 값은 담을 자리가 없다.
/// 위치·경로·곡 제목 같은 값은 이 타입으로 올 길이 없다(`14-lib-reading-state.md` A8.3 "Do not log a result", FR-112).
struct StateLogEntry: Equatable, Sendable {
    let category: DiagnosticCategory
    let outcome: String
    /// `error` 또는 `reason`, 그리고 그 값. 성공이면 `nil`.
    let detail: (key: String, value: String)?
    let durationMs: Int
    /// 성공한 응답에서 차가 보낸 필드 이름. 성공이 아니면 `nil`(줄에 넣지 않는다). 빈 배열은 "필드 없는 응답".
    let present: [String]?

    init(category: DiagnosticCategory, outcome: String, detail: (key: String, value: String)?, durationMs: Int, present: [String]? = nil) {
        self.category = category
        self.outcome = outcome
        self.detail = detail
        self.durationMs = durationMs
        self.present = present
    }

    static func == (lhs: StateLogEntry, rhs: StateLogEntry) -> Bool {
        lhs.category == rhs.category && lhs.outcome == rhs.outcome && lhs.durationMs == rhs.durationMs
            && lhs.detail?.key == rhs.detail?.key && lhs.detail?.value == rhs.detail?.value && lhs.present == rhs.present
    }

    /// 로그 줄의 `summary`. 예: `durationMs=210 present=[battery_level, charging_state]`.
    var summary: String {
        var text = "durationMs=\(durationMs)"
        if let detail { text += " \(detail.key)=\(detail.value)" }
        if let present { text += " present=\(LogLine.listText(present))" }
        return text
    }
}

/// 조회 한 번의 결과와 화면에 보일 값. 값은 이 연결에서 읽은 것이라 연결이 바뀌면 버린다.
struct StateReading: Equatable, Sendable {
    let category: DiagnosticCategory
    let outcome: StateOutcome
    let at: Date
    let durationMs: Int
    let fields: [StateField]

    /// 차가 보낸 필드의 이름(이름만). 화면의 "받은 필드"와 로그의 `present` 가 이것이다.
    var presentKeys: [String] { StateCategoryFields.presentKeys(fields) }

    /// 로그용 요약. `fields` 의 값은 여기를 지나가지 않는다. 필드 이름(`presentKeys`)만 간다.
    var logEntry: StateLogEntry {
        let detail: (key: String, value: String)?
        var present: [String]?
        switch outcome {
        case .success: detail = nil; present = presentKeys
        case .uncertain(let f), .failure(let f): detail = ("error", f.logName)
        case .notSent(let r): detail = ("reason", r.logName)
        }
        return StateLogEntry(category: category, outcome: outcome.kind, detail: detail, durationMs: durationMs, present: present)
    }
}

/// `vehicleStatus()` 의 수면 상태.
enum SleepRead: Equatable, Sendable {
    case awake, asleep, unknown
    /// `vehicleStatus()` 가 실패했거나 불확실했다.
    case failed(StateFault)

    /// Kotlin enum 이름(`AWAKE`, `ASLEEP`, `UNKNOWN`). 모르는 값은 깨어 있는 것으로 치지 않는다.
    static func from(name: String) -> SleepRead {
        switch name {
        case "AWAKE": return .awake
        case "ASLEEP": return .asleep
        default: return .unknown
        }
    }

    /// 버튼 활성에 쓰는 이름.
    var name: String? {
        switch self {
        case .awake: return "AWAKE"
        case .asleep: return "ASLEEP"
        case .unknown: return "UNKNOWN"
        case .failed: return nil
        }
    }
}

enum StateSessionOutcome: Equatable, Sendable {
    case ready
    case failed(StateFault)
}

/// `getState` 한 번의 결과. 값은 이미 이름 붙은 필드로만 옮겨졌다(`VehicleData` 전체를 들고 다니지 않는다).
enum StateFetch: Equatable, Sendable {
    case success([StateField])
    case uncertain(StateFault)
    case failure(StateFault)
}

/// `DriveState` 등 범주별 원시 값 묶음.

// MARK: - 값 표시

struct DriveValues: Sendable, Equatable {
    var speed: Int?
    var speedFloat: Float?
    var shift: String?
    var power: Int?
    var odometer: Int?
    var timestamp: Int64?
}

struct MediaValues: Sendable, Equatable {
    var playback: String?
    var volume: Float?
    var title: String?
    var artist: String? = nil
    var timestamp: Int64?
}

struct MediaDetailValues: Sendable, Equatable {
    var duration: Int?
    var elapsed: Int?
    var album: String? = nil
    var station: String? = nil
    var timestamp: Int64?
}

struct StateInputs: Sendable, Equatable {
    var connected: Bool
    var hasKey: Bool
    var enrolled: Bool
    /// 마지막으로 읽은 수면 상태(`AWAKE`, `ASLEEP`, `UNKNOWN`). 읽은 적이 없으면 `UNKNOWN`.
    var sleep: String
    var busy: Bool
}

enum AuxPollOutcome: Equatable, Sendable {
    case skipped
    case succeeded
    case failed
}

enum StateDiagnostics {
    static let absent = "—"
    static var unitUnknown: String { L("단위 미확인") }

    // MARK: 버튼

    /// 일반 버튼: 연결, 개인키, 등록된 키, 최근 `vehicleStatus()` 의 `AWAKE` 가 모두 있어야 켠다. `UNKNOWN` 은 끈다.
    static func buttonsEnabled(_ i: StateInputs) -> Bool {
        i.connected && i.hasKey && i.enrolled && i.sleep == "AWAKE" && !i.busy
    }

    /// 잠든 차 실험 버튼: 수면 확인만 건너뛴다. 연결, 개인키, 등록된 키는 그대로 필요하다.
    static func experimentEnabled(_ i: StateInputs) -> Bool {
        i.connected && i.hasKey && i.enrolled && !i.busy
    }

    /// 버튼이 꺼진 이유(켜져 있으면 `nil`). 실험 버튼은 수면을 따지지 않는다.
    static func disabledHint(_ i: StateInputs, experiment: Bool = false) -> String? {
        if i.busy { return L("조회 중입니다") }
        if !i.connected { return L("차량에 연결되어 있지 않습니다") }
        if !i.hasKey { return L("키 없이 연결되었습니다. 연결을 끊고 다시 연결하세요") }
        if !i.enrolled { return L("등록된 키가 필요합니다. 키·제어 탭에서 등록을 확인하세요") }
        if experiment { return nil }
        switch i.sleep {
        case "AWAKE": return nil
        case "ASLEEP": return L("차량이 수면 중입니다. 일반 버튼은 꺼 둡니다(실험 버튼은 수면 확인을 건너뜁니다)")
        default: return L("수면 상태를 아직 모릅니다(UNKNOWN). 다음 vehicleStatus() 결과를 기다립니다")
        }
    }

    // MARK: 값

    /// 속도는 원시 값과 "단위 미확인". 없는 값은 `—`. 0으로 바꾸지 않고 km/h 로 바꾸지 않는다(`14-lib-reading-state.md` A8.5).
    static func speedText(_ raw: Int?) -> String {
        raw.map { "\($0) (\(unitUnknown))" } ?? absent
    }

    static func fields(drive v: DriveValues) -> [StateField] {
        [
            named("speed", speedText(v.speed), v.speed != nil),
            named("speed_float", v.speedFloat.map { "\(number($0)) (\(unitUnknown))" } ?? absent, v.speedFloat != nil),
            named("shift_state", v.shift ?? absent, v.shift != nil),
            named("power", text(v.power), v.power != nil),
            named("odometer_in_hundredths_of_a_mile", text(v.odometer), v.odometer != nil),
            named("timestamp", v.timestamp.map { String($0) } ?? absent, v.timestamp != nil),
        ]
    }

    /// 合并 `VehicleDataSubscription` 增量 `DriveState` 帧并处理 Tesla 固件静止时清空速度字段（`nil`）的特性：
    /// - 行驶中若增量帧只更新了 `power` 等字段而省略速度，则在 5 秒有效期内保留上一帧车速，绝不闪跳 `0`；
    /// - 挂 P 档，或低速（`<= 2.5 mph` ≈ `4.0 km/h`）刹停至静止时车机发来 `speed = nil`，归一为明确 `0`，确保仪表盘与测速页立刻归零就绪。
    static func mergePushedDrive(
        previous: DriveValues?,
        previousAt: Date?,
        incoming: DriveValues,
        vcsecGear: String? = nil,
        now: Date = Date()
    ) -> DriveValues {
        let shift = incoming.shift ?? previous?.shift
        let power = incoming.power ?? previous?.power
        let odometer = incoming.odometer ?? previous?.odometer
        let timestamp = incoming.timestamp ?? previous?.timestamp

        let speedFloat: Float?
        let speed: Int?
        if incoming.speedFloat != nil || incoming.speed != nil {
            speedFloat = incoming.speedFloat ?? incoming.speed.map { Float($0) }
            speed = incoming.speed ?? incoming.speedFloat.map { Int($0.rounded()) }
        } else {
            let isParked = shift == "P" || vcsecGear == "PARK"
            let prevMph = previous?.speedFloat.map(Double.init) ?? previous?.speed.map(Double.init)
            let prevFresh = previousAt.map { now.timeIntervalSince($0) < 5.0 } ?? false
            if isParked {
                speedFloat = 0
                speed = 0
            } else if let prevMph, prevMph > 2.5, prevFresh {
                speedFloat = previous?.speedFloat
                speed = previous?.speed
            } else {
                speedFloat = 0
                speed = 0
            }
        }
        return DriveValues(
            speed: speed,
            speedFloat: speedFloat,
            shift: shift,
            power: power,
            odometer: odometer,
            timestamp: timestamp
        )
    }

    /// 곡 제목(`now_playing_title`)과 아티스트(`now_playing_artist`)는 화면에만 나온다. 로그로는 `StateLogEntry` 를 거치지 않고는 나갈 길이 없다.
    static func fields(media v: MediaValues) -> [StateField] {
        [
            named("media_playback_status", v.playback ?? absent, v.playback != nil),
            named("audio_volume", v.volume.map(number) ?? absent, v.volume != nil),
            named("now_playing_title", v.title ?? absent, v.title != nil),
            named("now_playing_artist", v.artist ?? absent, v.artist != nil),
            named("timestamp", v.timestamp.map { String($0) } ?? absent, v.timestamp != nil),
        ]
    }

    static func fields(detail v: MediaDetailValues) -> [StateField] {
        [
            named("now_playing_duration", text(v.duration), v.duration != nil),
            named("now_playing_elapsed", text(v.elapsed), v.elapsed != nil),
            named("now_playing_album", v.album ?? absent, v.album != nil),
            named("now_playing_station", v.station ?? absent, v.station != nil),
            named("timestamp", v.timestamp.map { String($0) } ?? absent, v.timestamp != nil),
        ]
    }

    /// 이 세 범주의 줄은 라벨이 곧 proto 필드 이름이다. 차가 보냈으면 그 이름이 `presentKeys` 에 간다.
    private static func named(_ name: String, _ value: String, _ present: Bool) -> StateField {
        StateField(label: name, value: value, presentKeys: present ? [name] : [])
    }

    private static func text(_ n: Int?) -> String { n.map { String($0) } ?? absent }

    private static func number(_ f: Float) -> String { String(format: "%g", Double(f)) }
}

// MARK: - 라이브러리와의 이음매

/// 한 연결에 대한 호출. 조회를 시작할 때 한 번 얻고 이후의 호출은 모두 이 연결에 한다(중간에 연결이 바뀌어도 새 연결로 보내지 않는다).
/// `wakeUp()` 은 여기에 없다: 이 화면은 깨우는 호출을 하지 않는다.
protocol StateLink: Sendable {
    /// `vehicleStatus(timeout: nil)` 로 수면 상태를 읽는다(세션도 키도 필요 없다).
    func readSleep() async -> SleepRead
    /// `startSession(INFOTAINMENT)`. 이미 `Ready` 이면 요청 없이 성공하고 세션을 새로 만들지 않는다.
    func ensureInfotainmentSession() async -> StateSessionOutcome
    /// `getState(category, timeout)` 한 번. 다시 보내지 않는다. `timeoutMs == nil` 이면 라이브러리 기본값(5초).
    func getState(_ category: DiagnosticCategory, timeoutMs: Int64?) async -> StateFetch
}

extension StateLink {
    func getState(_ category: DiagnosticCategory) async -> StateFetch {
        await getState(category, timeoutMs: nil)
    }
}

protocol StateDiagnosticsBackend: Sendable {
    /// 지금 연결의 호출 묶음. 연결이 없으면 `nil`.
    func open() -> StateLink?
    func stamp() -> String
    func writeLog(_ entry: StateLogEntry, startedAt: String)
}

// MARK: - 화면 상태

/// Query 탭 상태 진단의 화면 상태. 조회는 사용자 동작으로만 하고 자동으로 다시 하지 않는다.
/// 키를 바꾸는 중이거나 다른 탭의 키 동작이 도는 동안은 시작하지 않고, 도는 동안은 키 교체가 시작하지 못한다(`KeyOperationGate`).
@MainActor
final class StateDiagnosticsModel: ObservableObject {
    @Published private(set) var reading: StateReading?
    /// 이 연결에서 마지막으로 성공한 수동 Drive 조회(Live의 두 영역 화면이 속도를 보일 때 쓴다, SFR-024). 새로 조회하지 않고 읽기만 한다. 연결이 바뀌면 지운다.
    @Published private(set) var lastDrive: StateReading?
    /// 仪表盘低频轮询得到的最近一次空调状态（车内/车外温度）。连接变化时清空。
    @Published private(set) var lastClimate: StateReading?
    /// 仪表盘低频轮询得到的最近一次媒体状态（播放状态/曲目名）。连接变化时清空。
    @Published private(set) var lastMedia: StateReading?
    /// 仪表盘低频轮询得到的最近一次媒体进度（总时长/已播时长）。连接变化时清空。
    @Published private(set) var lastMediaDetail: StateReading?
    /// 仪表盘低频轮询得到的最近一次胎压（四轮 bar）。连接变化时清空。
    @Published private(set) var lastTirePressure: StateReading?
    /// 仪表盘低频轮询得到的最近一次充电/续航状态（电量百分比、续航里程）。连接变化时清空。
    @Published private(set) var lastCharge: StateReading?
    /// 돌고 있는 조회의 범주.
    @Published private(set) var running: DiagnosticCategory?
    /// 조회를 시작하지 못한 이유(결과가 아니다).
    @Published private(set) var notice: String?
    @Published private(set) var inputs = StateInputs(connected: false, hasKey: false, enrolled: false, sleep: "UNKNOWN", busy: false)

    var sleepStatus: String { inputs.sleep }

    private let backend: StateDiagnosticsBackend
    private let gate: KeyOperationGate
    private let otherOperationRunning: @MainActor () -> Bool
    /// 연결이 바뀔 때마다 올라간다. 늦게 끝난 조회가 새 연결의 화면을 덮지 않게 한다.
    private var generation = 0
    /// 이 모델이 열어 둔 키 문(`KeyOperationGate`) 수. 다른 동작이 있는지 가를 때 내 것은 뺀다.
    private var ownOperations = 0
    /// 当前连接的 Infotainment 会话是否已确认就绪（连接切换或收到 `noSession` 时重置）。
    private var infotainmentSessionReady = false
    /// 当前连接上最近一次合并后的增量 `DriveValues` 与时间戳（用于增量帧补全与加减速检测）。
    private var lastPushedDriveValues: DriveValues?
    private var lastPushedDriveAt: Date?
    private var lastObservedSpeedMph: Double?
    private var lastSpeedChangeAt: Date = .distantPast

    /// 辅助低频轮询短超时（1.5 秒）。
    static let auxiliaryTimeoutMs: Int64 = 1500

    init(
        backend: StateDiagnosticsBackend, gate: KeyOperationGate,
        otherOperationRunning: @escaping @MainActor () -> Bool = { false }
    ) {
        self.backend = backend
        self.gate = gate
        self.otherOperationRunning = otherOperationRunning
    }

    convenience init(engine: MonitorEngine, otherOperationRunning: @escaping @MainActor () -> Bool) {
        self.init(backend: LiveStateBackend(engine: engine), gate: engine.keyGate, otherOperationRunning: otherOperationRunning)
    }

    // MARK: 입력 변화 (MonitorModel 이 부른다)

    func connectionChanged(connected: Bool, hasKey: Bool) {
        let keyed = connected && hasKey
        guard connected != inputs.connected || keyed != inputs.hasKey else { return }
        generation += 1
        inputs.connected = connected
        inputs.hasKey = keyed
        inputs.sleep = "UNKNOWN" // 새 연결에서 아직 읽지 않았다
        inputs.busy = false
        running = nil
        reading = nil // 값은 읽은 연결의 것이다
        lastDrive = nil
        lastClimate = nil
        lastMedia = nil
        lastMediaDetail = nil
        lastTirePressure = nil
        lastCharge = nil
        notice = nil
        infotainmentSessionReady = false
        lastPushedDriveValues = nil
        lastPushedDriveAt = nil
        lastObservedSpeedMph = nil
        lastSpeedChangeAt = .distantPast
    }

    func enrollmentChanged(_ enrolled: Bool) {
        inputs.enrolled = enrolled
    }

    /// 성공한 `vehicleStatus()` 의 수면 상태(모니터의 주기 조회). 연결이 없으면 무시한다.
    func sleepQueried(_ name: String) {
        guard inputs.connected else { return }
        inputs.sleep = name
    }

    // MARK: 조회

    /// 조회 한 번. `ignoringSleep` 은 잠든 차 실험이고 수면 확인만 건너뛴다.
    /// 순서: `vehicleStatus()`(수면) → `startSession(INFOTAINMENT)` → `getState` 한 번. 다시 보내지 않고 `wakeUp()` 을 부르지 않는다.
    func run(_ category: DiagnosticCategory, ignoringSleep: Bool) async {
        guard running == nil else { return } // 두 번 누름
        let ready = ignoringSleep ? StateDiagnostics.experimentEnabled(inputs) : StateDiagnostics.buttonsEnabled(inputs)
        guard ready else {
            notice = StateDiagnostics.disabledHint(inputs, experiment: ignoringSleep) ?? L("지금은 조회할 수 없습니다")
            return
        }
        // 키를 바꾸는 중이거나 다른 탭의 키 동작이 도는 중이면 시작하지 않는다.
        if otherOperationRunning() || gate.activeOperations > ownOperations || !gate.beginOperation() {
            notice = L("다른 키 동작이 진행 중이라 지금은 조회하지 않습니다. 끝난 뒤 다시 누르세요")
            return
        }
        ownOperations += 1
        defer {
            ownOperations -= 1
            gate.endOperation()
        }
        guard let link = backend.open() else {
            notice = L("차량에 연결되어 있지 않습니다")
            return
        }
        notice = nil
        let started = generation
        running = category
        inputs.busy = true
        let startedStamp = backend.stamp()
        let startedAt = Date()

        let (outcome, fields) = await execute(link, category, ignoringSleep: ignoringSleep, generation: started)

        // 연결이 바뀌었으면 이 결과는 옛 연결의 것이다: 화면에도 로그에도 올리지 않는다.
        guard started == generation else { return }
        let reading = StateReading(
            category: category, outcome: outcome, at: Date(),
            durationMs: max(0, Int((Date().timeIntervalSince(startedAt) * 1000).rounded())), fields: fields
        )
        self.reading = reading
        if category == .drive, outcome == .success { lastDrive = reading }
        if category == .climate, outcome == .success { lastClimate = reading }
        if category == .media, outcome == .success { lastMedia = reading }
        if category == .mediaDetail, outcome == .success { lastMediaDetail = reading }
        if category == .tirePressure, outcome == .success { lastTirePressure = reading }
        if category == .charge, outcome == .success { lastCharge = reading }
        running = nil
        inputs.busy = false
        backend.writeLog(reading.logEntry, startedAt: startedStamp)
    }

    /// 订阅建链成功后标记 Infotainment 会话就绪，允许仪表盘辅助状态（空调/音乐/胎压/续航）低频拉取。
    func markInfotainmentSessionReady() {
        infotainmentSessionReady = true
    }

    /// 车速是否正在加减速变化（窗口期内辅助轮询 100% 让出 BLE 带宽，保证车速零阻塞）。
    func isSpeedActivelyChanging(now: Date = Date(), quietWindow: TimeInterval = 2.5) -> Bool {
        now.timeIntervalSince(lastSpeedChangeAt) < quietWindow
    }

    /// 应用 `VehicleDataSubscription` 主动推送的 `DriveState` 增量值，自动补全缺省字段并更新加减速活跃窗口。
    func applyPushedDrive(
        values incoming: DriveValues,
        vcsecGear: String? = nil,
        intervalMs: Int,
        now: Date = Date()
    ) {
        guard inputs.connected else { return }
        infotainmentSessionReady = true
        let merged = StateDiagnostics.mergePushedDrive(
            previous: lastPushedDriveValues,
            previousAt: lastPushedDriveAt,
            incoming: incoming,
            vcsecGear: vcsecGear,
            now: now
        )
        if let mph = merged.speedFloat.map(Double.init) ?? merged.speed.map(Double.init) {
            if let prev = lastObservedSpeedMph {
                if abs(mph - prev) >= 0.4 {
                    lastSpeedChangeAt = now
                    lastObservedSpeedMph = mph
                }
            } else {
                lastObservedSpeedMph = mph
            }
        }
        lastPushedDriveValues = merged
        lastPushedDriveAt = now
        lastDrive = StateReading(
            category: .drive,
            outcome: .success,
            at: now,
            durationMs: max(0, intervalMs),
            fields: StateDiagnostics.fields(drive: merged)
        )
    }

    /// 应用 `VehicleDataSubscription` 主动推送的 `DriveState` 字段列表（供测试及直接注入使用）。
    func applyPushedDrive(fields: [StateField], intervalMs: Int) {
        guard inputs.connected else { return }
        infotainmentSessionReady = true
        lastDrive = StateReading(
            category: .drive, outcome: .success, at: Date(),
            durationMs: max(0, intervalMs), fields: fields
        )
    }

    /// 应用 `VehicleDataSubscription` 合并推送的仪表盘辅助状态（如 `.climate` / `.charge` / `.media` 等），免去 `getState` 轮询抢占通道。
    func applyPushedAuxiliary(_ category: DiagnosticCategory, fields: [StateField]) {
        guard inputs.connected else { return }
        infotainmentSessionReady = true
        let reading = StateReading(
            category: category, outcome: .success, at: Date(), durationMs: 0, fields: fields
        )
        switch category {
        case .climate: lastClimate = reading
        case .charge: lastCharge = reading
        case .media: lastMedia = reading
        case .mediaDetail: lastMediaDetail = reading
        case .tirePressure: lastTirePressure = reading
        default: break
        }
    }

    /// 仪表盘低频辅助轮询（`.climate` / `.media` / `.mediaDetail` / `.tirePressure` / `.charge`）。
    /// 只在 Infotainment 会话已就绪且没有手动查询/钥匙替换时发一次，不改 Query 页 `reading` 也不写日志；
    /// 返回 `.failed` 时调用方立即执行长退避，杜绝超时请求在车机侧排队阻塞车速推送。
    @discardableResult
    func pollAuxiliary(_ category: DiagnosticCategory, timeoutMs: Int64 = StateDiagnosticsModel.auxiliaryTimeoutMs) async -> AuxPollOutcome {
        guard category == .climate || category == .media || category == .mediaDetail || category == .tirePressure || category == .charge else {
            return .skipped
        }
        guard infotainmentSessionReady, running == nil, !gate.isReplaceWanted,
              StateDiagnostics.buttonsEnabled(inputs), !otherOperationRunning(),
              gate.activeOperations == ownOperations, gate.beginOperation() else { return .skipped }
        ownOperations += 1
        defer {
            ownOperations -= 1
            gate.endOperation()
        }
        guard let link = backend.open() else { return .skipped }
        let started = generation
        let startedAt = Date()
        let fetch = await link.getState(category, timeoutMs: timeoutMs)
        guard started == generation else { return .skipped }
        if case .failure(.noSession) = fetch {
            infotainmentSessionReady = false
            return .failed
        }
        guard case .success(let fields) = fetch else { return .failed }
        let reading = StateReading(
            category: category, outcome: .success, at: Date(),
            durationMs: max(0, Int((Date().timeIntervalSince(startedAt) * 1000).rounded())), fields: fields
        )
        switch category {
        case .climate: lastClimate = reading
        case .media: lastMedia = reading
        case .mediaDetail: lastMediaDetail = reading
        case .tirePressure: lastTirePressure = reading
        case .charge: lastCharge = reading
        default: break
        }
        return .succeeded
    }

    private func execute(
        _ link: StateLink, _ category: DiagnosticCategory, ignoringSleep: Bool, generation started: Int
    ) async -> (StateOutcome, [StateField]) {
        if !ignoringSleep {
            let read = await link.readSleep()
            if started == generation, let name = read.name { inputs.sleep = name } // 성공한 읽기만 버튼 상태를 바꾼다
            switch read {
            case .awake: break
            case .asleep: return (.notSent(.asleep), [])
            case .unknown: return (.notSent(.sleepUnknown), [])
            case .failed(let f): return (.notSent(.sleepReadFailed(f)), [])
            }
        }
        // 이미 세션이 있으면 라이브러리가 요청 없이 성공한다. 캐시된 세션을 차가 받아들이지 않았다면
        // 이전 `getState` 의 `Failure(NoSession)` 이 세션을 `None` 으로 돌려 놓았으므로 여기서 새로 시작한다.
        if case .failed(let f) = await link.ensureInfotainmentSession() { return (.notSent(.sessionFailed(f)), []) }
        switch await link.getState(category) {
        case .success(let fields): return (.success, fields)
        case .uncertain(let f): return (.uncertain(f), [])
        case .failure(let f): return (.failure(f), [])
        }
    }
}
