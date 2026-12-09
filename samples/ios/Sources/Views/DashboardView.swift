import SwiftUI
import UIKit

/// 横屏全屏 BLE 仪表盘：对照参考布局 1:1 还原（仅替换背景为深空午夜蓝极光微点阵），
/// 左侧支持左右滑动切换 5 个视图（胎压 / 地图 / 车辆动态 / 导航行程 / 三电温度），并与左下 5 个图标双向联动；
/// 中央展示 0 ms 直出车速与左右对称功率/动能回收条；右侧为黑胶唱片机、歌名与播放进度条。
struct DashboardView: View {
    @ObservedObject var monitor: MonitorModel
    @ObservedObject var diagnostics: StateDiagnosticsModel
    @Environment(\.dismiss) private var dismiss

    @State private var now = Date()
    @State private var selectedDock: DockItem = .car

    enum DockItem: Int, CaseIterable, Identifiable, Hashable {
        case tire = 0
        case map = 1
        case car = 2
        case nav = 3
        case temp = 4

        var id: Self { self }
        var symbol: String {
            switch self {
            case .tire: return "tirepressure"
            case .map: return "map"
            case .car: return "car.fill"
            case .nav: return "location.fill"
            case .temp: return "thermometer.medium"
            }
        }
    }

    // MARK: - 左侧各视图数据结构

    struct TireData {
        var fl: Double?
        var fr: Double?
        var rl: Double?
        var rr: Double?
    }

    struct NavData {
        var destination: String
        var distanceKm: String
        var etaMinutes: String
        var arrivalClock: String
        var arrivalBattery: String
    }

    struct TempData {
        var batteryHigh: Double?
        var batteryLow: Double?
        var motorFront: Double?
        var motorRear: Double?
        var brakeFL: Double?
        var brakeFR: Double?
        var brakeRL: Double?
        var brakeRR: Double?
    }

    var body: some View {
        let drive = diagnostics.lastDrive
        let climate = diagnostics.lastClimate
        let media = diagnostics.lastMedia
        let mediaDetail = diagnostics.lastMediaDetail
        let tireReading = diagnostics.lastTirePressure
        let chargeReading = diagnostics.lastCharge
        let state = ClusterState(live: monitor.live, link: monitor.link, now: now, drive: drive)

        let speedValue = monitor.liveSpeedKmh ?? (Int(drive.flatMap(ClusterState.kmh) ?? "") ?? 0)
        let speedDisplay = monitor.liveSpeedKmh.map(String.init) ?? (drive.flatMap(ClusterState.kmh) ?? "0")
        let powerKw = drive.flatMap(Self.powerKw)
        let gearDisplay = state.gear
        let insideTemp = climate.flatMap { Self.temperatureText($0, key: "inside_temp_celsius") } ?? "—"
        let outsideTemp = climate.flatMap { Self.temperatureText($0, key: "outside_temp_celsius") } ?? "—"
        let mediaInfo = Self.mediaSummary(media)
        let detailInfo = Self.mediaDetailSummary(mediaDetail, now: now, isPlaying: mediaInfo.isPlaying ?? false)
        let primaryTrackText = mediaInfo.title ?? detailInfo.album ?? detailInfo.station
        let subtitleParts = [mediaInfo.artist, detailInfo.album, detailInfo.station]
            .compactMap { $0 }
            .filter { $0 != primaryTrackText }
        var seenSub = Set<String>()
        let uniqueSubtitleParts = subtitleParts.filter { seenSub.insert($0).inserted }
        let trackSubtitle = uniqueSubtitleParts.isEmpty ? nil : uniqueSubtitleParts.joined(separator: " · ")
        let elapsedSec = detailInfo.elapsedSec
        let durationSec = detailInfo.durationSec
        let isPlaying = mediaInfo.isPlaying ?? false
        let tireData = Self.tireData(from: tireReading)
        let openParts = Set(ClusterPart.allCases.filter { state.closure($0) == .open })
        let chargeInfo = Self.chargeSummary(chargeReading)

        GeometryReader { geo in
            let h = geo.size.height
            let w = geo.size.width
            let dialSize = min(h * 0.80, w * 0.42)
            let sideSize = min(h * 0.42, w * 0.21)
            let horizontalPad = max(28, w * 0.04)

            ZStack {
                DashboardBackground()
                    .ignoresSafeArea()

                // 主体三栏：左侧 5 视图分页滑动 | 中央大圆形速度表盘 | 右侧黑胶唱片 + 曲目名与进度条
                HStack(spacing: 0) {
                    // 左侧：可左右滑动切换的 5 个视图，与左下角 5 图标双向绑定
                    TabView(selection: $selectedDock) {
                        TirePressurePane(tire: tireData, carHeight: sideSize * 1.10)
                            .tag(DockItem.tire)

                        DarkMapPlaceholderPane(size: sideSize * 1.12)
                            .tag(DockItem.map)

                        CarMotionPane(
                            openParts: openParts,
                            gear: gearDisplay,
                            speedKmh: speedValue,
                            carHeight: sideSize * 1.12,
                            isDimmed: state.isStale
                        )
                        .tag(DockItem.car)

                        NavigationInfoPane(nav: nil)
                            .tag(DockItem.nav)

                        PowertrainTempPane(temp: TempData())
                            .tag(DockItem.temp)
                    }
                    .tabViewStyle(.page(indexDisplayMode: .never))
                    .frame(maxWidth: .infinity, maxHeight: dialSize * 0.88)

                    // 中央：大圆形表盘
                    DashboardSpeedDial(
                        speedText: speedDisplay,
                        gear: gearDisplay,
                        powerKw: powerKw,
                        autoHold: speedDisplay == "0" && gearDisplay == .drive,
                        rangeKmText: chargeInfo.rangeKmText,
                        batteryPercentText: chargeInfo.batteryPercentText,
                        size: dialSize
                    )

                    // 右侧：黑胶唱片卡片 + 当前播放音乐名称 + 播放时间与进度条
                    VStack(spacing: 12) {
                        VinylPlayerCard(size: sideSize, isPlaying: isPlaying)

                        if primaryTrackText != nil || trackSubtitle != nil || durationSec != nil || elapsedSec != nil {
                            VStack(spacing: 6) {
                                if let title = primaryTrackText {
                                    HStack(spacing: 5) {
                                        Image(systemName: isPlaying ? "waveform" : "music.note")
                                            .font(.system(size: 11, weight: .semibold))
                                            .foregroundStyle(isPlaying ? Color(red: 0.16, green: 0.88, blue: 0.38) : .white.opacity(0.55))
                                        Text(title)
                                            .font(.system(size: 12.5, weight: .semibold))
                                            .foregroundStyle(.white.opacity(0.92))
                                            .lineLimit(1)
                                            .truncationMode(.tail)
                                    }
                                    .frame(maxWidth: sideSize * 0.96)
                                }

                                if let subtitle = trackSubtitle {
                                    Text(subtitle)
                                        .font(.system(size: 11, weight: .regular))
                                        .foregroundStyle(.white.opacity(0.62))
                                        .lineLimit(1)
                                        .truncationMode(.tail)
                                        .frame(maxWidth: sideSize * 0.96)
                                }

                                if let duration = durationSec, duration > 0 {
                                    MediaProgressBar(elapsedSec: elapsedSec ?? 0, durationSec: duration, width: sideSize * 0.92)
                                        .padding(.top, 2)
                                } else if let elapsed = elapsedSec, elapsed > 0 {
                                    Text(String(format: "%02d:%02d", elapsed / 60, elapsed % 60))
                                        .font(.system(size: 10, weight: .medium, design: .monospaced))
                                        .foregroundStyle(.white.opacity(0.55))
                                }
                            }
                            .frame(maxWidth: sideSize)
                        }
                    }
                    .frame(maxWidth: .infinity)
                }
                .padding(.horizontal, horizontalPad)

                // 顶部栏 + 底部栏覆盖层（底部栏与主体三栏共用 horizontalPad 与 dialSize，保证上下精准对齐）
                VStack {
                    topBar(insideTemp: insideTemp, outsideTemp: outsideTemp, w: w)
                        .padding(.horizontal, max(24, w * 0.035))
                    Spacer()
                    bottomBar(connected: monitor.isConnected, rttMs: drive?.durationMs, dialSize: dialSize)
                        .padding(.horizontal, horizontalPad)
                }
                .padding(.vertical, max(12, h * 0.035))
            }
        }
        .statusBarHidden(true)
        .persistentSystemOverlays(.hidden)
        .tickingNow($now)
        .onAppear {
            monitor.dashboardVisible = true
            AppOrientationDelegate.setOrientation(.landscape)
        }
        .onDisappear {
            monitor.dashboardVisible = false
            AppOrientationDelegate.setOrientation(.portrait)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
                AppOrientationDelegate.orientationLock = .allButUpsideDown
            }
        }
    }

    // MARK: - 顶部栏

    private func topBar(insideTemp: String, outsideTemp: String, w: CGFloat) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                HStack(spacing: 28) {
                    HStack(spacing: 8) {
                        Image(systemName: "car.fill")
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(Color(red: 0.16, green: 0.88, blue: 0.38))
                        Text(insideTemp)
                            .font(.system(size: 17, weight: .semibold).monospacedDigit())
                            .foregroundStyle(.white.opacity(0.92))
                    }
                    HStack(spacing: 8) {
                        Image(systemName: "sun.max.fill")
                            .font(.system(size: 17, weight: .semibold))
                            .foregroundStyle(Color(red: 0.16, green: 0.88, blue: 0.38))
                        Text(outsideTemp)
                            .font(.system(size: 17, weight: .semibold).monospacedDigit())
                            .foregroundStyle(.white.opacity(0.92))
                    }
                }
                .padding(.leading, max(44, w * 0.07))

                Spacer()

                Text(Self.timeFormatter.string(from: now))
                    .font(.system(size: 20, weight: .bold, design: .rounded).monospacedDigit())
                    .foregroundStyle(.white.opacity(0.95))
                    .padding(.trailing, max(36, w * 0.06))
            }

            Button { dismiss() } label: {
                Image(systemName: "chevron.left")
                    .font(.system(size: 20, weight: .semibold))
                    .foregroundStyle(.white.opacity(0.92))
                    .frame(width: 44, height: 36, alignment: .leading)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("退出仪表盘")
        }
    }

    // MARK: - 底部栏（三栏与主体严格对齐）

    private func bottomBar(connected: Bool, rttMs: Int?, dialSize: CGFloat) -> some View {
        HStack(spacing: 0) {
            HStack(spacing: 20) {
                ForEach(DockItem.allCases) { item in
                    Button {
                        withAnimation(.easeInOut(duration: 0.25)) {
                            selectedDock = item
                        }
                    } label: {
                        Image(systemName: item.symbol)
                            .font(.system(size: 18, weight: .medium))
                            .foregroundStyle(
                                selectedDock == item
                                    ? Color(red: 0.16, green: 0.88, blue: 0.38)
                                    : Color.white.opacity(0.45)
                            )
                            .frame(width: 26, height: 26)
                    }
                    .buttonStyle(.plain)
                }
            }
            .frame(maxWidth: .infinity)

            Color.clear.frame(width: dialSize, height: 1)

            HStack(spacing: 6) {
                if let rttMs {
                    Text("\(rttMs)ms")
                        .font(.system(size: 11, weight: .medium, design: .monospaced))
                        .foregroundStyle(.white.opacity(0.32))
                }
                BluetoothBadge(connected: connected)
                    .frame(width: 18, height: 24)
            }
            .frame(maxWidth: .infinity)
        }
    }

    private static let timeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "HH:mm"
        return f
    }()

    private static func powerKw(_ reading: StateReading) -> Double? {
        reading.fields.first { $0.label == "power" }
            .flatMap { Double($0.value) }
    }

    private static func temperatureText(_ reading: StateReading, key: String) -> String? {
        guard let field = reading.fields.first(where: { $0.presentKeys.contains(key) }),
              field.value != StateDiagnostics.absent else { return nil }
        return field.value.replacingOccurrences(of: " °C", with: "°C")
    }

    private static func mediaSummary(_ reading: StateReading?) -> (isPlaying: Bool?, title: String?, artist: String?) {
        guard let reading else { return (nil, nil, nil) }
        func textField(_ label: String) -> String? {
            guard let raw = reading.fields.first(where: { $0.label == label })?.value,
                  raw != StateDiagnostics.absent else { return nil }
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            return trimmed.isEmpty ? nil : trimmed
        }
        let status = textField("media_playback_status")
        let playing = status.map { $0.uppercased().contains("PLAYING") }
        return (playing, textField("now_playing_title"), textField("now_playing_artist"))
    }

    private static func mediaDetailSummary(
        _ reading: StateReading?,
        now: Date,
        isPlaying: Bool
    ) -> (elapsedSec: Int?, durationSec: Int?, album: String?, station: String?) {
        guard let reading else { return (nil, nil, nil, nil) }
        func intField(_ label: String) -> Int? {
            reading.fields.first { $0.label == label }.flatMap { Int($0.value) }
        }
        func textField(_ label: String) -> String? {
            guard let raw = reading.fields.first(where: { $0.label == label })?.value,
                  raw != StateDiagnostics.absent else { return nil }
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            return trimmed.isEmpty ? nil : trimmed
        }
        let rawDur = intField("now_playing_duration")
        let rawElap = intField("now_playing_elapsed")
        let inMillis = (rawDur ?? 0) > 10_000 || (rawElap ?? 0) > 10_000
        let dur = rawDur.flatMap { $0 > 0 ? (inMillis ? $0 / 1000 : $0) : nil }
        var elap = rawElap.map { max(0, inMillis ? $0 / 1000 : $0) }
        if elap == nil, dur != nil { elap = 0 }
        if let base = elap, isPlaying {
            let delta = max(0, Int(now.timeIntervalSince(reading.at)))
            elap = dur.map { min(base + delta, $0) } ?? (base + delta)
        } else if let base = elap, let dur {
            elap = min(base, dur)
        }
        return (elap, dur, textField("now_playing_album"), textField("now_playing_station"))
    }

    private static func chargeSummary(_ reading: StateReading?) -> (rangeKmText: String, batteryPercentText: String) {
        guard let reading else { return ("—km", "—%") }
        let percent = reading.fields.first { $0.presentKeys.contains("battery_level") }
            .flatMap { $0.value == StateDiagnostics.absent ? nil : $0.value } ?? "—%"

        func miles(_ key: String) -> Double? {
            reading.fields.first { $0.presentKeys.contains(key) }
                .flatMap { $0.value.split(separator: " ").first }
                .flatMap { Double($0) }
        }
        let rangeMiles = miles("battery_range") ?? miles("est_battery_range") ?? miles("ideal_battery_range")
        let rangeText = rangeMiles.map { "\(Int(($0 * 1.609344).rounded()))km" } ?? "—km"
        return (rangeText, percent)
    }

    private static func tireData(from reading: StateReading?) -> TireData {
        guard let reading else { return TireData() }
        func bar(_ key: String) -> Double? {
            reading.fields.first { $0.presentKeys.contains(key) }
                .flatMap { $0.value.split(separator: " ").first }
                .flatMap { Double($0) }
        }
        return TireData(
            fl: bar("tpms_pressure_fl"),
            fr: bar("tpms_pressure_fr"),
            rl: bar("tpms_pressure_rl"),
            rr: bar("tpms_pressure_rr")
        )
    }
}

// MARK: - 左侧视图 1：胎压视图

private struct TirePressurePane: View {
    let tire: DashboardView.TireData
    let carHeight: CGFloat

    var body: some View {
        HStack(spacing: 6) {
            VStack {
                tireCell(label: "左前", value: tire.fl, align: .trailing)
                Spacer()
                tireCell(label: "左后", value: tire.rl, align: .trailing)
            }
            .frame(height: carHeight * 0.92)

            Image("DashboardCarRear")
                .resizable()
                .scaledToFit()
                .frame(height: carHeight)
                .shadow(color: .black.opacity(0.55), radius: 10, y: 5)

            VStack {
                tireCell(label: "右前", value: tire.fr, align: .leading)
                Spacer()
                tireCell(label: "右后", value: tire.rr, align: .leading)
            }
            .frame(height: carHeight * 0.92)
        }
        .padding(.horizontal, 4)
    }

    private func tireCell(label: String, value: Double?, align: HorizontalAlignment) -> some View {
        let isAlert = value.map { $0 < 2.25 || $0 > 3.15 } ?? false
        let numColor: Color = isAlert ? Color(red: 1.0, green: 0.30, blue: 0.28) : .white
        return VStack(alignment: align, spacing: 1) {
            Text(label)
                .font(.system(size: 11, weight: .medium))
                .foregroundStyle(.white.opacity(0.50))
            Text(value.map { String(format: "%.2f", $0) } ?? "—")
                .font(.system(size: 18, weight: .bold, design: .rounded).monospacedDigit())
                .foregroundStyle(numColor)
            Text("bar")
                .font(.system(size: 10, weight: .medium))
                .foregroundStyle(isAlert ? numColor.opacity(0.85) : .white.opacity(0.45))
        }
        .frame(minWidth: 50, alignment: align == .leading ? .leading : .trailing)
    }
}

// MARK: - 左侧视图 2：暗黑地图占位卡片（纯矢量替代，不接入定位/地图 SDK）

private struct DarkMapPlaceholderPane: View {
    let size: CGFloat

    var body: some View {
        ZStack {
            // 暗黑地图底板
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .fill(Color(red: 0.08, green: 0.11, blue: 0.16))

            // 精致暗色街区 / 绿地 / 主干道 / 辅路
            Canvas { context, sz in
                let w = sz.width
                let h = sz.height

                // 公园绿地色块
                var park = Path()
                park.addRoundedRect(in: CGRect(x: w * 0.58, y: h * 0.08, width: w * 0.34, height: h * 0.28), cornerSize: CGSize(width: 8, height: 8))
                context.fill(park, with: .color(Color(red: 0.10, green: 0.24, blue: 0.20).opacity(0.75)))

                var park2 = Path()
                park2.addRoundedRect(in: CGRect(x: w * 0.06, y: h * 0.62, width: w * 0.26, height: h * 0.26), cornerSize: CGSize(width: 8, height: 8))
                context.fill(park2, with: .color(Color(red: 0.10, green: 0.22, blue: 0.18).opacity(0.65)))

                // 辅路网格
                var minor = Path()
                minor.move(to: CGPoint(x: 0, y: h * 0.32)); minor.addLine(to: CGPoint(x: w, y: h * 0.24))
                minor.move(to: CGPoint(x: 0, y: h * 0.76)); minor.addLine(to: CGPoint(x: w, y: h * 0.68))
                minor.move(to: CGPoint(x: w * 0.26, y: 0)); minor.addLine(to: CGPoint(x: w * 0.32, y: h))
                minor.move(to: CGPoint(x: w * 0.74, y: 0)); minor.addLine(to: CGPoint(x: w * 0.80, y: h))
                context.stroke(minor, with: .color(Color.white.opacity(0.11)), style: StrokeStyle(lineWidth: 2.5, lineCap: .round))

                // 主干道（斜穿居中）
                var major = Path()
                major.move(to: CGPoint(x: w * 0.44, y: h))
                major.addLine(to: CGPoint(x: w * 0.56, y: 0))
                context.stroke(major, with: .color(Color(red: 0.20, green: 0.30, blue: 0.44)), style: StrokeStyle(lineWidth: 8, lineCap: .round))

                // 蓝色导航引导线
                var route = Path()
                route.move(to: CGPoint(x: w * 0.50, y: h * 0.50))
                route.addLine(to: CGPoint(x: w * 0.56, y: 0))
                context.stroke(route, with: .color(Color(red: 0.16, green: 0.62, blue: 1.0).opacity(0.90)), style: StrokeStyle(lineWidth: 3.5, lineCap: .round))

                // 横向高架
                var cross = Path()
                cross.move(to: CGPoint(x: 0, y: h * 0.52))
                cross.addLine(to: CGPoint(x: w, y: h * 0.46))
                context.stroke(cross, with: .color(Color(red: 0.22, green: 0.28, blue: 0.36)), style: StrokeStyle(lineWidth: 5, lineCap: .round))
            }
            .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))

            // 居中红色车头导航箭头（1:1 对照视频）
            Image(systemName: "location.north.fill")
                .font(.system(size: 20, weight: .bold))
                .foregroundStyle(Color(red: 0.96, green: 0.26, blue: 0.24))
                .shadow(color: .black.opacity(0.6), radius: 4, y: 2)

            // 右上角缩放图标 + 右下角示意区名
            VStack {
                HStack {
                    Spacer()
                    Image(systemName: "arrow.up.left.and.arrow.down.right")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(.white.opacity(0.85))
                        .padding(6)
                        .background(Circle().fill(Color.black.opacity(0.55)))
                }
                Spacer()
                HStack {
                    Spacer()
                    Text("南山区")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(.white.opacity(0.70))
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(Color.black.opacity(0.45), in: Capsule())
                }
            }
            .padding(8)
        }
        .frame(width: size, height: size)
        .overlay(
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .strokeBorder(Color.white.opacity(0.14), lineWidth: 1)
        )
    }
}

// MARK: - 左侧视图 3：车辆动态视图（视频同款车尾尾迹 + 开关车门/前后备箱发光动画）

private struct CarMotionPane: View {
    let openParts: Set<ClusterPart>
    let gear: ClusterGear?
    let speedKmh: Int
    let carHeight: CGFloat
    let isDimmed: Bool
    private let photo = ClusterPhoto.top

    private var isDriving: Bool {
        (gear == .drive || gear == .reverse) && speedKmh > 0
    }

    private var trailIntensity: CGFloat {
        guard isDriving else { return 0 }
        return CGFloat(min(1.0, max(0.18, Double(speedKmh) / 110.0)))
    }

    private var openLabel: String? {
        if openParts.isEmpty { return nil }
        let order: [(ClusterPart, String)] = [
            (.doorFrontLeft, "主驾门"),
            (.doorFrontRight, "副驾门"),
            (.doorRearLeft, "左后门"),
            (.doorRearRight, "右后门"),
            (.frunk, "前备箱"),
            (.trunk, "后备箱"),
            (.chargePort, "充电口"),
        ]
        let names = order.compactMap { openParts.contains($0.0) ? $0.1 : nil }
        if names.count >= 4 { return "四门已打开" }
        return names.joined(separator: "·") + " 已打开"
    }

    var body: some View {
        VStack(spacing: 6) {
            ZStack {
                // 车尾柔和发光尾迹拖影（D 档行驶时出现，随车速拉长）
                if trailIntensity > 0 {
                    let trailH = carHeight * (0.45 + 0.55 * trailIntensity)
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .fill(
                            LinearGradient(
                                colors: [
                                    Color.white.opacity(0.28 * Double(trailIntensity)),
                                    Color(red: 0.72, green: 0.88, blue: 1.0).opacity(0.12 * Double(trailIntensity)),
                                    Color.clear,
                                ],
                                startPoint: .top,
                                endPoint: .bottom
                            )
                        )
                        .frame(width: carHeight * 0.44, height: trailH)
                        .blur(radius: 6)
                        .offset(y: carHeight * 0.34 + trailH * 0.22)
                }

                // 白色 Model 3 车模 + 开关门/前后备箱动态扇形门板与红光提示
                GeometryReader { geo in
                    let size = geo.size
                    ZStack {
                        // 车门展开扇形与前后备箱红光高亮（带弹簧动画）
                        CarDoorsOverlay(openParts: openParts, size: size)

                        Image("DashboardCarRear")
                            .resizable()
                            .scaledToFit()
                            .shadow(color: .black.opacity(0.55), radius: 12, y: 6)

                        // 开启部位小红标
                        ForEach(Array(openParts), id: \.self) { part in
                            let spot = photo.spot(part)
                            Image(systemName: part.openSymbol)
                                .font(.system(size: 11, weight: .bold))
                                .foregroundStyle(.white)
                                .padding(4)
                                .background(Circle().fill(Color(red: 0.96, green: 0.24, blue: 0.22)))
                                .shadow(color: Color.red.opacity(0.65), radius: 4)
                                .position(x: spot.icon.x * size.width, y: spot.icon.y * size.height)
                                .transition(.scale.combined(with: .opacity))
                        }
                    }
                    .frame(width: size.width, height: size.height)
                }
                .aspectRatio(photo.aspect, contentMode: .fit)
                .frame(height: carHeight)
                .scaleEffect(1.0 - trailIntensity * 0.14)
                .offset(y: -trailIntensity * 12)
            }

            if let label = openLabel {
                Text(label)
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(.white)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(Color(red: 0.92, green: 0.22, blue: 0.20).opacity(0.85), in: Capsule())
                    .transition(.opacity.combined(with: .move(edge: .bottom)))
            }
        }
        .opacity(isDimmed ? 0.65 : 1)
    }
}

/// 在车模两侧和前后绘制展开的半透明车门翼板与红光轮廓，让开关门一眼可见。
private struct CarDoorsOverlay: View {
    let openParts: Set<ClusterPart>
    let size: CGSize

    var body: some View {
        ZStack {
            // 左前门
            doorWing(isOpen: openParts.contains(.doorFrontLeft), isLeft: true)
                .position(x: size.width * 0.19, y: size.height * 0.44)
            // 右前门
            doorWing(isOpen: openParts.contains(.doorFrontRight), isLeft: false)
                .position(x: size.width * 0.81, y: size.height * 0.44)
            // 左后门
            doorWing(isOpen: openParts.contains(.doorRearLeft), isLeft: true)
                .position(x: size.width * 0.19, y: size.height * 0.65)
            // 右后门
            doorWing(isOpen: openParts.contains(.doorRearRight), isLeft: false)
                .position(x: size.width * 0.81, y: size.height * 0.65)

            // 前备箱开启光带
            if openParts.contains(.frunk) {
                Capsule()
                    .fill(Color(red: 1.0, green: 0.30, blue: 0.26).opacity(0.85))
                    .frame(width: size.width * 0.42, height: 5)
                    .shadow(color: .red.opacity(0.85), radius: 7)
                    .position(x: size.width * 0.5, y: size.height * 0.12)
                    .transition(.opacity)
            }

            // 后备箱开启光带
            if openParts.contains(.trunk) {
                Capsule()
                    .fill(Color(red: 1.0, green: 0.30, blue: 0.26).opacity(0.85))
                    .frame(width: size.width * 0.44, height: 5)
                    .shadow(color: .red.opacity(0.85), radius: 7)
                    .position(x: size.width * 0.5, y: size.height * 0.90)
                    .transition(.opacity)
            }
        }
    }

    /// 模拟一扇从前铰链向外张开的发光车门翼板。
    private func doorWing(isOpen: Bool, isLeft: Bool) -> some View {
        let len = size.height * 0.22
        return Capsule()
            .fill(
                LinearGradient(
                    colors: [
                        Color.white.opacity(0.92),
                        Color(red: 1.0, green: 0.34, blue: 0.30),
                    ],
                    startPoint: .top,
                    endPoint: .bottom
                )
            )
            .frame(width: 4.5, height: len)
            .shadow(color: Color.red.opacity(0.8), radius: 6)
            .rotationEffect(
                .degrees(isOpen ? (isLeft ? 48 : -48) : 0),
                anchor: .top
            )
            .opacity(isOpen ? 1 : 0)
    }
}

// MARK: - 左侧视图 4：导航行程视图（不接导航 SDK，支持演示与占位）

private struct NavigationInfoPane: View {
    let nav: DashboardView.NavData?

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            if let nav {
                Text("正在导航前往")
                    .font(.system(size: 11, weight: .medium))
                    .foregroundStyle(.white.opacity(0.52))

                HStack(alignment: .top, spacing: 6) {
                    Text("目的地")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(.white.opacity(0.58))
                    Text(nav.destination)
                        .font(.system(size: 16, weight: .bold))
                        .foregroundStyle(.white)
                        .lineLimit(2)
                        .fixedSize(horizontal: false, vertical: true)
                }

                Divider().overlay(Color.white.opacity(0.12))

                HStack(spacing: 18) {
                    navMetric(value: nav.distanceKm, label: "剩余距离", highlight: true)
                    navMetric(value: nav.etaMinutes, label: "预计耗时", highlight: false)
                }

                HStack(spacing: 18) {
                    navMetric(value: nav.arrivalClock, label: "到达时间", highlight: false)
                    navMetric(value: nav.arrivalBattery, label: "预计剩余", highlight: false)
                }
            } else {
                VStack(spacing: 8) {
                    Image(systemName: "location.slash")
                        .font(.system(size: 24))
                        .foregroundStyle(.white.opacity(0.35))
                    Text("暂无导航行程")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(.white.opacity(0.55))
                }
                .frame(maxWidth: .infinity)
            }
        }
        .padding(.horizontal, 12)
        .frame(maxWidth: 196, alignment: .leading)
    }

    private func navMetric(value: String, label: String, highlight: Bool) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(value)
                .font(.system(size: 16, weight: .bold, design: .rounded).monospacedDigit())
                .foregroundStyle(highlight ? Color(red: 0.16, green: 0.88, blue: 0.38) : .white)
            Text(label)
                .font(.system(size: 10.5, weight: .medium))
                .foregroundStyle(.white.opacity(0.48))
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

// MARK: - 左侧视图 5：三电与刹车温度视图（1:1 对照视频，纯 BLE 无数据时显示 —）

private struct PowertrainTempPane: View {
    let temp: DashboardView.TempData

    var body: some View {
        VStack(alignment: .leading, spacing: 11) {
            // 电池温度
            VStack(alignment: .leading, spacing: 4) {
                sectionHeader(symbol: "battery.75percent", title: "电池")
                HStack(spacing: 12) {
                    tempPair(prefix: "高", value: temp.batteryHigh, color: .white)
                    tempPair(prefix: "低", value: temp.batteryLow, color: Color(red: 0.36, green: 0.74, blue: 1.0))
                }
            }

            // 电机温度
            VStack(alignment: .leading, spacing: 4) {
                sectionHeader(symbol: "bolt.car.fill", title: "电机")
                HStack(spacing: 12) {
                    tempPair(prefix: "前", value: temp.motorFront, color: Color(red: 0.30, green: 0.88, blue: 0.56))
                    tempPair(prefix: "后", value: temp.motorRear, color: Color(red: 0.30, green: 0.88, blue: 0.56))
                }
            }

            // 四轮刹车温度
            VStack(alignment: .leading, spacing: 4) {
                sectionHeader(symbol: "circle.dashed", title: "刹车")
                HStack(spacing: 16) {
                    brakeCell(label: "左前", value: temp.brakeFL)
                    brakeCell(label: "右前", value: temp.brakeFR)
                }
                HStack(spacing: 16) {
                    brakeCell(label: "左后", value: temp.brakeRL)
                    brakeCell(label: "右后", value: temp.brakeRR)
                }
            }
        }
        .padding(.horizontal, 12)
        .frame(maxWidth: 196, alignment: .leading)
    }

    private func sectionHeader(symbol: String, title: String) -> some View {
        HStack(spacing: 5) {
            Image(systemName: symbol)
                .font(.system(size: 11, weight: .semibold))
                .foregroundStyle(.white.opacity(0.60))
            Text(title)
                .font(.system(size: 11.5, weight: .semibold))
                .foregroundStyle(.white.opacity(0.68))
        }
    }

    private func tempPair(prefix: String, value: Double?, color: Color) -> some View {
        HStack(spacing: 3) {
            Text(prefix)
                .font(.system(size: 11, weight: .medium))
                .foregroundStyle(.white.opacity(0.55))
            Text(value.map { String(format: "%.1f°C", $0) } ?? "—")
                .font(.system(size: 13.5, weight: .bold, design: .rounded).monospacedDigit())
                .foregroundStyle(value == nil ? .white.opacity(0.45) : color)
        }
    }

    private func brakeCell(label: String, value: Double?) -> some View {
        let color: Color
        if let v = value {
            if v >= 400 {
                color = Color(red: 0.96, green: 0.62, blue: 0.24)
            } else if v >= 200 {
                color = Color(red: 0.96, green: 0.80, blue: 0.28)
            } else {
                color = Color(red: 0.22, green: 0.88, blue: 0.48)
            }
        } else {
            color = .white.opacity(0.45)
        }
        return VStack(alignment: .leading, spacing: 1) {
            Text(label)
                .font(.system(size: 9.5, weight: .medium))
                .foregroundStyle(.white.opacity(0.48))
            Text(value.map { "\(Int($0.rounded()))°C" } ?? "—")
                .font(.system(size: 13, weight: .bold, design: .rounded).monospacedDigit())
                .foregroundStyle(color)
        }
        .frame(minWidth: 56, alignment: .leading)
    }
}

// MARK: - 全新深空极光微点阵背景

private struct DashboardBackground: View {
    var body: some View {
        ZStack {
            LinearGradient(
                colors: [
                    Color(red: 0.025, green: 0.045, blue: 0.085),
                    Color(red: 0.045, green: 0.085, blue: 0.145),
                    Color(red: 0.02, green: 0.035, blue: 0.065),
                ],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )

            RadialGradient(
                colors: [
                    Color(red: 0.10, green: 0.42, blue: 0.62).opacity(0.24),
                    Color(red: 0.04, green: 0.18, blue: 0.34).opacity(0.10),
                    .clear,
                ],
                center: UnitPoint(x: 0.5, y: 0.38),
                startRadius: 20,
                endRadius: 420
            )

            RadialGradient(
                colors: [
                    Color(red: 0.22, green: 0.32, blue: 0.52).opacity(0.16),
                    .clear,
                ],
                center: UnitPoint(x: 0.85, y: 0.85),
                startRadius: 10,
                endRadius: 260
            )

            Canvas { context, size in
                let step: CGFloat = 22
                var y: CGFloat = 11
                while y < size.height {
                    var x: CGFloat = 11
                    while x < size.width {
                        let rect = CGRect(x: x, y: y, width: 1.2, height: 1.2)
                        context.fill(Path(ellipseIn: rect), with: .color(.white.opacity(0.045)))
                        x += step
                    }
                    y += step
                }
            }
        }
    }
}

// MARK: - 中央大圆形速度表盘

private struct DashboardSpeedDial: View {
    let speedText: String
    let gear: ClusterGear?
    let powerKw: Double?
    let autoHold: Bool
    let rangeKmText: String
    let batteryPercentText: String
    let size: CGFloat

    var body: some View {
        ZStack {
            Circle()
                .fill(
                    RadialGradient(
                        colors: [
                            Color.white.opacity(0.13),
                            Color.white.opacity(0.07),
                            Color.black.opacity(0.32),
                        ],
                        center: .center,
                        startRadius: size * 0.05,
                        endRadius: size * 0.52
                    )
                )

            Circle()
                .strokeBorder(
                    LinearGradient(
                        colors: [
                            Color.white.opacity(0.28),
                            Color.white.opacity(0.10),
                            Color.white.opacity(0.18),
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    ),
                    lineWidth: 2
                )

            Circle()
                .inset(by: size * 0.032)
                .strokeBorder(Color.white.opacity(0.12), lineWidth: 1)

            VStack(spacing: size * 0.04) {
                // 续航公里数 + 电量百分比（如 398km  80%）
                HStack(spacing: size * 0.05) {
                    Text(rangeKmText)
                    Text(batteryPercentText)
                }
                .font(.system(size: size * 0.056, weight: .semibold, design: .rounded).monospacedDigit())
                .foregroundStyle(.white.opacity(0.86))

                // 居中超大车速
                Text(speedText)
                    .font(.system(size: size * 0.36, weight: .bold, design: .rounded).monospacedDigit())
                    .foregroundStyle(.white)
                    .minimumScaleFactor(0.6)
                    .lineLimit(1)
                    .shadow(color: .black.opacity(0.35), radius: 6, y: 2)
                    .accessibilityIdentifier("dashboardSpeed")

                // 居中左右对称功率 / 动能回收条
                TeslaPowerRegenBar(powerKw: powerKw, width: size * 0.56)

                // P R N D + (H)
                HStack(spacing: size * 0.048) {
                    ForEach(ClusterGear.allCases, id: \.self) { item in
                        Text(item.letter)
                            .font(.system(size: size * 0.076, weight: item == gear ? .bold : .semibold, design: .rounded))
                            .foregroundStyle(item == gear ? Color.white : Color.white.opacity(0.38))
                    }
                    AutoHoldBadge(active: autoHold, size: size * 0.072)
                }
                .padding(.top, size * 0.01)
            }
        }
        .frame(width: size, height: size)
    }
}

/// 音乐播放进度条 + 左右时间（如 `01:12` / `04:29`）。
private struct MediaProgressBar: View {
    let elapsedSec: Int
    let durationSec: Int
    let width: CGFloat

    var body: some View {
        let ratio = durationSec > 0 ? CGFloat(min(1.0, max(0.0, Double(elapsedSec) / Double(durationSec)))) : 0
        VStack(spacing: 4) {
            ZStack(alignment: .leading) {
                Capsule()
                    .fill(Color.white.opacity(0.20))
                    .frame(width: width, height: 3)
                Capsule()
                    .fill(Color(red: 0.16, green: 0.88, blue: 0.38))
                    .frame(width: max(3, width * ratio), height: 3)
            }
            HStack {
                Text(Self.mmss(elapsedSec))
                Spacer()
                Text(Self.mmss(durationSec))
            }
            .font(.system(size: 10, weight: .medium, design: .monospaced))
            .foregroundStyle(.white.opacity(0.55))
            .frame(width: width)
        }
    }

    private static func mmss(_ sec: Int) -> String {
        String(format: "%02d:%02d", sec / 60, sec % 60)
    }
}

/// Tesla 风格左右对称居中零点功率 / 动能回收条。
private struct TeslaPowerRegenBar: View {
    let powerKw: Double?
    let width: CGFloat

    private let zeroRatio: CGFloat = 0.50
    private let maxPowerKw: Double = 180
    private let maxRegenKw: Double = 70

    var body: some View {
        let kw = powerKw ?? 0
        let regenFrac = kw < 0 ? CGFloat(min(1.0, abs(kw) / maxRegenKw)) : 0
        let powerFrac = kw > 0 ? CGFloat(min(1.0, kw / maxPowerKw)) : 0
        let zeroX = width * zeroRatio
        let regenWidth = zeroX * regenFrac
        let powerWidth = (width - zeroX) * powerFrac

        ZStack(alignment: .leading) {
            Capsule()
                .fill(Color.white.opacity(0.20))
                .frame(width: width, height: 4.5)

            if regenWidth > 0.5 {
                Capsule()
                    .fill(
                        LinearGradient(
                            colors: [
                                Color(red: 0.12, green: 0.90, blue: 0.42),
                                Color(red: 0.08, green: 0.72, blue: 0.36),
                            ],
                            startPoint: .leading,
                            endPoint: .trailing
                        )
                    )
                    .frame(width: regenWidth, height: 4.5)
                    .shadow(color: Color(red: 0.12, green: 0.90, blue: 0.42).opacity(0.75), radius: 5)
                    .offset(x: zeroX - regenWidth)
            }

            if powerWidth > 0.5 {
                Capsule()
                    .fill(
                        LinearGradient(
                            colors: [
                                Color.white.opacity(0.78),
                                Color.white,
                            ],
                            startPoint: .leading,
                            endPoint: .trailing
                        )
                    )
                    .frame(width: powerWidth, height: 4.5)
                    .shadow(color: Color.white.opacity(0.55), radius: 4)
                    .offset(x: zeroX)
            }

            Rectangle()
                .fill(Color.white.opacity(0.55))
                .frame(width: 1.2, height: 8)
                .offset(x: zeroX - 0.6)
        }
        .frame(width: width, height: 8, alignment: .leading)
    }
}

/// 驻车保持 `(H)` 标志。
private struct AutoHoldBadge: View {
    let active: Bool
    let size: CGFloat

    var body: some View {
        HStack(spacing: 1) {
            Text("(").font(.system(size: size * 0.92, weight: .semibold))
            ZStack {
                Circle().strokeBorder(lineWidth: 1.4).frame(width: size * 0.95, height: size * 0.95)
                Text("H").font(.system(size: size * 0.58, weight: .bold, design: .rounded))
            }
            Text(")").font(.system(size: size * 0.92, weight: .semibold))
        }
        .foregroundStyle(active ? Color.white.opacity(0.92) : Color.white.opacity(0.35))
    }
}

// MARK: - 右侧黑胶唱片机卡片（带播放/停止右上角唱臂旋转动画）

private struct VinylPlayerCard: View {
    let size: CGFloat
    let isPlaying: Bool

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: size * 0.14, style: .continuous)
                .fill(Color.white.opacity(0.18))
                .overlay(
                    RoundedRectangle(cornerRadius: size * 0.14, style: .continuous)
                        .strokeBorder(Color.white.opacity(0.10), lineWidth: 1)
                )

            vinylDisc
                .frame(width: size * 0.80, height: size * 0.80)
                .shadow(color: .black.opacity(0.45), radius: 8, y: 4)

            GeometryReader { geo in
                let w = geo.size.width
                let h = geo.size.height
                let pivot = CGPoint(x: w * 0.88, y: h * 0.12)
                let armLength = w * 0.28

                ZStack {
                    ZStack {
                        Path { p in
                            p.move(to: pivot)
                            p.addLine(to: CGPoint(x: pivot.x - armLength, y: pivot.y - armLength * 0.14))
                        }
                        .stroke(
                            LinearGradient(
                                colors: [Color(white: 0.88), Color(white: 0.56)],
                                startPoint: .leading,
                                endPoint: .trailing
                            ),
                            style: StrokeStyle(lineWidth: 3.4, lineCap: .round)
                        )

                        RoundedRectangle(cornerRadius: 2)
                            .fill(isPlaying ? Color(red: 0.16, green: 0.88, blue: 0.38) : Color(white: 0.28))
                            .frame(width: 11, height: 6)
                            .rotationEffect(.degrees(10))
                            .position(x: pivot.x - armLength - 2, y: pivot.y - armLength * 0.14)
                    }
                    .rotationEffect(
                        .degrees(isPlaying ? -26 : 0),
                        anchor: UnitPoint(x: 0.88, y: 0.12)
                    )

                    Circle()
                        .fill(Color(white: 0.26))
                        .overlay(
                            Circle().strokeBorder(
                                isPlaying ? Color(red: 0.16, green: 0.88, blue: 0.38).opacity(0.75) : Color.white.opacity(0.28),
                                lineWidth: 1.5
                            )
                        )
                        .frame(width: size * 0.10, height: size * 0.10)
                        .position(pivot)
                }
            }
        }
        .frame(width: size, height: size)
    }

    private var vinylDisc: some View {
        ZStack {
            Circle().fill(Color(white: 0.04))

            Circle()
                .fill(
                    AngularGradient(
                        stops: [
                            .init(color: .white.opacity(0.24), location: 0.00),
                            .init(color: .clear, location: 0.10),
                            .init(color: .clear, location: 0.40),
                            .init(color: .white.opacity(0.20), location: 0.50),
                            .init(color: .clear, location: 0.60),
                            .init(color: .clear, location: 0.90),
                            .init(color: .white.opacity(0.24), location: 1.00),
                        ],
                        center: .center,
                        angle: .degrees(-10)
                    )
                )

            ForEach([0.74, 0.62, 0.50], id: \.self) { ratio in
                Circle()
                    .strokeBorder(Color.white.opacity(0.06), lineWidth: 0.8)
                    .frame(width: size * 0.80 * ratio, height: size * 0.80 * ratio)
            }

            Circle()
                .fill(Color(white: 0.48))
                .frame(width: size * 0.24, height: size * 0.24)
            Circle()
                .fill(Color(white: 0.18))
                .frame(width: size * 0.04, height: size * 0.04)
        }
    }
}

// MARK: - 矢量蓝牙图标

private struct BluetoothBadge: View {
    let connected: Bool

    var body: some View {
        Canvas { context, size in
            let w = size.width
            let h = size.height
            let cx = w * 0.5
            var path = Path()
            path.move(to: CGPoint(x: w * 0.22, y: h * 0.28))
            path.addLine(to: CGPoint(x: w * 0.78, y: h * 0.72))
            path.addLine(to: CGPoint(x: cx, y: h * 0.92))
            path.addLine(to: CGPoint(x: cx, y: h * 0.08))
            path.addLine(to: CGPoint(x: w * 0.78, y: h * 0.28))
            path.addLine(to: CGPoint(x: w * 0.22, y: h * 0.72))
            let color = connected
                ? Color(red: 0.96, green: 0.60, blue: 0.12)
                : Color.white.opacity(0.32)
            context.stroke(path, with: .color(color), style: StrokeStyle(lineWidth: 2.0, lineCap: .round, lineJoin: .round))
        }
    }
}
