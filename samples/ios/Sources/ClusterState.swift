import CoreGraphics
import Foundation

/// Live 클러스터의 차량 사진 위에서 열림을 아이콘으로 알리는 부위(SFR-022). 좌핸들 기준으로 왼쪽이 운전석이다.
enum ClusterPart: CaseIterable, Sendable {
    case doorFrontLeft, doorRearLeft, doorFrontRight, doorRearRight, frunk, trunk, chargePort

    var liveKey: LiveItemKey {
        switch self {
        case .doorFrontLeft: return .driverDoor
        case .doorRearLeft: return .rearDriverDoor
        case .doorFrontRight: return .passengerDoor
        case .doorRearRight: return .rearPassengerDoor
        case .frunk: return .frunk
        case .trunk: return .trunk
        case .chargePort: return .chargePort
        }
    }
}

enum ClusterGear: CaseIterable, Sendable {
    case park, reverse, neutral, drive

    init?(raw: String?) {
        switch raw {
        case "PARK": self = .park
        case "REVERSE": self = .reverse
        case "NEUTRAL": self = .neutral
        case "DRIVE": self = .drive
        default: return nil
        }
    }

    var letter: String {
        switch self {
        case .park: return "P"
        case .reverse: return "R"
        case .neutral: return "N"
        case .drive: return "D"
        }
    }
}

/// `CLOSED` 만 닫힘이다. 여는 중, 반쯤 열림, 래치 실패는 사용자가 봐야 할 상태라 열림으로 그린다. 원본 값은 상세 시트에 그대로 나온다.
enum ClusterClosure: Sendable, Equatable {
    case closed, open, unknown

    init(raw: String?) {
        switch raw {
        case "CLOSED": self = .closed
        case nil, "UNKNOWN": self = .unknown
        default: self = .open
        }
    }
}

/// 값이 없거나 모르는 값은 추측하지 않고 `—` 로 둔다.
enum ClusterText {
    static let none = "—"

    static func lock(_ raw: String?) -> String {
        switch raw {
        case "LOCKED": return L("잠김")
        case "INTERNAL_LOCKED": return L("내부 잠금")
        case "UNLOCKED": return L("잠금 해제됨")
        case "SELECTIVE_UNLOCKED": return L("일부 해제됨")
        default: return none
        }
    }

    static func presence(_ raw: String?) -> String {
        switch raw {
        case "PRESENT": return L("사용자 있음")
        case "NOT_PRESENT": return L("사용자 없음")
        default: return none
        }
    }

    static func sleep(_ raw: String?) -> String {
        switch raw {
        case "AWAKE": return L("깨어 있음")
        case "ASLEEP": return L("잠듦")
        default: return none
        }
    }
}

/// `LiveState` 와 연결 상태를 클러스터 화면 값으로 줄인다. 차량 없이 시험한다.
struct ClusterState: Sendable, Equatable {
    /// 最近一次 Drive 读取的原始速度（单位未确认，不换算）。没有读到，或读到的已超过 10 秒，就显示 `—`，不编造数值。
    let speedText: String
    let gear: ClusterGear?
    let lockText: String
    let presenceText: String
    let sleepText: String
    /// 지금 값이라고 볼 수 없으면 true. 화면을 어둡게 한다.
    let isStale: Bool
    let headline: String
    /// 값이 언제 것인지. 연결 사유가 길어도 잘리지 않게 `headline` 과 따로 둔다.
    let freshness: String?
    private let closures: [ClusterPart: ClusterClosure]

    init<V: Sendable & Equatable>(live: LiveState, link: LinkState<V>, now: Date, drive: StateReading? = nil) {
        let fresh = drive.map { now.timeIntervalSince($0.at) < 10 } ?? false
        speedText = fresh ? drive.flatMap(Self.kmh) ?? ClusterText.none : ClusterText.none
        gear = ClusterGear(raw: live.items[.gear]?.value)
        lockText = ClusterText.lock(live.items[.lock]?.value)
        presenceText = ClusterText.presence(live.items[.presence]?.value)
        sleepText = ClusterText.sleep(live.items[.sleep]?.value)
        closures = Dictionary(uniqueKeysWithValues: ClusterPart.allCases.map {
            ($0, ClusterClosure(raw: live.items[$0.liveKey]?.value))
        })

        let isConnected: Bool
        if case .connected = link { isConnected = true } else { isConnected = false }
        isStale = !isConnected || !live.heardOnThisLink
        headline = LinkText.of(link)
        switch (live.lastStatusAt, isStale) {
        case (let last?, false): freshness = Formatting.ago(since: last, now: now)
        case (let last?, true): freshness = L("마지막 수신 \(Formatting.clockText(last))")
        case (nil, _): freshness = isConnected ? L("받은 상태 없음") : nil
        }
    }

    func closure(_ part: ClusterPart) -> ClusterClosure { closures[part] ?? .unknown }

    /// Drive 读到的速度换成 km/h 整数文字。优先用更精确的 `speed_float`，没有再用 `speed`。
    /// 车给的是 mph：Tesla 云端接口和你的 tesla-server 都按 mph 处理（state_rules.go: "Speed // mph"），BLE 用的是同一份 DriveState。
    /// shortcut: 单位按 mph 处理，库文档写的是"未在真车上确认"（14-lib-reading-state.md A8.5）；真车上和车机仪表对不上时再改。
    static func kmh(_ reading: StateReading) -> String? {
        // 字段值形如 "45 (单位未确认)"，没有时是 "—"：取第一段数字。
        func mph(_ label: String) -> Double? {
            reading.fields.first { $0.label == label }
                .flatMap { $0.value.split(separator: " ").first }
                .flatMap { Double($0) }
        }
        guard let value = mph("speed_float") ?? mph("speed") else { return nil }
        return String(Int((value * 1.609344).rounded()))
    }

    /// 열린 곳을 색만이 아니라 글자로도 알린다. 모르는 부위가 있으면 모두 닫혔다고 말하지 않고, 트렁크처럼 방송이 안 올 수 있어 방송 기준임을 밝힌다.
    var closureSummary: String {
        let open = ClusterPart.allCases.filter { closure($0) == .open }
        if !open.isEmpty { return open.map(\.liveKey.label).joined(separator: ", ") + L(" 열림") }
        return ClusterPart.allCases.allSatisfy { closure($0) == .closed } ? L("방송 기준 모두 닫힘") : ClusterText.none
    }
}
