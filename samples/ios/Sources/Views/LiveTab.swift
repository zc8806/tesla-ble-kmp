import SwiftUI

/// Live 탭(SFR-011, SFR-014, SFR-022): 기어, 속도, 잠금, 차량 사진으로 만든 클러스터. VIN과 연결은 ⚙︎ 시트, 항목별 시각과 이벤트는 상세 시트에 있다.
struct LiveTab: View {
    @ObservedObject var monitor: MonitorModel
    @ObservedObject var diagnostics: StateDiagnosticsModel
    @ObservedObject var continuity: ScreenContinuity
    @State private var now = Date()
    /// 连接成功时的开场动画（0 → 200 → 0）正在显示的值；`nil` 表示没在播，显示真实速度。
    @State private var sweep: Double?
    /// 点击“仪表盘”按钮后进入全屏横屏仪表盘。
    @State private var showsDashboard = false
    /// 点击“测速”按钮后进入车涯风格 0-100/150/200 加速测试页。
    @State private var showsAccelTest = false

    var body: some View {
        let drive = diagnostics.lastDrive
        let state = ClusterState(live: monitor.live, link: monitor.link, now: now, drive: drive)
        VStack(spacing: 8) {
            header(state)
            VStack(spacing: 2) {
                gearRow(state.gear)
                AnimatedSpeed(text: state.speedText, sweep: sweep)
                    .font(.system(size: 88, weight: .bold, design: .rounded).monospacedDigit())
                    .accessibilityIdentifier("clusterSpeed")
                Text(drive.map { "km/h · \($0.durationMs) ms" } ?? "km/h")
                    .font(.subheadline.monospacedDigit())
                    .foregroundStyle(.secondary)
                Text(state.lockText).font(.subheadline).foregroundStyle(.secondary).padding(.top, 4)
            }
            .opacity(state.isStale ? 0.4 : 1)
            Button { continuity.showsDetail = true } label: {
                ClusterCar(photo: ClusterPhoto.photo(for: .phone), state: state).frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .buttonStyle(.plain)
            .opacity(state.isStale ? 0.4 : 1)
            .accessibilityLabel(L("차량 상태: \(state.closureSummary)"))
            .accessibilityHint(L("항목별 시각을 엽니다"))
            footer(state).opacity(state.isStale ? 0.4 : 1)
        }
        .padding(.horizontal, 16)
        .padding(.bottom, 8)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        // 시스템 화면 모드(라이트/다크)를 따른다. 다크 모드의 시스템 배경은 검정이다.
        .background(Color(uiColor: .systemBackground).ignoresSafeArea())
        .toolbar(.hidden, for: .navigationBar)
        .tickingNow($now)
        .clusterSheets(monitor: monitor, continuity: continuity)
        .fullScreenCover(isPresented: $showsDashboard) {
            DashboardView(monitor: monitor, diagnostics: diagnostics)
        }
        .fullScreenCover(isPresented: $showsAccelTest) {
            AccelerationTestView(monitor: monitor, diagnostics: diagnostics)
        }
        .onChange(of: monitor.isConnected) { if $0 { playSweep() } }
    }

    /// 开场动画：1 秒升到 200，1 秒回到 0，然后交还给真实速度。
    private func playSweep() {
        sweep = 0
        Task { @MainActor in
            // 先让 0 画出来一帧：数字视图刚插入的那一帧不做插值，同一帧里设 200 会直接跳到 200。
            try? await Task.sleep(nanoseconds: 50_000_000)
            withAnimation(.easeInOut(duration: 1)) { sweep = 200 }
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            withAnimation(.easeInOut(duration: 1)) { sweep = 0 }
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            sweep = nil
        }
    }

    private func header(_ state: ClusterState) -> some View {
        ClusterHeader(
            state: state,
            onAccelTest: { showsAccelTest = true },
            onDashboard: { showsDashboard = true },
            onSettings: { continuity.showsSettings = true }
        )
    }

    private func gearRow(_ gear: ClusterGear?) -> some View { ClusterGearRow(gear: gear) }

    private func footer(_ state: ClusterState) -> some View {
        VStack(spacing: 6) {
            Text(state.closureSummary).font(.subheadline.weight(.semibold))
                .foregroundStyle(state.closureSummary.hasSuffix(L("열림")) ? Color.red : .secondary)
                .multilineTextAlignment(.center)
            HStack {
                Label(state.presenceText, systemImage: "person.fill")
                Spacer()
                Label(state.sleepText, systemImage: "moon.fill")
            }
            .font(.footnote).foregroundStyle(.secondary)
            Divider()
            Button { continuity.showsDetail = true } label: {
                Text(monitor.live.recent.first.map { "\(Formatting.clockText($0.at))  \($0.text)" } ?? L("최근 이벤트 없음"))
                    .font(.caption.monospacedDigit()).foregroundStyle(.secondary).lineLimit(1)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .buttonStyle(.plain)
        }
    }
}

/// 연결 상태 점과 문구, 신선도, VIN과 연결 설정 버튼(⚙︎). Live 탭과 넓은 화면의 오른쪽 영역(SFR-024)이 같이 쓴다.
struct ClusterHeader: View {
    let state: ClusterState
    var onAccelTest: (() -> ())? = nil
    var onDashboard: (() -> ())? = nil
    let onSettings: () -> ()

    var body: some View {
        HStack(alignment: .top, spacing: 8) {
            Circle().fill(state.isStale ? Color.gray : .green).frame(width: 9, height: 9)
            VStack(alignment: .leading, spacing: 0) {
                Text(state.headline).lineLimit(2).accessibilityIdentifier("linkBanner")
                if let freshness = state.freshness { Text(freshness) }
            }
            .font(.footnote).foregroundStyle(.secondary)
            Spacer()
            if let onAccelTest {
                Button(action: onAccelTest) {
                    Label("测速", systemImage: "stopwatch.fill")
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 9)
                        .padding(.vertical, 5)
                        .background(Color(red: 0.95, green: 0.25, blue: 0.22).opacity(0.24), in: Capsule())
                        .overlay(Capsule().strokeBorder(Color(red: 1.0, green: 0.30, blue: 0.26).opacity(0.5), lineWidth: 0.8))
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("openAccelTestButton")
            }
            if let onDashboard {
                Button(action: onDashboard) {
                    Label("仪表盘", systemImage: "gauge.with.dots.needle.67percent")
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 9)
                        .padding(.vertical, 5)
                        .background(Color.white.opacity(0.14), in: Capsule())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("openDashboardButton")
            }
            Button(action: onSettings) { Image(systemName: "gearshape.fill") }
                .accessibilityLabel(L("VIN과 연결 설정"))
        }
    }
}

/// 기어 줄 P R N D. 지금 기어만 진하게 보인다.
struct ClusterGearRow: View {
    let gear: ClusterGear?

    var body: some View {
        HStack(spacing: 24) {
            ForEach(ClusterGear.allCases, id: \.self) { item in
                Text(item.letter)
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(item == gear ? Color.primary : Color.primary.opacity(0.25))
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(L("기어 \(gear?.letter ?? ClusterText.none)"))
    }
}

/// VIN이 알려질 때 설정 시트를 자동으로 띄우고(`ScreenContinuity.vinKnownChanged`, 다시 구독해도 한 번), 설정 시트와 상세 시트를 `ScreenContinuity` 의 값으로 연다.
private struct ClusterSheets: ViewModifier {
    @ObservedObject var monitor: MonitorModel
    @ObservedObject var continuity: ScreenContinuity

    func body(content: Content) -> some View {
        content
            .onReceive(monitor.$vinKnown) { continuity.vinKnownChanged($0, savedVin: monitor.savedVin) }
            .sheet(isPresented: $continuity.showsSettings) { ClusterSettingsSheet(monitor: monitor) }
            .sheet(isPresented: $continuity.showsDetail) { ClusterDetailSheet(monitor: monitor) }
    }
}

extension View {
    func clusterSheets(monitor: MonitorModel, continuity: ScreenContinuity) -> some View {
        modifier(ClusterSheets(monitor: monitor, continuity: continuity))
    }
}

/// VIN 저장·지우기, 연결·끊기. VIN이 없으면 Live 탭이 처음 열 때 자동으로 띄운다.
struct ClusterSettingsSheet: View {
    @ObservedObject var monitor: MonitorModel
    @State private var vinText = ""
    @State private var vinError = false
    @Environment(\.dismiss) private var dismiss
    @AppStorage(AppLanguage.storageKey) private var language = AppLanguage.korean.rawValue

    var body: some View {
        NavigationStack {
            Form {
                Section { LinkBanner(monitor: monitor).listRowInsets(EdgeInsets()).listRowBackground(Color.clear) }
                // 두 언어로 같이 적어, 지금 어느 언어든 찾을 수 있게 한다.
                Section(header: Text(verbatim: "언어 · 语言")) {
                    Picker(selection: $language) {
                        ForEach(AppLanguage.allCases) { Text(verbatim: $0.displayName).tag($0.rawValue) }
                    } label: {
                        Text(verbatim: "언어 · 语言")
                    }
                    .pickerStyle(.segmented)
                }
                Section(L("차량")) {
                    if let masked = monitor.maskedVin {
                        Text(L("저장된 VIN: \(masked)"))
                    } else {
                        TextField(L("VIN (17자, 한 번만 입력하면 저장됩니다)"), text: $vinText)
                            .textInputAutocapitalization(.characters)
                            .autocorrectionDisabled()
                        if vinError { Text(L("VIN 형식이 맞지 않습니다")).font(.footnote).foregroundStyle(.red) }
                        Button(L("VIN 저장")) { vinError = !monitor.saveVin(vinText) }
                    }
                    Button(L("연결")) { _ = monitor.connect() }
                        .disabled(monitor.savedVin == nil)
                    Button(L("연결 끊기"), role: .destructive) { Task { await monitor.disconnect() } }
                    Button(L("VIN 지우기"), role: .destructive) { Task { await monitor.clearVin() } }
                        .disabled(monitor.savedVin == nil)
                    if monitor.isStopped {
                        Text(L("자동 재연결이 멈춰 있습니다. 연결 버튼을 누르면 다시 시작합니다.")).font(.footnote)
                    }
                }
            }
            .navigationTitle(L("VIN과 연결"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button(L("닫기")) { dismiss() } }
        }
    }
}

/// 항목별 원본 값과 마지막 변경 시각, 최근 이벤트(SFR-014)를 시트로 보여 준다.
struct ClusterDetailSheet: View {
    @ObservedObject var monitor: MonitorModel
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ClusterDetailForm(monitor: monitor)
                .navigationTitle(L("차량 상태"))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { Button(L("닫기")) { dismiss() } }
        }
    }
}

/// 항목별 원본 값과 마지막 변경 시각, 최근 이벤트(SFR-014). 시트와 넓은 화면의 왼쪽 영역(SFR-024)이 같이 쓴다.
struct ClusterDetailForm: View {
    @ObservedObject var monitor: MonitorModel
    @State private var now = Date()

    var body: some View {
        Form {
            Section(L("차량 상태 (방송 또는 조회)")) {
                if let last = monitor.live.lastStatusAt {
                    Text(L("마지막 수신 \(Formatting.clockText(last)) (\(Formatting.ago(since: last, now: now)))")).font(.footnote)
                } else {
                    Text(L("아직 받은 상태가 없습니다")).font(.footnote)
                }
                ForEach(LiveItemKey.allCases, id: \.self) { key in
                    LabeledContent(key.label) {
                        if let item = monitor.live.items[key] {
                            Text("\(item.value)  ·  \(item.changed ? L("바뀜") : L("처음 관측")) \(Formatting.clockText(item.since))")
                                .font(.footnote)
                        } else {
                            Text(ClusterText.none)
                        }
                    }
                }
                Text(L("참고: 실내 버튼으로 트렁크를 열고 닫으면 방송이 오지 않을 수 있습니다. 트렁크는 Query 탭의 vehicleStatus() 로 확인하세요."))
                    .font(.footnote)
            }
            Section(L("최근 이벤트 (바뀐 것, 인증 요청, 알 수 없는 방송)")) {
                if monitor.live.recent.isEmpty { Text(L("없음")).font(.footnote) }
                ForEach(monitor.live.recent) { MonoSmall("\(Formatting.clockText($0.at))  \($0.text)") }
            }
        }
        .tickingNow($now)
    }
}

/// 速度数字：开场扫表（`sweep`）做平滑插值；真实车速 0 ms 直出，避免动画拖尾增加延迟。
struct AnimatedSpeed: View {
    let text: String
    /// 开场动画的值。有值时显示它（动画由调用方的 withAnimation 驱动），不看 `text`。
    var sweep: Double? = nil

    var body: some View {
        if let sweep {
            SpeedDigits(value: sweep)
        } else {
            Text(text)
        }
    }
}

/// SwiftUI 每一帧把 `value` 插值后重画，显示四舍五入后的整数。
private struct SpeedDigits: View, Animatable {
    var value: Double
    var animatableData: Double {
        get { value }
        set { value = newValue }
    }

    var body: some View { Text(String(Int(value.rounded()))) }
}
