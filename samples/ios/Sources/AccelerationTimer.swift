import Foundation

/// 车涯（Dragy）风格直线加速测速核心引擎（0-100 / 0-150 / 0-200 km/h）。
/// 纯 Swift 值逻辑，支持高精度线性插值锁时、纵向 G 力计算与历史成绩持久化。
struct AccelSample: Equatable, Codable, Sendable {
    /// 距离起步时刻的秒数。
    let time: Double
    /// 车速（km/h）。
    let speedKmh: Double
    /// 纵向加速度（G）。
    let gForce: Double
}

struct AccelRecord: Identifiable, Equatable, Codable, Sendable {
    let id: UUID
    let date: Date
    let time0To100: Double?
    let time0To150: Double?
    let time0To200: Double?
    let maxSpeedKmh: Double
    let peakG: Double
    let samples: [AccelSample]

    init(
        id: UUID = UUID(),
        date: Date = Date(),
        time0To100: Double?,
        time0To150: Double?,
        time0To200: Double?,
        maxSpeedKmh: Double,
        peakG: Double,
        samples: [AccelSample]
    ) {
        self.id = id
        self.date = date
        self.time0To100 = time0To100
        self.time0To150 = time0To150
        self.time0To200 = time0To200
        self.maxSpeedKmh = maxSpeedKmh
        self.peakG = peakG
        self.samples = samples
    }
}

enum AccelPhase: Equatable, Sendable {
    /// 当前车速 > 0.5 km/h，等待完全刹停。
    case waitingForStop
    /// 车辆已静止，随时全电门起步自动开始计时。
    case ready
    /// 加速计时进行中。
    case running
    /// 本轮测试完成，定格成绩单。
    case finished
}

/// 直线加速状态机（线性插值精确锁时）。
struct AccelerationEngine: Sendable {
    static let launchThresholdKmh: Double = 0.5
    static let stopThresholdKmh: Double = 0.5
    /// 完成至少 0-100 后，车速从峰值回落超过此值自动定格本轮成绩。
    static let autoFinishDropKmh: Double = 15.0

    private(set) var phase: AccelPhase = .waitingForStop
    private(set) var currentSpeedKmh: Double = 0
    private(set) var currentG: Double = 0
    private(set) var peakG: Double = 0
    private(set) var maxSpeedKmh: Double = 0
    private(set) var elapsedTime: Double = 0
    private(set) var time0To100: Double?
    private(set) var time0To150: Double?
    private(set) var time0To200: Double?
    private(set) var samples: [AccelSample] = []
    /// 本轮完成后是否已重新刹停至 0 km/h（为 true 时再次起步将自动无缝开启新一轮，无需点击按钮）。
    private(set) var isReadyForNextLaunch: Bool = false

    private var startTimestamp: TimeInterval?
    private var lastTimestamp: TimeInterval?
    private var lastSpeedKmh: Double = 0

    /// 重置到新一轮测速。若当前已静止直接进入 `.ready`。
    mutating func reset(currentSpeedKmh: Double? = nil) {
        if let v = currentSpeedKmh {
            self.currentSpeedKmh = max(0, v)
        }
        phase = self.currentSpeedKmh <= Self.stopThresholdKmh ? .ready : .waitingForStop
        isReadyForNextLaunch = false
        currentG = 0
        peakG = 0
        maxSpeedKmh = 0
        elapsedTime = 0
        time0To100 = nil
        time0To150 = nil
        time0To200 = nil
        samples = []
        startTimestamp = nil
        lastTimestamp = nil
        lastSpeedKmh = self.currentSpeedKmh
    }

    /// 输入一帧新速度样本（单位 km/h，时间戳秒）。若本帧触发了自动完成，返回生成的 `AccelRecord`。
    @discardableResult
    mutating func ingest(speedKmh rawSpeed: Double, at timestamp: TimeInterval) -> AccelRecord? {
        let speed = max(0, rawSpeed)
        defer {
            lastTimestamp = timestamp
            lastSpeedKmh = speed
            currentSpeedKmh = speed
        }

        switch phase {
        case .finished:
            currentG = 0
            if speed <= Self.stopThresholdKmh {
                // 刹停后先保留上一轮成绩供查看，同时做好随时无缝开跑下一轮的准备
                isReadyForNextLaunch = true
                return nil
            }
            if isReadyForNextLaunch && speed > Self.launchThresholdKmh {
                // 再次起步：无缝自动开启新一轮计时，全程免点击
                let prevT = lastTimestamp
                let prevV = lastSpeedKmh
                reset(currentSpeedKmh: 0)
                lastTimestamp = prevT
                lastSpeedKmh = prevV
                return startRun(speed: speed, timestamp: timestamp)
            }
            return nil

        case .waitingForStop:
            currentG = 0
            if speed <= Self.stopThresholdKmh {
                phase = .ready
            }
            return nil

        case .ready:
            currentG = 0
            if speed > Self.launchThresholdKmh {
                return startRun(speed: speed, timestamp: timestamp)
            }
            return nil

        case .running:
            guard let t0 = startTimestamp else { return nil }
            let nowTime = max(elapsedTime, timestamp - t0)
            let prevTime = elapsedTime
            let dt = max(0.001, nowTime - prevTime)
            let g = Self.computeG(fromKmh: lastSpeedKmh, toKmh: speed, dt: dt)
            currentG = g
            if g > peakG { peakG = g }
            if speed > maxSpeedKmh { maxSpeedKmh = speed }
            elapsedTime = nowTime
            samples.append(AccelSample(time: nowTime, speedKmh: speed, gForce: g))
            return checkMilestonesAndAutoFinish(prevTime: prevTime, prevSpeed: lastSpeedKmh, nowTime: nowTime, nowSpeed: speed)
        }
    }

    /// 手动结束当前测试（如仅测完 0-100 或 0-150 提前定格）。
    mutating func finishManually() -> AccelRecord? {
        guard phase == .running else { return nil }
        phase = .finished
        isReadyForNextLaunch = currentSpeedKmh <= Self.stopThresholdKmh
        return buildRecord()
    }

    private mutating func startRun(speed: Double, timestamp: TimeInterval) -> AccelRecord? {
        let t0: TimeInterval
        if let prevT = lastTimestamp, timestamp > prevT, speed > lastSpeedKmh {
            let dt = timestamp - prevT
            let frac = max(0, min(1, (Self.launchThresholdKmh - lastSpeedKmh) / (speed - lastSpeedKmh)))
            t0 = prevT + dt * frac
        } else {
            t0 = timestamp
        }
        startTimestamp = t0
        phase = .running
        let dtStart = max(0.001, timestamp - t0)
        let g = Self.computeG(fromKmh: 0, toKmh: speed, dt: dtStart)
        currentG = g
        peakG = max(peakG, g)
        maxSpeedKmh = speed
        elapsedTime = max(0, timestamp - t0)
        samples = [
            AccelSample(time: 0, speedKmh: 0, gForce: 0),
            AccelSample(time: elapsedTime, speedKmh: speed, gForce: g),
        ]
        return checkMilestonesAndAutoFinish(prevTime: 0, prevSpeed: 0, nowTime: elapsedTime, nowSpeed: speed)
    }

    private mutating func checkMilestonesAndAutoFinish(
        prevTime: Double,
        prevSpeed: Double,
        nowTime: Double,
        nowSpeed: Double
    ) -> AccelRecord? {
        if time0To100 == nil, nowSpeed >= 100 {
            time0To100 = Self.interpolateCrossing(target: 100, t1: prevTime, v1: prevSpeed, t2: nowTime, v2: nowSpeed)
        }
        if time0To150 == nil, nowSpeed >= 150 {
            time0To150 = Self.interpolateCrossing(target: 150, t1: prevTime, v1: prevSpeed, t2: nowTime, v2: nowSpeed)
        }
        if time0To200 == nil, nowSpeed >= 200 {
            time0To200 = Self.interpolateCrossing(target: 200, t1: prevTime, v1: prevSpeed, t2: nowTime, v2: nowSpeed)
            phase = .finished
            return buildRecord()
        }
        // 已完成 0-100 且松电门明显减速时自动定格成绩单
        if time0To100 != nil, (maxSpeedKmh - nowSpeed) >= Self.autoFinishDropKmh {
            phase = .finished
            return buildRecord()
        }
        return nil
    }

    private func buildRecord() -> AccelRecord {
        AccelRecord(
            time0To100: time0To100,
            time0To150: time0To150,
            time0To200: time0To200,
            maxSpeedKmh: maxSpeedKmh,
            peakG: peakG,
            samples: samples
        )
    }

    static func interpolateCrossing(target: Double, t1: Double, v1: Double, t2: Double, v2: Double) -> Double {
        guard v2 > v1, t2 > t1 else { return t2 }
        let ratio = max(0, min(1, (target - v1) / (v2 - v1)))
        return t1 + (t2 - t1) * ratio
    }

    static func computeG(fromKmh v1: Double, toKmh v2: Double, dt: Double) -> Double {
        guard dt > 0.005 else { return 0 }
        let dvMs = (v2 - v1) / 3.6
        let g = (dvMs / dt) / 9.80665
        // 钳制异常毛刺
        return max(-1.8, min(2.0, g))
    }

    /// 从 `StateReading` 读取高精度浮点 km/h（优先 `speed_float`，其次 `speed`）。
    static func preciseKmh(from reading: StateReading) -> Double? {
        func mph(_ label: String) -> Double? {
            reading.fields.first { $0.label == label }
                .flatMap { $0.value.split(separator: " ").first }
                .flatMap { Double($0) }
        }
        guard let v = mph("speed_float") ?? mph("speed") else { return nil }
        return v * 1.609344
    }
}

/// 历史测速成绩本地持久化（UserDefaults，最多保留最近 50 条）。
final class AccelHistoryStore {
    private let defaults: UserDefaults
    private let key = "teslable.accel.history.v1"

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    func load() -> [AccelRecord] {
        guard let data = defaults.data(forKey: key) else { return [] }
        return (try? JSONDecoder().decode([AccelRecord].self, from: data)) ?? []
    }

    func save(_ records: [AccelRecord]) {
        let trimmed = Array(records.prefix(50))
        if let data = try? JSONEncoder().encode(trimmed) {
            defaults.set(data, forKey: key)
        }
    }
}
