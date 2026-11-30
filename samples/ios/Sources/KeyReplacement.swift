import Foundation

// SFR-020: 모니터 키(`teslable-monitor`)를 지우고 새로 만든다. 라이브러리(Kotlin) 타입이 없는 순수 규칙이라 차량 없이 시험한다.
// 근거: `13-lib-pairing.md` §Deleting or replacing a key locally, §Key accessibility(Locked 이면 지우거나 다시 만들지 않는다).
// 규칙의 정본: `samples/documents/md/05-key-control-tab.md` §Delete and recreate the key.

/// 지우기 전에 키 저장소를 읽어 본 결과(`keys.get(alias)`).
enum KeyProbe: Sendable, Equatable {
    case present
    case absent
    /// 폰 잠금 때문에 읽지 못했다(키는 멀쩡하다).
    case locked
    /// `KeyStoreError.PlatformFailure` 의 `stored key is corrupted`: 저장된 키가 손상됐다(`13-lib-pairing.md`, `16-lib-errors.md`).
    case corrupted
    case failed(String)
}

/// 손상된 키를 알아보는 규칙. 문서에 적힌 `KeyStoreError.PlatformFailure("stored key is corrupted")` 의 `cause` 와 **정확히** 같을 때만 손상이다.
/// 부분 일치는 쓰지 않는다: 오탐이면 건강한 등록 키를 확인 뒤 영구히 지우게 된다. 라이브러리는 `message` 에
/// "key store failure: " 를 붙이므로(`cause` 가 아니다) `message` 로는 맞추지 않는다. 라이브러리가 종류별 오류를 주면 그것으로 바꾼다(계획의 후속 항목).
enum KeyStoreFailure {
    static let corruptedCause = "stored key is corrupted"

    static func isCorrupted(cause: String) -> Bool { cause == corruptedCause }
}

enum KeyDeleteResult: Sendable, Equatable {
    case deleted
    case locked
    case failed(String)
}

enum KeyCreateResult: Sendable, Equatable {
    case created
    case locked
    case failed(String)
}

enum KeyReplaceOutcome: Sendable, Equatable {
    /// 옛 키를 지우고 새 키를 만들었다. 새 키는 차량에 등록되어 있지 않다.
    case replaced
    /// 폰 잠금: 아무것도 바꾸지 않았다.
    case locked
    /// 키를 지우지 못했다(또는 지울 수 있는지 읽지 못했다). 옛 키는 그대로다. 새 키를 만들지 않았다.
    case notDeleted(String)
    /// 옛 키는 지워졌는데 새 키를 만들지 못했다. 1단계에서 다시 만든다(조용히 다시 만들지 않는다).
    case notCreated(String)
    /// 지우기는 실패했다고 했는데 키 저장소에 키가 없다. 새 키를 만들지 않았고 다시 연결하지 않았다(연결하면 키가 조용히 만들어진다).
    case lost(String)
    /// 지우기가 실패했고 지금 키 상태도 읽지 못했다. 다시 연결하지 않았다.
    case unverified(String)
    /// 지우기가 실패했고 키 저장소가 잠겨 지금 키 상태를 읽을 수 없다. 키가 지워졌는지 모른다. 다시 연결하지 않았다(잠금 해제 뒤 키가 조용히 만들어지면 안 된다).
    case unknownLocked(String)
    /// 다른 호출(Control 탭의 등록·명령 등)이 진행 중이거나 이미 키를 바꾸는 중이라 시작하지 않았다. 아무것도 바꾸지 않았다.
    case busy

    var line: String {
        switch self {
        case .replaced:
            return L("새 키를 만들었습니다. 차량에는 옛 공개키가 남아 있으니 필요하면 차량에서 지우세요. 3단계에서 새 키를 등록하세요")
        case .locked:
            return L("키 저장소가 잠겨 있어 아무것도 바꾸지 않았습니다. 폰을 잠금 해제한 뒤 다시 누르세요")
        case .notDeleted(let why):
            return L("키를 지우지 못했습니다(\(why)). 옛 키는 그대로이고 새 키를 만들지 않았습니다")
        case .notCreated(let why):
            return L("옛 키는 지웠지만 새 키를 만들지 못했습니다(\(why)). 1단계에서 키를 만드세요")
        case .unknownLocked(let why):
            return L("키를 지우지 못했고(\(why)) 폰이 잠겨 있어 키가 지금 어떤 상태인지 알 수 없습니다. 연결을 다시 만들지 않았습니다. 폰을 잠금 해제한 뒤 1단계의 '다시 불러오기'로 확인하세요")
        case .busy:
            return L("다른 호출이 진행 중이거나 키를 바꾸는 중이라 지금은 할 수 없습니다. 끝난 뒤 다시 누르세요")
        case .lost(let why):
            return L("키를 지우지 못했다고 했지만(\(why)) 키 저장소에 키가 없습니다. 연결을 다시 만들지 않았습니다. 1단계에서 키를 만드세요")
        case .unverified(let why):
            return L("키를 지우지 못했고(\(why)) 지금 키 상태도 읽지 못했습니다. 연결을 다시 만들지 않았습니다. 1단계의 '다시 불러오기'로 확인하세요")
        }
    }

    var tone: KeyControlModel.ResultLine.Tone {
        switch self {
        case .replaced: return .ok
        case .locked, .busy: return .warn
        case .notDeleted, .notCreated, .lost, .unverified, .unknownLocked: return .fail
        }
    }

    /// 등록 상태를 이 값으로 바꾼다(새 키는 차량에 없다). 바뀐 것이 없으면 `nil`.
    var enrollmentAfter: Enrollment? {
        if case .replaced = self { return .notEnrolled }
        return nil
    }

    /// 옛 키로 만든 연결 상태(상태 카드, 진행 줄)를 버려야 한다: 키를 한 번이라도 지웠다.
    var dropsConnectionState: Bool {
        switch self {
        case .replaced, .notCreated, .lost, .unverified, .unknownLocked: return true
        case .locked, .notDeleted, .busy: return false
        }
    }
}

/// 순서 규칙. 연결과 세션 캐시는 옛 키의 것이라 먼저 끊고(`13-lib-pairing.md`: 키를 지우거나 바꾸면 다음 `connect` 가 옛 캐시를 버리고
/// 다시 핸드셰이크한다), 키 핸들을 버린 뒤 지우고 만든다. 지우기에 실패하면 새 키를 만들지 않고 옛 키를 다시 읽는다.
enum KeyReplacer {
    /// 모니터 연결이 동작 중인가(연결 중, 연결됨, 재시도 대기). 사용자가 멈춘 연결(`stopped`)과 시작 전(`idle`)은 아니다.
    static func isActive<V: Sendable & Equatable>(_ state: LinkState<V>) -> Bool {
        switch state {
        case .idle, .stopped: return false
        case .connecting, .connected, .backoff: return true
        }
    }

    static func run(
        wasActive: Bool,
        probe: () async -> KeyProbe,
        disconnect: () async -> Bool,
        forgetHandle: () -> (),
        delete: () async -> KeyDeleteResult,
        create: () async -> KeyCreateResult,
        restore: () async -> KeyProbe,
        wantsReconnect: () -> Bool,
        reconnect: () -> ()
    ) async -> KeyReplaceOutcome {
        // 1) 잠겨 있거나 읽지 못하면 아무것도 건드리지 않는다(연결도 끊지 않는다).
        switch await probe() {
        case .locked: return .locked
        case .failed(let why): return .notDeleted(why)
        case .present, .absent, .corrupted: break // 손상된 키도 지우고 다시 만들 수 있다(읽을 수 없어도 된다)
        }
        // 2) 연결(과 그 세션)이 옛 키 것이라 먼저 끊는다. 쓰던 연결이 없으면 건드리지 않는다.
        if wasActive, !(await disconnect()) {
            // 끊는 사이에 다른 탭이 연결을 시작했다: 옛 키로 만든 연결이 남아 있다. 아무것도 지우지 않는다.
            return .notDeleted(L("연결을 끊지 못했습니다"))
        }
        forgetHandle()
        // 3) 지운다. 실패하면 새 키를 만들지 않고 옛 키를 다시 읽어 상태를 되돌린다.
        let deleteFailure: (outcome: KeyReplaceOutcome, why: String)
        switch await delete() {
        case .deleted:
            deleteFailure = (.replaced, "")
        case .locked:
            deleteFailure = (.locked, L("폰이 잠겨 있습니다"))
        case .failed(let why):
            deleteFailure = (.notDeleted(why), why)
        }
        if deleteFailure.outcome != .replaced {
            // 실제로 키가 어떻게 됐는지 다시 읽고 그대로 알린다. 키가 없으면 다시 연결하지 않는다(`getOrCreate` 가 조용히 새 키를 만든다).
            switch await restore() {
            case .present:
                if wantsReconnect() { reconnect() }
                return deleteFailure.outcome
            case .locked:
                // 잠겨 있어 키가 지워졌는지 모른다. 다시 연결하면 잠금 해제 뒤 `getOrCreate` 가 키를 조용히 만들 수 있다.
                return .unknownLocked(deleteFailure.why)
            case .absent:
                return .lost(deleteFailure.why)
            case .failed, .corrupted:
                return .unverified(deleteFailure.why)
            }
        }
        // 4) 새 키를 한 번만 만든다. 실패해도 다시 시도하지 않는다.
        switch await create() {
        case .created:
            break
        case .locked:
            return .notCreated(L("폰이 잠겨 있습니다. 잠금 해제 뒤"))
        case .failed(let why):
            return .notCreated(why)
        }
        // 5) 새 키로 다시 연결한다(새 연결은 옛 세션 캐시를 버린다). 교체 중에 사용자가 누른 것이 있으면 그것을 따른다.
        if wantsReconnect() { reconnect() }
        return .replaced
    }
}

enum KeyReplacement {
    /// 손상된 키용 확인 문구: 옛 키를 읽을 수 없고 지우면 복구할 수 없다.
    static func confirmation(corrupted: Bool) -> ControlButton.Confirmation {
        guard corrupted else { return confirmation }
        return ControlButton.Confirmation(
            title: L("손상된 키를 삭제하고 다시 만들까요?"),
            message: L("""
            이 폰에 저장된 모니터 키가 손상되어 읽을 수 없습니다. 지우면 옛 키는 복구할 수 없습니다(영구 삭제).
            차량에는 옛 공개키가 그대로 남아 있습니다. 차량에서 지우기 전까지 목록에 보입니다.
            새 키는 차량에 등록되어 있지 않아, 키카드로 다시 등록해야 합니다(3단계).
            쓰던 차량 연결은 끊고 새 키로 다시 연결합니다.
            """),
            action: L("삭제 후 다시 만들기")
        )
    }

    /// 누르기 전에 보여 주는 확인 문구.
    static var confirmation: ControlButton.Confirmation {
        ControlButton.Confirmation(
            title: L("키를 삭제하고 다시 만들까요?"),
            message: L("""
            이 폰의 모니터 키를 영구히 지웁니다. 되돌릴 수 없습니다.
            차량에는 옛 공개키가 그대로 남아 있습니다. 차량에서 지우기 전까지 목록에 보입니다.
            새 키는 차량에 등록되어 있지 않아, 키카드로 다시 등록해야 합니다(3단계).
            쓰던 차량 연결은 끊고 새 키로 다시 연결합니다.
            """),
            action: L("삭제 후 다시 만들기")
        )
    }
}

/// 키를 바꾸는 동안 다른 탭이 키를 쓰는 동작을 시작하지 못하게 하고, 키를 쓰는 동작이 도는 동안은 교체를 시작하지 못하게 한다(엔진 수준, 스레드 안전).
final class KeyOperationGate: @unchecked Sendable {
    private let lock = NSLock()
    private var operations = 0
    private var replacing = false
    private var intent: ConnectionIntent?

    /// 교체 중에 사용자가 누른 연결·끊기. 마지막 것이 이긴다(SFR-012: 끊기는 자동 재연결도 멈춘다).
    enum ConnectionIntent: Sendable, Equatable { case connect, stop }

    var isReplacing: Bool { lock.withLock { replacing } }
    /// 有人要换钥匙：首页速度的高频读取看到它就停下，让出空档（否则几乎抢不到 `beginReplace`）。
    private var replaceWanted = false
    var isReplaceWanted: Bool { lock.withLock { replaceWanted } }
    func wantReplace(_ on: Bool) { lock.withLock { replaceWanted = on } }
    var activeOperations: Int { lock.withLock { operations } }

    /// 키를 쓰는 동작(등록·명령·조회)이 시작한다. 키를 바꾸는 중이면 `false`.
    func beginOperation() -> Bool {
        lock.withLock {
            if replacing { return false }
            operations += 1
            return true
        }
    }

    func endOperation() { lock.withLock { operations = max(0, operations - 1) } }

    /// 키 교체가 시작한다. 키를 쓰는 동작이 돌거나 이미 바꾸는 중이면 `false`.
    func beginReplace() -> Bool {
        lock.withLock {
            if replacing || operations > 0 { return false }
            replacing = true
            intent = nil
            return true
        }
    }

    /// 여러 번 불러도 된다(다시 연결하기 직전에 풀고, 끝에서 한 번 더 부른다).
    func endReplace() { lock.withLock { replacing = false } }

    /// 교체 중에 사용자가 연결이나 끊기를 눌렀으면 기억한다. 교체 중이라 기억했으면 `true`(바로 처리하지 말고 교체가 끝난 뒤에 따른다).
    @discardableResult
    func note(_ new: ConnectionIntent) -> Bool {
        lock.withLock {
            guard replacing else { return false }
            intent = new
            return true
        }
    }

    /// 교체가 끝난 뒤 다시 연결할지: 사용자가 마지막에 누른 것이 있으면 그것을, 없으면 쓰던 연결이 있었는지를 따른다.
    func shouldReconnect(wasActive: Bool) -> Bool {
        lock.withLock { Self.decide(intent, wasActive: wasActive) }
    }

    /// `shouldReconnect` 를 정하고 교체를 끝낸다(한 번에: 그 사이에 끼어드는 눌림이 없다).
    func finishReplace(wasActive: Bool) -> Bool {
        lock.withLock {
            let reconnect = Self.decide(intent, wasActive: wasActive)
            replacing = false
            return reconnect
        }
    }

    private static func decide(_ intent: ConnectionIntent?, wasActive: Bool) -> Bool {
        switch intent {
        case .connect: return true
        case .stop: return false
        case nil: return wasActive
        }
    }
}

/// 엔진이 들고 있는 키 핸들. `forget()` 은 세대를 올려서, 그 전에 시작한 읽기가 늦게 끝나도 지워질 옛 키를 캐시에 올리지 못한다.
final class KeyHandleCache<K>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: K?
    private var generation = 0

    var epoch: Int { lock.withLock { generation } }

    func get() -> K? { lock.withLock { value } }

    /// 읽기를 시작할 때의 `epoch` 가 그대로일 때만 저장한다. 저장했으면 `true`.
    func set(_ new: K, ifEpoch epoch: Int) -> Bool {
        lock.withLock {
            guard generation == epoch else { return false }
            value = new
            return true
        }
    }

    func forget() {
        lock.withLock {
            value = nil
            generation += 1
        }
    }
}
