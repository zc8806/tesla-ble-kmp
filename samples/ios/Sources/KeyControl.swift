import Foundation

// 키·제어 탭(SFR-018)의 순수 규칙. 라이브러리(Kotlin) 타입이 없어서 차량 없이 시험한다.
// 규칙의 정본: `samples/documents/md/05-key-control-tab.md`. Android 앱의 `KeyControl.kt` 와 같은 규칙이다.

/// 모니터 키가 차량에 등록되어 있는지(탭이 아는 만큼).
enum Enrollment: Sendable, Equatable {
    case unknown
    case checking
    case notEnrolled
    case enrolled
}

// MARK: - 단계 표

enum StepState: Sendable, Equatable {
    case done
    case todo
    case blocked
}

/// 단계 표의 입력(`05-key-control-tab.md` §Steps and enabling rules).
struct KeyControlInputs: Sendable, Equatable {
    /// 모니터 키가 있고 읽을 수 있다.
    var keyReady = false
    /// 폰 잠금 때문에 키를 읽을 수 없다.
    var keyLocked = false
    /// 저장된 키가 손상됐다(`stored key is corrupted`, 문서에 적힌 경우만). 그 밖의 읽기 오류는 여기에 들어오지 않는다.
    var keyCorrupted = false
    var vinSaved = false
    var connected = false
    /// 연결이 개인키를 가지고 맺어졌다(`Vehicle.hasKey`). 키 없이 연결되면 세션·명령이 안 된다.
    var hasKey = false
    var enrollment = Enrollment.unknown
    /// 이 탭의 라이브러리 호출이 진행 중이다.
    var busy = false
}

struct StepInfo: Sendable, Equatable {
    let state: StepState
    let hint: String
    let buttonEnabled: Bool
}

/// 네 단계의 상태·힌트·버튼 활성 여부를 입력에서 계산한다(순수 함수).
struct KeyControlSteps: Sendable, Equatable {
    static var keyLockedHint: String { L("폰을 잠금 해제한 뒤 다시 누르세요") }
    static var noVinHint: String { L("Live 탭에서 VIN을 저장하세요") }
    static var finishFirstHint: String { L("1·2단계를 먼저 끝내세요") }
    static var notEnrolledHint: String { L("키를 차량에 등록하면 버튼이 켜집니다") }
    static var keyCorruptedHint: String { L("저장된 키가 손상되었습니다. '키 삭제 후 다시 만들기'로 복구하세요(옛 키는 복구할 수 없음)") }
    static var noKeyConnectedHint: String { L("키 없이 연결됨 — 연결 끊기 후 다시 연결하세요") }

    let key: StepInfo
    let connect: StepInfo
    let enroll: StepInfo
    let control: StepInfo
    /// "등록 상태 확인" 버튼. 이미 등록으로 보여도 다시 확인할 수 있다(차량에서 키를 지웠을 수 있다).
    let checkEnrollmentEnabled: Bool
    /// "상태 새로고침" 버튼. `vehicleStatus()` 는 키 없이도 되므로 연결만 필요하다.
    let refreshStatusEnabled: Bool
    /// 키 없이 연결되어 있다: 2단계 버튼이 "연결 끊고 다시 연결"이 된다(Android와 같다).
    let reconnectNeeded: Bool
    /// "키 삭제 후 다시 만들기" 버튼(SFR-020). 읽을 수 있는 키가 있거나 문서에 적힌 손상된 키이고 다른 호출이 없을 때만. 연결은 필요 없다. 잠금이면 끈다. 그 밖의 오류는 끈다.
    let replaceKeyEnabled: Bool

    init(_ i: KeyControlInputs) {
        let idle = !i.busy
        let ready = i.keyReady && i.connected && i.hasKey

        // 1 Key: 키가 준비되면 완료(준비된 키는 잠겨 있을 수 없다). 잠금이면 막힘, 버튼은 잠금 해제 뒤 다시 누르는 용도로 켠다.
        if i.keyReady {
            key = StepInfo(state: .done, hint: L("모니터 키가 준비되었습니다"), buttonEnabled: idle)
        } else if i.keyLocked {
            key = StepInfo(state: .blocked, hint: Self.keyLockedHint, buttonEnabled: idle)
        } else if i.keyCorrupted {
            key = StepInfo(state: .blocked, hint: Self.keyCorruptedHint, buttonEnabled: idle)
        } else {
            key = StepInfo(state: .todo, hint: L("키를 만들거나 불러옵니다"), buttonEnabled: idle)
        }

        // 2 Connect
        if i.connected, i.hasKey {
            connect = StepInfo(state: .done, hint: L("차량과 연결되었습니다"), buttonEnabled: false)
        } else if i.connected {
            // 키보다 먼저 연결했다: 연결이 키 없이 맺어져 세션을 못 연다. 버튼이 끊고 다시 연결한다.
            connect = StepInfo(state: .todo, hint: Self.noKeyConnectedHint, buttonEnabled: idle)
        } else if !i.vinSaved {
            connect = StepInfo(state: .blocked, hint: Self.noVinHint, buttonEnabled: false)
        } else {
            connect = StepInfo(state: .todo, hint: L("저장된 VIN으로 차량에 연결합니다"), buttonEnabled: idle)
        }

        // 3 Enroll
        if i.enrollment == .enrolled {
            enroll = StepInfo(state: .done, hint: L("키가 차량에 등록되어 있습니다"), buttonEnabled: false)
        } else if !ready {
            enroll = StepInfo(state: .blocked, hint: Self.finishFirstHint, buttonEnabled: false)
        } else {
            let hint: String
            switch i.enrollment {
            case .checking: hint = L("등록 상태를 확인하는 중입니다")
            case .notEnrolled: hint = L("차량에 등록되어 있지 않습니다. 등록을 요청하세요")
            default: hint = L("등록 상태를 모릅니다. 확인하거나 등록을 요청하세요")
            }
            enroll = StepInfo(state: .todo, hint: hint, buttonEnabled: idle && i.enrollment != .checking)
        }

        // 4 Control: 끝난 상태가 없다(.todo = 쓸 수 있음).
        if i.enrollment != .enrolled {
            control = StepInfo(state: .blocked, hint: Self.notEnrolledHint, buttonEnabled: false)
        } else {
            control = StepInfo(state: .todo, hint: L("버튼을 눌러 차량을 제어합니다"), buttonEnabled: idle && ready)
        }

        checkEnrollmentEnabled = idle && ready && i.enrollment != .checking
        refreshStatusEnabled = idle && i.connected
        reconnectNeeded = i.connected && !i.hasKey
        replaceKeyEnabled = idle && !i.keyLocked && (i.keyReady || i.keyCorrupted)
    }

    /// 4단계 버튼이 지금 꺼져 있는 이유(켜져 있으면 `nil`). 확인 대화상자를 누른 뒤처럼, 보낼 때 규칙을 다시 따질 때 쓴다.
    /// `nil` 인 것과 `control.buttonEnabled` 는 늘 같다.
    static func controlBlockReason(_ i: KeyControlInputs) -> String? {
        if i.busy { return L("다른 호출이 진행 중입니다") }
        if !i.connected { return L("연결이 끊겼습니다") }
        if !i.keyReady { return L("키가 준비되지 않았습니다") }
        if !i.hasKey { return noKeyConnectedHint }
        if i.enrollment != .enrolled { return notEnrolledHint }
        return nil
    }
}

// MARK: - 버튼 표

/// 제어 버튼(`05-key-control-tab.md` §Buttons). 부르는 라이브러리 함수는 `BleClient.send(_:)` 가 고른다.
enum ControlButton: CaseIterable, Sendable, Hashable, Identifiable {
    case lock, unlock, wakeUp
    case actuateTrunk, closeTrunk, openFrunk
    case remoteDrive
    case autoSecure
    case openTonneau, closeTonneau, stopTonneau

    /// 화면의 버튼 묶음. 앞의 셋은 늘 보이고, `modelX`·`cybertruck` 은 접힌 "다른 차종" 칸에 있다.
    enum Group: CaseIterable, Sendable, Equatable {
        case doors, trunk, drive, modelX, cybertruck

        static let primary: [Group] = [.doors, .trunk, .drive]
        static let otherModels: [Group] = [.modelX, .cybertruck]

        var title: String {
            switch self {
            case .doors: return L("문")
            case .trunk: return L("트렁크")
            case .drive: return L("주행")
            case .modelX: return "Model X"
            case .cybertruck: return "Cybertruck"
            }
        }
    }

    struct Confirmation: Sendable, Equatable {
        let title: String
        let message: String
        let action: String
    }

    var id: Self { self }

    var title: String {
        switch self {
        case .lock: return L("잠금")
        case .unlock: return L("잠금 해제")
        case .wakeUp: return L("깨우기")
        case .actuateTrunk: return L("트렁크 열기/닫기")
        case .closeTrunk: return L("트렁크 닫기")
        case .openFrunk: return L("프렁크 열기")
        case .remoteDrive: return L("원격 주행 허용")
        case .autoSecure: return L("자동 잠금")
        case .openTonneau: return L("토노 열기")
        case .closeTonneau: return L("토노 닫기")
        case .stopTonneau: return L("토노 정지")
        }
    }

    var symbol: String {
        switch self {
        case .lock: return "lock.fill"
        case .unlock: return "lock.open.fill"
        case .wakeUp: return "bolt.fill"
        case .actuateTrunk: return "arrow.up.and.down.square"
        case .closeTrunk: return "arrow.down.square"
        case .openFrunk: return "car.front.waves.up"
        case .remoteDrive: return "steeringwheel"
        case .autoSecure: return "lock.shield.fill"
        case .openTonneau: return "arrow.up.to.line"
        case .closeTonneau: return "arrow.down.to.line"
        case .stopTonneau: return "stop.fill"
        }
    }

    var group: Group {
        switch self {
        case .lock, .unlock, .wakeUp: return .doors
        case .actuateTrunk, .closeTrunk, .openFrunk: return .trunk
        case .remoteDrive: return .drive
        case .autoSecure: return .modelX
        case .openTonneau, .closeTonneau, .stopTonneau: return .cybertruck
        }
    }

    /// 누르기 전에 물어볼 말. 되돌릴 수 없거나 영향이 큰 두 버튼만.
    var confirmation: Confirmation? {
        switch self {
        case .openFrunk:
            return Confirmation(title: L("프렁크를 열까요?"), message: L("프렁크는 원격으로 닫을 수 없습니다."), action: L("프렁크 열기"))
        case .remoteDrive:
            return Confirmation(title: L("원격 주행을 허용할까요?"), message: L("원격 주행 허용 명령을 차량에 보냅니다."), action: L("원격 주행 허용"))
        default:
            return nil
        }
    }
}

// MARK: - 상태 카드

/// 마지막 `vehicleStatus()` 의 잠금·트렁크·프렁크·수면(값은 Kotlin enum 이름).
struct StatusCard: Sendable, Equatable {
    let lock: String
    let trunk: String
    let frunk: String
    let sleep: String
    let at: Date

    /// 매핑은 `StatusSnapshot(_: VehicleStatus_)` 한 곳에서 하고, 카드는 거기서 네 값만 고른다.
    init(_ s: StatusSnapshot, at: Date) {
        self.init(lock: s.lock, trunk: s.trunk, frunk: s.frunk, sleep: s.sleep, at: at)
    }

    init(lock: String, trunk: String, frunk: String, sleep: String, at: Date) {
        self.lock = lock
        self.trunk = trunk
        self.frunk = frunk
        self.sleep = sleep
        self.at = at
    }

    var lockText: String {
        Self.label(lock, ["LOCKED": L("잠김"), "UNLOCKED": L("잠금 해제"), "INTERNAL_LOCKED": L("내부 잠김"), "SELECTIVE_UNLOCKED": L("일부 해제"), "UNKNOWN": L("알 수 없음")])
    }

    var trunkText: String { Self.closure(trunk) }
    var frunkText: String { Self.closure(frunk) }

    var sleepText: String {
        Self.label(sleep, ["AWAKE": L("깨어 있음"), "ASLEEP": L("수면 중"), "UNKNOWN": L("알 수 없음")])
    }

    private static func closure(_ name: String) -> String {
        label(name, ["CLOSED": L("닫힘"), "OPEN": L("열림"), "AJAR": L("살짝 열림"), "UNKNOWN": L("알 수 없음")])
    }

    /// 모르는 값은 원래 이름 그대로 보여 준다(새 값이 생겨도 숨기지 않는다).
    private static func label(_ name: String, _ table: [String: String]) -> String { table[name] ?? name }
}

// MARK: - 명령 실행

/// 세션 보장(`startSession(setOf(VCSEC))`)의 결과.
enum SessionOutcome: Sendable, Equatable {
    case ready
    /// `KeyNotPaired`: 이 키가 차량에 없다.
    case notEnrolled
    /// `KeyStoreError.Locked`: 폰 잠금 때문에 키를 읽지 못했다.
    case locked
    case failed(String)
}

enum CommandOutcome: Sendable, Equatable {
    case success
    /// `keyNotPaired`: 명령의 `Failure` 가 `KeyNotPaired` 다(세션이 이미 `Ready` 라 `startSession` 이 아무것도 보내지 않은 경우).
    case failure(String, keyNotPaired: Bool = false)
    case uncertain(String)
}

// MARK: - 등록 확인

/// `sessionInfo(publicKey, INFOTAINMENT)` 한 번의 결과(`13-lib-pairing.md` 의 `waitUntilEnrolled`).
enum EnrollmentProbe: Sendable, Equatable {
    case enrolled
    /// `Failure(KeyNotPaired)`: 아직 차량에 없다. 계속 묻는다.
    case notYet
    /// `Uncertain`: 응답이 사라졌다. 다시 묻는다.
    case uncertain(String)
    /// `KeyNotPaired` 가 아닌 `Failure`(예: `NotConnected`). 더 묻지 않는다.
    case failed(String)
}

enum EnrollmentWaiter {
    /// 확인을 시작하지 못했다(연결이나 키가 없다). 줄은 "등록 확인: …", `failure` 는 이유.
    static func blocked(_ why: String) -> (enrolled: Bool, line: String, failure: String?) {
        (false, L("등록 확인: \(why)"), why)
    }

    /// 3초 간격, 최대 2분. 성공하면 `true`, `KeyNotPaired`·`Uncertain` 이면 계속, 그 밖의 `Failure` 면 바로 멈춘다.
    /// `failure` 는 그 `Failure` 로 멈췄을 때의 이유다(시간 안에 확인되지 않음과 구별한다).
    /// 시계와 잠자기를 받아서 실제 시간을 기다리지 않고 시험한다.
    static func wait(
        timeout: TimeInterval = 120,
        interval: TimeInterval = 3,
        probe: () async -> EnrollmentProbe,
        sleep: (TimeInterval) async throws -> (),
        now: () -> TimeInterval,
        onAttempt: ((_ attempt: Int, _ elapsed: TimeInterval) async -> ())? = nil
    ) async -> (enrolled: Bool, line: String, failure: String?) {
        var last = L("등록 확인: 시도하지 못함")
        let start = now()
        let deadline = start + timeout
        var attempt = 0
        while now() < deadline {
            attempt += 1
            await onAttempt?(attempt, now() - start)
            switch await probe() {
            case .enrolled: return (true, L("등록 확인됨(Infotainment)"), nil)
            case .notYet: last = L("아직 등록되지 않음(KeyNotPaired) — 2분까지 반복")
            case .uncertain(let why): last = L("등록 확인 불확실: \(why)")
            case .failed(let why): return (false, L("등록 확인 실패: \(why)"), why)
            }
            if Task.isCancelled { break }
            do { try await sleep(interval) } catch { break }
        }
        return (false, L("\(last) (2분 안에 확인되지 않음)"), nil)
    }
}

/// `listKeys()` 로 한 등록 확인의 결과.
enum EnrollmentCheckOutcome: Sendable, Equatable {
    case enrolled
    case notEnrolled
    /// `Uncertain`/`Failure`/오류: 나중에 다시 확인한다.
    case unknown(String)
    /// 연결이나 키가 이미 없다.
    case noLink

    /// 등록 상태와 결과 줄. 자동 확인은 연결이 사라졌어도 줄을 남기지 않는다(수동 확인은 "먼저 연결하세요").
    func report(automatic: Bool) -> (enrollment: Enrollment, line: String?, tone: KeyControlModel.ResultLine.Tone) {
        switch self {
        case .enrolled: return (.enrolled, L("이 키가 차량에 등록되어 있습니다"), .ok)
        case .notEnrolled: return (.notEnrolled, L("이 키는 차량에 등록되어 있지 않습니다"), .warn)
        case .unknown(let why): return (.unknown, L("확인하지 못했습니다(\(why)). 다시 확인하세요"), .warn)
        case .noLink: return (.unknown, automatic ? nil : L("먼저 연결하세요"), .warn)
        }
    }
}

/// 재조회(`vehicleStatus()`)의 결과. 실패하면 `card` 가 `nil` 이라 화면의 이전 값이 남는다.
struct RequeryOutcome: Sendable, Equatable {
    let text: String
    let card: StatusCard?
}

struct KeyControlReport: Sendable, Equatable {
    enum Kind: Sendable, Equatable {
        case success, failure, uncertain
        /// 세션이 없어서 명령을 보내지 않았다.
        case notSent
    }

    let kind: Kind
    /// 결과 목록에 쓸 한 줄(버튼 이름은 붙이지 않았다).
    let line: String
    /// 등록 상태를 바꿔야 하면 그 값(`KeyNotPaired` → `.notEnrolled`).
    let enrollment: Enrollment?
    /// 새로 읽은 상태 카드.
    let status: StatusCard?
}

enum KeyControlRunner {
    /// 명령 한 번: (1) 세션 보장, 실패하면 명령을 보내지 않는다 (2) 명령은 정확히 한 번, `Uncertain` 도 다시 보내지 않는다
    /// (3) 보낸 명령 뒤에는 결과와 상관없이 재조회한다(`16-lib-errors.md` §Per-command re-query).
    static func run(
        ensureSession: @Sendable () async -> SessionOutcome,
        command: @Sendable () async -> CommandOutcome,
        requery: @Sendable () async -> RequeryOutcome
    ) async -> KeyControlReport {
        switch await ensureSession() {
        case .ready:
            break
        case .notEnrolled:
            return KeyControlReport(
                kind: .notSent, line: L("보내지 않음: 이 키는 차량에 등록되어 있지 않습니다(KeyNotPaired). 3단계에서 등록하세요"),
                enrollment: .notEnrolled, status: nil
            )
        case .locked:
            return KeyControlReport(
                kind: .notSent, line: L("보내지 않음: 키가 잠겨 있습니다. 폰을 잠금 해제한 뒤 다시 누르세요"),
                enrollment: nil, status: nil
            )
        case .failed(let why):
            return KeyControlReport(kind: .notSent, line: L("보내지 않음: 세션 실패: \(why)"), enrollment: nil, status: nil)
        }

        let outcome = await command()
        let after = await requery()
        // 성공·실패 줄에는 재조회가 실패했을 때만 이유를 붙인다(불확실 줄은 재조회 결과를 이미 담는다).
        let failedRequery = after.card == nil ? L("\n  재조회 실패: \(after.text)") : ""
        switch outcome {
        case .success:
            return KeyControlReport(kind: .success, line: L("성공") + failedRequery, enrollment: nil, status: after.card)
        case .failure(let why, let keyNotPaired):
            return KeyControlReport(
                kind: .failure, line: L("실패: \(why)") + (keyNotPaired ? L(" — 이 키는 차량에 등록되어 있지 않습니다. 3단계에서 등록하세요") : "") + failedRequery,
                enrollment: keyNotPaired ? .notEnrolled : nil, status: after.card
            )
        case .uncertain(let why):
            return KeyControlReport(kind: .uncertain, line: L("불확실: \(why) → 재조회: \(after.text)"), enrollment: nil, status: after.card)
        }
    }
}
