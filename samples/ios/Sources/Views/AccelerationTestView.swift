import SwiftUI

/// 车涯（Dragy）风格 0–100 / 0–150 / 0–200 km/h BLE 直线加速测试页。
/// 全自动静止就绪 → 起步线性插值计时 → 自动锁时 100/150/200 里程碑 → 实时速度/G力曲线与历史 Time Slip 成绩单。
struct AccelerationTestView: View {
    @ObservedObject var monitor: MonitorModel
    @ObservedObject var diagnostics: StateDiagnosticsModel
    @Environment(\.dismiss) private var dismiss

    @State private var engine = AccelerationEngine()
    @State private var history: [AccelRecord] = []
    @State private var showsHistory = false
    @State private var lastIngestedAt: Date?

    private let store = AccelHistoryStore()

    var body: some View {
        let drive = diagnostics.lastDrive

        NavigationStack {
            ZStack {
                // 车涯标志性深黑碳素底色
                LinearGradient(
                    colors: [
                        Color(red: 0.04, green: 0.045, blue: 0.06),
                        Color(red: 0.06, green: 0.065, blue: 0.085),
                        Color(red: 0.03, green: 0.03, blue: 0.04),
                    ],
                    startPoint: .top,
                    endPoint: .bottom
                )
                .ignoresSafeArea()

                ScrollView(showsIndicators: false) {
                    VStack(spacing: 14) {
                        statusBanner
                        liveSpeedHeroCard(rttMs: drive?.durationMs)
                        milestonesRow
                        speedChartCard
                        actionButtons
                    }
                    .padding(.horizontal, 16)
                    .padding(.top, 8)
                    .padding(.bottom, 24)
                }
            }
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button { dismiss() } label: {
                        HStack(spacing: 4) {
                            Image(systemName: "chevron.left")
                            Text("返回")
                        }
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.white)
                    }
                }
                ToolbarItem(placement: .principal) {
                    HStack(spacing: 6) {
                        Text("BLE 加速测速")
                            .font(.headline.weight(.bold))
                            .foregroundStyle(.white)
                        bleBadge(rttMs: drive?.durationMs)
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button { showsHistory = true } label: {
                        HStack(spacing: 4) {
                            Image(systemName: "list.bullet.clipboard")
                            if !history.isEmpty {
                                Text("\(history.count)")
                                    .font(.caption.weight(.bold).monospacedDigit())
                            }
                        }
                        .foregroundStyle(.white.opacity(0.9))
                    }
                }
            }
            .toolbarBackground(.visible, for: .navigationBar)
            .toolbarBackground(Color(red: 0.05, green: 0.055, blue: 0.075), for: .navigationBar)
        }
        .preferredColorScheme(.dark)
        .sheet(isPresented: $showsHistory) {
            AccelHistorySheet(history: $history, store: store)
        }
        .onAppear {
            monitor.accelTestVisible = true
            history = store.load()
            let initialSpeed = diagnostics.lastDrive.flatMap(AccelerationEngine.preciseKmh) ?? 0
            engine.reset(currentSpeedKmh: initialSpeed)
        }
        .onDisappear {
            monitor.accelTestVisible = false
        }
        .onChange(of: diagnostics.lastDrive) { reading in
            guard let reading, reading.at != lastIngestedAt else { return }
            lastIngestedAt = reading.at
            guard let kmh = AccelerationEngine.preciseKmh(from: reading) else { return }
            if let record = engine.ingest(speedKmh: kmh, at: reading.at.timeIntervalSinceReferenceDate) {
                saveRecord(record)
            }
        }
    }

    // MARK: - 顶部 BLE 状态胶囊

    private func bleBadge(rttMs: Int?) -> some View {
        HStack(spacing: 4) {
            Circle()
                .fill(monitor.isConnected ? Color(red: 0.16, green: 0.88, blue: 0.38) : Color.gray)
                .frame(width: 7, height: 7)
            Text(rttMs.map { "\($0)ms" } ?? (monitor.isConnected ? "BLE" : "未连"))
                .font(.caption2.weight(.semibold).monospacedDigit())
                .foregroundStyle(.white.opacity(0.75))
        }
        .padding(.horizontal, 7)
        .padding(.vertical, 3)
        .background(Color.white.opacity(0.10), in: Capsule())
    }

    // MARK: - 状态横幅（车涯全自动状态指示）

    private var statusBanner: some View {
        let info: (badge: String, text: String, color: Color) = {
            switch engine.phase {
            case .waitingForStop:
                return ("WAIT", "请将车辆完全刹停至 0 km/h，自动进入就绪", Color(red: 0.96, green: 0.62, blue: 0.14))
            case .ready:
                return ("READY", "已就绪 · 全电门起步将全自动开始计时", Color(red: 0.16, green: 0.88, blue: 0.38))
            case .running:
                return ("RUN", "正在加速计时中 · 自动锁定 100 / 150 / 200", Color(red: 1.0, green: 0.25, blue: 0.22))
            case .finished:
                if engine.isReadyForNextLaunch {
                    return ("READY", "上轮成绩已保存 · 再次起步将自动开始新一轮", Color(red: 0.16, green: 0.88, blue: 0.38))
                }
                return ("DONE", "本轮完成并已保存 · 刹停至 0 后再次起步自动开跑", Color(red: 0.98, green: 0.76, blue: 0.20))
            }
        }()

        return HStack(spacing: 10) {
            Text(info.badge)
                .font(.caption2.weight(.black))
                .foregroundStyle(.black)
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
                .background(info.color, in: Capsule())

            Text(info.text)
                .font(.caption.weight(.medium))
                .foregroundStyle(.white.opacity(0.88))
                .lineLimit(1)
                .minimumScaleFactor(0.85)
            Spacer()
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .background(info.color.opacity(0.14), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(info.color.opacity(0.35), lineWidth: 1)
        )
    }

    // MARK: - 中央车涯风格实时测速与 G 力主卡片

    private func liveSpeedHeroCard(rttMs: Int?) -> some View {
        VStack(spacing: 14) {
            HStack(alignment: .lastTextBaseline, spacing: 6) {
                Text(String(format: "%.1f", engine.currentSpeedKmh))
                    .font(.system(size: 72, weight: .black, design: .rounded).monospacedDigit())
                    .foregroundStyle(.white)
                    .minimumScaleFactor(0.7)
                    .lineLimit(1)
                Text("km/h")
                    .font(.title3.weight(.bold))
                    .foregroundStyle(Color(red: 1.0, green: 0.28, blue: 0.24))
            }

            Divider().overlay(Color.white.opacity(0.10))

            // 计时器 | 实时 G 力 | 最高车速
            HStack(spacing: 0) {
                metricBox(
                    title: "已用时间",
                    value: String(format: "%.2f s", engine.elapsedTime),
                    accent: engine.phase == .running ? Color(red: 1.0, green: 0.30, blue: 0.25) : .white
                )
                verticalDivider
                metricBox(
                    title: "纵向 G 值",
                    value: String(format: "%.2f G", engine.currentG),
                    sub: String(format: "峰值 %.2f G", engine.peakG),
                    accent: Color(red: 0.16, green: 0.88, blue: 0.38)
                )
                verticalDivider
                metricBox(
                    title: "本轮极速",
                    value: String(format: "%.0f km/h", engine.maxSpeedKmh),
                    sub: rttMs.map { "采样 \($0)ms" },
                    accent: .white
                )
            }

            // 实时纵向 G 值动态条
            GForceBar(currentG: engine.currentG, peakG: engine.peakG)
        }
        .padding(16)
        .background(Color.white.opacity(0.055), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .strokeBorder(
                    engine.phase == .running
                        ? Color(red: 1.0, green: 0.25, blue: 0.22).opacity(0.55)
                        : Color.white.opacity(0.10),
                    lineWidth: 1.2
                )
        )
    }

    private func metricBox(title: String, value: String, sub: String? = nil, accent: Color) -> some View {
        VStack(spacing: 3) {
            Text(title)
                .font(.caption2.weight(.medium))
                .foregroundStyle(.white.opacity(0.52))
            Text(value)
                .font(.system(size: 18, weight: .bold, design: .rounded).monospacedDigit())
                .foregroundStyle(accent)
            if let sub {
                Text(sub)
                    .font(.system(size: 10, weight: .medium, design: .monospaced))
                    .foregroundStyle(.white.opacity(0.45))
            }
        }
        .frame(maxWidth: .infinity)
    }

    private var verticalDivider: some View {
        Rectangle().fill(Color.white.opacity(0.10)).frame(width: 1, height: 34)
    }

    // MARK: - 0-100 / 0-150 / 0-200 三大里程碑 Time Slip 卡片

    private var milestonesRow: some View {
        HStack(spacing: 10) {
            MilestoneCard(
                label: "0 - 100",
                targetKmh: 100,
                currentSpeed: engine.currentSpeedKmh,
                resultSec: engine.time0To100,
                bestSec: bestTime(\.time0To100),
                accent: Color(red: 1.0, green: 0.28, blue: 0.24)
            )
            MilestoneCard(
                label: "0 - 150",
                targetKmh: 150,
                currentSpeed: engine.currentSpeedKmh,
                resultSec: engine.time0To150,
                bestSec: bestTime(\.time0To150),
                accent: Color(red: 0.98, green: 0.62, blue: 0.16)
            )
            MilestoneCard(
                label: "0 - 200",
                targetKmh: 200,
                currentSpeed: engine.currentSpeedKmh,
                resultSec: engine.time0To200,
                bestSec: bestTime(\.time0To200),
                accent: Color(red: 0.16, green: 0.88, blue: 0.38)
            )
        }
    }

    // MARK: - 车涯双轴实时曲线图（速度 + G 力）

    private var speedChartCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("加速曲线 (km/h · G)")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.white.opacity(0.75))
                Spacer()
                HStack(spacing: 12) {
                    legendDot(color: Color(red: 1.0, green: 0.28, blue: 0.24), text: "车速")
                    legendDot(color: Color(red: 0.16, green: 0.88, blue: 0.38), text: "G力")
                }
            }

            AccelCurveChart(
                samples: engine.samples,
                time100: engine.time0To100,
                time150: engine.time0To150,
                time200: engine.time0To200
            )
            .frame(height: 170)
        }
        .padding(14)
        .background(Color.white.opacity(0.05), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(Color.white.opacity(0.09), lineWidth: 1)
        )
    }

    private func legendDot(color: Color, text: String) -> some View {
        HStack(spacing: 4) {
            Circle().fill(color).frame(width: 6, height: 6)
            Text(text).font(.caption2).foregroundStyle(.white.opacity(0.65))
        }
    }

    // MARK: - 底部操作按钮

    private var actionButtons: some View {
        HStack(spacing: 12) {
            Button {
                let speed = diagnostics.lastDrive.flatMap(AccelerationEngine.preciseKmh) ?? 0
                engine.reset(currentSpeedKmh: speed)
            } label: {
                Label(engine.phase == .finished ? "再来一轮" : "重置", systemImage: "arrow.counterclockwise")
                    .font(.subheadline.weight(.bold))
                    .foregroundStyle(.white)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 13)
                    .background(Color.white.opacity(0.12), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            }
            .buttonStyle(.plain)

            if engine.phase == .running {
                Button {
                    if let record = engine.finishManually() {
                        saveRecord(record)
                    }
                } label: {
                    Label("结束定格", systemImage: "flag.checkered")
                        .font(.subheadline.weight(.bold))
                        .foregroundStyle(.white)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 13)
                        .background(Color(red: 0.92, green: 0.22, blue: 0.20), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                }
                .buttonStyle(.plain)
            }
        }
    }

    private func bestTime(_ keyPath: KeyPath<AccelRecord, Double?>) -> Double? {
        history.compactMap { $0[keyPath: keyPath] }.min()
    }

    private func saveRecord(_ record: AccelRecord) {
        history.insert(record, at: 0)
        store.save(history)
    }
}

// MARK: - 单个里程碑成绩卡片

private struct MilestoneCard: View {
    let label: String
    let targetKmh: Double
    let currentSpeed: Double
    let resultSec: Double?
    let bestSec: Double?
    let accent: Color

    var body: some View {
        let achieved = resultSec != nil
        let progress = achieved ? 1.0 : min(1.0, max(0, currentSpeed / targetKmh))

        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(label)
                    .font(.caption.weight(.bold))
                    .foregroundStyle(.white.opacity(0.75))
                Spacer()
                if achieved {
                    Image(systemName: "checkmark.circle.fill")
                        .font(.caption)
                        .foregroundStyle(accent)
                }
            }

            if let sec = resultSec {
                HStack(alignment: .lastTextBaseline, spacing: 2) {
                    Text(String(format: "%.2f", sec))
                        .font(.system(size: 24, weight: .black, design: .rounded).monospacedDigit())
                        .foregroundStyle(accent)
                        .minimumScaleFactor(0.7)
                        .lineLimit(1)
                    Text("s")
                        .font(.caption.weight(.bold))
                        .foregroundStyle(accent.opacity(0.8))
                }
            } else {
                Text("—")
                    .font(.system(size: 24, weight: .bold, design: .rounded))
                    .foregroundStyle(.white.opacity(0.28))
            }

            GeometryReader { geo in
                ZStack(alignment: .leading) {
                    Capsule().fill(Color.white.opacity(0.12))
                    Capsule()
                        .fill(achieved ? accent : Color.white.opacity(0.55))
                        .frame(width: geo.size.width * progress)
                }
            }
            .frame(height: 4)

            Text(bestSec.map { String(format: "最佳 %.2fs", $0) } ?? "最佳 —")
                .font(.system(size: 10, weight: .medium, design: .monospaced))
                .foregroundStyle(.white.opacity(0.45))
                .lineLimit(1)
        }
        .padding(11)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(achieved ? accent.opacity(0.12) : Color.white.opacity(0.05), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .strokeBorder(achieved ? accent.opacity(0.50) : Color.white.opacity(0.09), lineWidth: 1)
        )
    }
}

// MARK: - 实时纵向 G 值横条

private struct GForceBar: View {
    let currentG: Double
    let peakG: Double

    var body: some View {
        let clamped = max(0, min(1.2, currentG))
        let ratio = clamped / 1.2
        VStack(spacing: 4) {
            GeometryReader { geo in
                ZStack(alignment: .leading) {
                    Capsule().fill(Color.white.opacity(0.10))
                    Capsule()
                        .fill(
                            LinearGradient(
                                colors: [
                                    Color(red: 0.16, green: 0.88, blue: 0.38),
                                    Color(red: 0.98, green: 0.72, blue: 0.14),
                                    Color(red: 1.0, green: 0.24, blue: 0.22),
                                ],
                                startPoint: .leading,
                                endPoint: .trailing
                            )
                        )
                        .frame(width: max(0, geo.size.width * ratio))
                }
            }
            .frame(height: 6)

            HStack {
                Text("0.0G")
                Spacer()
                Text("0.6G")
                Spacer()
                Text("1.2G")
            }
            .font(.system(size: 9.5, weight: .medium, design: .monospaced))
            .foregroundStyle(.white.opacity(0.38))
        }
    }
}

// MARK: - 车涯风格速度 / G 力双曲线 Canvas

private struct AccelCurveChart: View {
    let samples: [AccelSample]
    let time100: Double?
    let time150: Double?
    let time200: Double?

    var body: some View {
        Canvas { context, size in
            let padL: CGFloat = 30
            let padR: CGFloat = 10
            let padT: CGFloat = 10
            let padB: CGFloat = 18
            let chartW = max(1, size.width - padL - padR)
            let chartH = max(1, size.height - padT - padB)

            let maxSpeed: Double = 220
            let maxTime = max(6.0, (samples.last?.time ?? 0) * 1.08)

            func xPos(_ t: Double) -> CGFloat { padL + chartW * CGFloat(min(1, max(0, t / maxTime))) }
            func ySpeed(_ v: Double) -> CGFloat { padT + chartH * (1 - CGFloat(min(1, max(0, v / maxSpeed)))) }
            func yG(_ g: Double) -> CGFloat { padT + chartH * (1 - CGFloat(min(1, max(0, g / 1.4)))) }

            // 水平参考虚线：100 / 150 / 200 km/h
            for mark in [50.0, 100.0, 150.0, 200.0] {
                let y = ySpeed(mark)
                var line = Path()
                line.move(to: CGPoint(x: padL, y: y))
                line.addLine(to: CGPoint(x: padL + chartW, y: y))
                let isTarget = mark >= 100
                context.stroke(
                    line,
                    with: .color(.white.opacity(isTarget ? 0.18 : 0.08)),
                    style: StrokeStyle(lineWidth: 1, dash: isTarget ? [4, 4] : [])
                )
                context.draw(
                    Text("\(Int(mark))")
                        .font(.system(size: 9, weight: .medium, design: .monospaced))
                        .foregroundColor(.white.opacity(0.45)),
                    at: CGPoint(x: padL - 15, y: y)
                )
            }

            // 底轴时间标签
            for frac in [0.0, 0.5, 1.0] {
                let t = maxTime * frac
                context.draw(
                    Text(String(format: "%.1fs", t))
                        .font(.system(size: 9, weight: .medium, design: .monospaced))
                        .foregroundColor(.white.opacity(0.42)),
                    at: CGPoint(x: xPos(t), y: padT + chartH + 10)
                )
            }

            guard samples.count >= 2 else {
                context.draw(
                    Text("起步后自动绘制速度与 G 力曲线")
                        .font(.caption)
                        .foregroundColor(.white.opacity(0.32)),
                    at: CGPoint(x: padL + chartW / 2, y: padT + chartH / 2)
                )
                return
            }

            // G 力绿色半透明曲线
            var gPath = Path()
            for (idx, s) in samples.enumerated() {
                let pt = CGPoint(x: xPos(s.time), y: yG(s.gForce))
                if idx == 0 { gPath.move(to: pt) } else { gPath.addLine(to: pt) }
            }
            context.stroke(
                gPath,
                with: .color(Color(red: 0.16, green: 0.88, blue: 0.38).opacity(0.65)),
                style: StrokeStyle(lineWidth: 1.5, lineCap: .round, lineJoin: .round)
            )

            // 速度主曲线（烈焰红渐变）
            var sPath = Path()
            for (idx, s) in samples.enumerated() {
                let pt = CGPoint(x: xPos(s.time), y: ySpeed(s.speedKmh))
                if idx == 0 { sPath.move(to: pt) } else { sPath.addLine(to: pt) }
            }
            context.stroke(
                sPath,
                with: .linearGradient(
                    Gradient(colors: [
                        Color(red: 1.0, green: 0.62, blue: 0.18),
                        Color(red: 1.0, green: 0.25, blue: 0.22),
                    ]),
                    startPoint: CGPoint(x: padL, y: padT + chartH),
                    endPoint: CGPoint(x: padL + chartW, y: padT)
                ),
                style: StrokeStyle(lineWidth: 2.6, lineCap: .round, lineJoin: .round)
            )

            // 100 / 150 / 200 交点圆标
            let dots: [(Double?, Double, Color)] = [
                (time100, 100, Color(red: 1.0, green: 0.28, blue: 0.24)),
                (time150, 150, Color(red: 0.98, green: 0.62, blue: 0.16)),
                (time200, 200, Color(red: 0.16, green: 0.88, blue: 0.38)),
            ]
            for (tOpt, spd, col) in dots {
                guard let t = tOpt else { continue }
                let pt = CGPoint(x: xPos(t), y: ySpeed(spd))
                context.fill(Path(ellipseIn: CGRect(x: pt.x - 4, y: pt.y - 4, width: 8, height: 8)), with: .color(col))
                context.stroke(Path(ellipseIn: CGRect(x: pt.x - 4, y: pt.y - 4, width: 8, height: 8)), with: .color(.white), lineWidth: 1.2)
            }
        }
    }
}

// MARK: - 历史成绩 Sheet

private struct AccelHistorySheet: View {
    @Binding var history: [AccelRecord]
    let store: AccelHistoryStore
    @Environment(\.dismiss) private var dismiss
    @State private var expandedID: UUID?

    private static let dateFmt: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "MM-dd HH:mm"
        return f
    }()

    var body: some View {
        NavigationStack {
            List {
                if !history.isEmpty {
                    Section("历史最佳纪录") {
                        HStack {
                            bestItem("0-100", history.compactMap(\.time0To100).min())
                            bestItem("0-150", history.compactMap(\.time0To150).min())
                            bestItem("0-200", history.compactMap(\.time0To200).min())
                        }
                        .padding(.vertical, 4)
                    }
                }

                Section("测试记录 (\(history.count))") {
                    if history.isEmpty {
                        Text("暂无测速记录，在安全道路刹停起步即可自动记录")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(history) { item in
                            VStack(alignment: .leading, spacing: 8) {
                                HStack {
                                    Text(Self.dateFmt.string(from: item.date))
                                        .font(.caption.monospacedDigit())
                                        .foregroundStyle(.secondary)
                                    Spacer()
                                    Text(String(format: "极速 %.0f km/h · 峰值 %.2f G", item.maxSpeedKmh, item.peakG))
                                        .font(.caption2.monospacedDigit())
                                        .foregroundStyle(.secondary)
                                }
                                HStack(spacing: 14) {
                                    slipBadge("0-100", item.time0To100, Color(red: 1.0, green: 0.28, blue: 0.24))
                                    slipBadge("0-150", item.time0To150, Color(red: 0.98, green: 0.62, blue: 0.16))
                                    slipBadge("0-200", item.time0To200, Color(red: 0.16, green: 0.88, blue: 0.38))
                                    Spacer()
                                    Image(systemName: expandedID == item.id ? "chevron.up" : "chevron.down")
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                                if expandedID == item.id && item.samples.count >= 2 {
                                    AccelCurveChart(
                                        samples: item.samples,
                                        time100: item.time0To100,
                                        time150: item.time0To150,
                                        time200: item.time0To200
                                    )
                                    .frame(height: 130)
                                    .padding(.top, 4)
                                }
                            }
                            .contentShape(Rectangle())
                            .onTapGesture {
                                withAnimation(.easeInOut(duration: 0.2)) {
                                    expandedID = expandedID == item.id ? nil : item.id
                                }
                            }
                            .padding(.vertical, 3)
                        }
                    }
                }
            }
            .navigationTitle("测速历史")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    if !history.isEmpty {
                        Button("清空", role: .destructive) {
                            history = []
                            store.save([])
                        }
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
        }
        .preferredColorScheme(.dark)
    }

    private func bestItem(_ title: String, _ sec: Double?) -> some View {
        VStack(spacing: 2) {
            Text(title).font(.caption2).foregroundStyle(.secondary)
            Text(sec.map { String(format: "%.2fs", $0) } ?? "—")
                .font(.headline.bold().monospacedDigit())
                .foregroundStyle(sec != nil ? Color(red: 1.0, green: 0.28, blue: 0.24) : .secondary)
        }
        .frame(maxWidth: .infinity)
    }

    private func slipBadge(_ label: String, _ sec: Double?, _ color: Color) -> some View {
        HStack(spacing: 4) {
            Text(label).font(.caption2).foregroundStyle(.secondary)
            Text(sec.map { String(format: "%.2fs", $0) } ?? "—")
                .font(.subheadline.bold().monospacedDigit())
                .foregroundStyle(sec != nil ? color : .secondary)
        }
    }
}
