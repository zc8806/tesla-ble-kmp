import Foundation

/// 키·제어 탭 화면 상태(SFR-018). 연결과 모니터 키는 `MonitorEngine` 이 가진 것을 쓰고, 입력 변화는 `MonitorModel` 이 알려 준다.
/// 라이브러리 호출은 `BleClient`(액터)가 하고, 순서 규칙은 `KeyControlRunner`(순수)가 정한다.
/// 이 탭의 호출은 `exclusive` 로 한 번에 하나만 돈다(`05-key-control-tab.md` §Concurrency).
@MainActor
final class KeyControlModel: ObservableObject {
    struct ResultLine: Identifiable, Equatable {
        enum Tone { case info, ok, warn, fail }

        let id = UUID()
        let at: Date
        let title: String
        let text: String
        let tone: Tone
    }

    @Published private(set) var inputs = KeyControlInputs()
    /// 3단계 진행 줄(키 등록 요청과 확인).
    @Published private(set) var progress: [String] = []
    /// 새 것이 앞(위)에 온다. VIN 은 넣지 않는다.
    @Published private(set) var results: [ResultLine] = []
    @Published private(set) var status: StatusCard?
    /// Infotainment 공조·충전(SFR-025)의 화면 상태: 결과 미확인 범주와 마지막 읽기. 연결이 바뀌면 비운다.
    @Published private(set) var info = InfoUiState()
    /// 확인 대화상자를 기다리는 버튼(프렁크 열기, 원격 주행 허용).
    @Published var pendingConfirm: ControlButton?
    /// 키 등록 진행 팝업(SFR-021). `nil` 이면 보이지 않는다. 진행 중에는 닫을 수 없고(취소로 멈춘다), 끝나면 사용자가 닫는다.
    @Published private(set) var enrollmentPopup: EnrollmentPopup?
    /// "키 삭제 후 다시 만들기" 확인 대화상자(SFR-020).
    @Published var pendingReplaceConfirm = false
    /// 옛 키로 만든 상태를 버려야 하는 결과 뒤에 Control 탭에 알린다(키 목록의 "이 기기" 표시 등이 낡았다). `MonitorModel` 이 연결한다.
    var onKeyReplaced: (() -> ())?

    var steps: KeyControlSteps { KeyControlSteps(inputs) }

    /// "키 삭제 후 다시 만들기" 확인 문구. 손상된 키면 복구할 수 없다는 말이 들어간다.
    var replaceConfirmation: ControlButton.Confirmation { KeyReplacement.confirmation(corrupted: inputs.keyCorrupted) }

    private let backend: KeyControlBackend
    /// 연결이 바뀔 때마다 올라간다. 늦게 끝난 호출이 새 연결의 상태를 덮지 않게 한다.
    private var generation = 0
    /// 새 연결에서 아직 등록 확인(자동)을 하지 않았다.
    private var needsCheck = false
    /// 진행 중인 키 등록 흐름(취소 버튼이 이 Task 를 취소한다).
    private var enrollTask: Task<(), Never>?

    private static let maxResults = 100
    private static let autoRetrySeconds = 5

    init(backend: KeyControlBackend) {
        self.backend = backend
    }

    convenience init(engine: MonitorEngine) {
        self.init(backend: LiveKeyControlBackend(engine: engine))
    }

    // MARK: - 입력 변화 (MonitorModel 이 부른다)

    func connectionChanged(connected: Bool, hasKey: Bool) {
        let keyed = connected && hasKey
        guard connected != inputs.connected || keyed != inputs.hasKey else { return }
        generation += 1
        dismissEnrollmentPopup(because: L("연결이 바뀌어"))
        inputs.connected = connected
        inputs.hasKey = keyed
        status = nil // 상태 카드는 그 연결에서 읽은 것만 보여 준다
        info = .afterConnectionChange // 읽은 값과 미확인 표시도 그 연결의 것이다
        if connected {
            needsCheck = true
            checkIfNeeded()
        } else {
            needsCheck = false
            inputs.enrollment = .unknown // 연결이 끊기면 등록 상태를 다시 모른다
        }
    }

    func keyChanged(_ state: KeyState) {
        let ready = state == .ready
        let locked = state == .locked
        let corrupted = state == .corrupted
        guard ready != inputs.keyReady || locked != inputs.keyLocked || corrupted != inputs.keyCorrupted else { return }
        let wasReady = inputs.keyReady
        inputs.keyReady = ready
        inputs.keyLocked = locked
        inputs.keyCorrupted = corrupted
        if wasReady, !ready {
            generation += 1
            inputs.enrollment = .unknown // 키가 바뀌었다
            status = nil // 옛 키로 읽은 상태 카드와 등록 진행 줄은 새 키의 것이 아니다
            info = .afterConnectionChange
            progress = []
            dismissEnrollmentPopup(because: L("키가 바뀌어"))
        }
        checkIfNeeded()
    }

    func vinChanged(saved: Bool) {
        guard saved != inputs.vinSaved else { return }
        inputs.vinSaved = saved
    }

    /// 탭이 화면에 나타날 때. 다른 탭에서 키가 등록되거나 지워졌을 수 있어 등록 상태를 다시 확인한다.
    func tabAppeared() {
        needsCheck = true
        checkIfNeeded()
    }

    /// Control 탭이 이 기기의 키 등록을 바꿨을 수 있다(`SampleModel.onEnrollmentChange`).
    func enrollmentChangedElsewhere(_ change: SampleModel.EnrollmentChange) {
        switch change {
        case .enrolled:
            guard inputs.connected else { return }
            inputs.enrollment = .enrolled
        case .ownKeyRemoved:
            inputs.enrollment = .unknown
            needsCheck = true
            checkIfNeeded()
        }
    }

    // MARK: - 한 번에 하나

    private func exclusive(_ body: @MainActor () async -> ()) async {
        guard !inputs.busy else { return }
        inputs.busy = true
        await body()
        inputs.busy = false
        checkIfNeeded() // 바쁜 사이에 놓친 자동 확인
    }

    /// 키가 준비되고 키를 가진 연결이 있다.
    private var canCheck: Bool { inputs.keyReady && inputs.connected && inputs.hasKey }

    private func checkIfNeeded() {
        guard needsCheck, canCheck, !inputs.busy, inputs.enrollment != .checking else { return }
        Task { await autoCheck() }
    }

    /// 자동 확인 한 번. 결과를 모르면(`unknown`) 연결 직후 모니터의 첫 조회와 겹쳤을 수 있어 5초 뒤에 한 번만 더 한다.
    private func autoCheck(isRetry: Bool = false) async {
        let gen = generation
        var ran = false
        await exclusive { [self] in
            // 기다리는 사이에 조건이 바뀌었을 수 있다. 여기서(바쁨을 잡은 뒤) 한 번만 소비한다.
            guard canCheck, isRetry ? inputs.enrollment == .unknown : needsCheck else { return }
            needsCheck = false
            ran = true
            await runCheck(automatic: true)
        }
        guard ran, !isRetry, gen == generation, inputs.enrollment == .unknown else { return }
        try? await Task.sleep(for: .seconds(Self.autoRetrySeconds))
        guard gen == generation else { return }
        await autoCheck(isRetry: true)
    }

    // MARK: - 결과 줄

    private func add(_ title: String, _ text: String, _ tone: ResultLine.Tone) {
        results.insert(ResultLine(at: Date(), title: title, text: text, tone: tone), at: 0)
        if results.count > Self.maxResults { results.removeLast(results.count - Self.maxResults) }
    }

    private func addProgress(_ line: String) {
        progress.append("[\(Formatting.clockText(Date()))] \(line)")
    }

    func clearResults() { results.removeAll() }

    // MARK: - 단계 동작

    /// 1단계: 키를 만들거나 불러온다.
    func prepareKey() async {
        await exclusive { [self] in
            // 키 상태 입력은 엔진의 `.key` 갱신이 `MonitorModel.apply` 로 알려 준다.
            switch await backend.ensureKey() {
            case .ready:
                add(L("키"), L("준비됨"), .ok)
            case .locked:
                add(L("키"), L("잠겨 있습니다. 폰을 잠금 해제한 뒤 다시 누르세요(키는 지우지 않음)"), .warn)
            case .failed(let why):
                add(L("키"), L("실패: \(why)"), .fail)
            }
        }
    }

    /// 2단계: 모니터의 연결 루프를 바로 시작한다. 상태는 위 배너에 나온다.
    /// 키 없이 연결되어 있으면 먼저 끊는다(키를 가진 연결로 다시 맺는다).
    func connect() async {
        await exclusive { [self] in
            if steps.reconnectNeeded {
                add(L("연결"), L("키 없이 연결돼 있어 끊고 다시 연결합니다"), .info)
                await backend.disconnect()
            }
            if backend.connectNow() {
                add(L("연결"), L("시작함 (상태는 위 배너)"), .info)
            } else {
                add(L("연결"), L("저장된 VIN이 없거나 형식이 틀립니다"), .fail)
            }
        }
    }

    /// 3단계: 등록 상태 확인 버튼.
    func checkEnrollment() async {
        await exclusive { [self] in
            needsCheck = false
            await runCheck(automatic: false)
        }
    }

    /// `exclusive` 안에서만 부른다. `automatic` 이면 연결이 사라진 경우에 줄을 남기지 않는다.
    private func runCheck(automatic: Bool) async {
        let gen = generation
        inputs.enrollment = .checking
        let outcome = await backend.checkEnrollment()
        guard gen == generation else { return } // 그 사이 연결이 바뀜: 상태는 이미 처음으로 돌아갔다
        let report = outcome.report(automatic: automatic)
        inputs.enrollment = report.enrollment
        if let line = report.line { add(L("등록 확인"), line, report.tone) }
    }

    /// 3단계 "키 등록 요청" 버튼: 진행 팝업을 띄우고 등록 흐름을 시작한다. 이미 진행 중이거나 버튼이 꺼져 있으면 아무것도 하지 않는다.
    func startEnroll() {
        guard enrollTask == nil, enrollmentPopup == nil, steps.enroll.buttonEnabled else { return }
        enrollmentPopup = EnrollmentPopup()
        enrollTask = Task { [self] in
            await enroll()
            enrollTask = nil
        }
    }

    /// 팝업의 "취소": 기다리기를 실제로 멈춘다(요청 수집과 3초 확인 반복 둘 다 Task 취소로 끝난다). 이미 차량에 보낸 요청은 되돌릴 수 없다.
    func cancelEnroll() {
        enrollmentPopup?.requestCancel()
        enrollTask?.cancel()
    }

    /// 팝업의 "닫기"(끝난 뒤에만).
    func closeEnrollmentPopup() {
        guard let popup = enrollmentPopup, popup.canClose else { return }
        enrollmentPopup = nil
    }

    /// 연결이나 키가 바뀌면 팝업을 치우고 흐름을 멈춘다(앱이 이미 다음 상태로 넘어갔다). 진행 중이었으면 결과 줄을 남긴다.
    private func dismissEnrollmentPopup(because reason: String) {
        guard let popup = enrollmentPopup else { return }
        enrollTask?.cancel()
        enrollmentPopup = nil
        if popup.isActive { add(L("키 등록"), L("\(reason) 등록 기다리기를 중단했습니다(이미 보낸 요청은 되돌릴 수 없음)"), .warn) }
    }

    /// 3단계: 키 등록 요청. 단계는 `progress` 줄과 팝업에, 끝나면 등록 확인까지 한다(자동 확인, 3초 간격 최대 2분).
    func enroll() async {
        var ran = false
        await exclusive { [self] in
            ran = true
            progress = []
            let gen = generation
            let enrolled = await backend.pair { [weak self] update in
                await self?.received(update, generation: gen)
            }
            guard gen == generation else { return } // 연결이나 키가 바뀌어 팝업과 함께 이미 정리됐다
            if enrolled { inputs.enrollment = .enrolled }
            if enrollmentPopup?.phase == .cancelled {
                add(L("키 등록"), L("기다리기를 멈췄습니다(이미 보낸 요청은 되돌릴 수 없음)"), .warn)
            } else {
                add(L("키 등록"), enrolled ? L("등록 확인됨") : L("등록이 확인되지 않았습니다(진행 줄 참고)"), enrolled ? .ok : .warn)
            }
        }
        if !ran { enrollmentPopup = nil } // 다른 호출 때문에 시작하지 못했다
    }

    /// 등록 흐름이 알린 단계를 줄과 팝업에 반영한다. 연결이나 키가 바뀐 뒤의 알림은 버린다.
    private func received(_ update: EnrollmentUpdate, generation gen: Int) {
        guard gen == generation else { return }
        if let line = update.line { addProgress(line) }
        enrollmentPopup?.apply(update)
    }

    /// 1단계: 모니터 키를 지우고 새로 만든다(SFR-020). 확인 대화상자 뒤에 부른다. 그 사이 조건이 바뀌었으면 보내지 않고 이유를 남긴다.
    /// 연결·세션 캐시 처리와 실패 때 규칙은 `KeyReplacer`(순수) 와 `MonitorEngine.replaceKey()` 에 있다. 옛 키 ID 에 붙은 별명은 옮기지 않는다.
    func replaceKey() async {
        guard steps.replaceKeyEnabled else {
            add(L("키 삭제 후 다시 만들기"), L("보내지 않음: 지금은 할 수 없습니다(키가 준비되지 않았거나 다른 호출이 진행 중)"), .warn)
            return
        }
        await exclusive { [self] in
            let outcome = await backend.replaceKey()
            if outcome.dropsConnectionState {
                generation += 1
                status = nil
                info = .afterConnectionChange
                progress = []
            }
            if let enrollment = outcome.enrollmentAfter { inputs.enrollment = enrollment }
            add(L("키 삭제 후 다시 만들기"), outcome.line, outcome.tone)
            if outcome.dropsConnectionState { onKeyReplaced?() }
        }
    }

    // MARK: - 4단계 제어

    /// 버튼을 눌렀을 때. 확인이 필요한 버튼은 대화상자를 먼저 띄운다.
    func press(_ button: ControlButton) {
        if button.confirmation != nil {
            pendingConfirm = button
        } else {
            Task { await run(button) }
        }
    }

    /// 확인 대화상자에서 "보내기"를 눌렀을 때. 그 사이 조건이 바뀌었을 수 있어 4단계 규칙을 다시 따지고, 못 보내면 이유를 남긴다.
    func runConfirmed(_ button: ControlButton) async {
        if let why = KeyControlSteps.controlBlockReason(inputs) {
            add(button.title, L("보내지 않음: \(why)"), .warn)
            return
        }
        await run(button)
    }

    /// 세션 보장 → 명령(한 번) → 재조회(`KeyControlRunner`).
    func run(_ button: ControlButton) async {
        await exclusive { [self] in
            let gen = generation
            let backend = backend
            let report = await KeyControlRunner.run(
                ensureSession: { await backend.ensureVcsecSession() },
                command: { await backend.send(button) },
                requery: { await backend.statusCard() }
            )
            if gen == generation, let card = report.status { status = card }
            if gen == generation, let enrollment = report.enrollment { inputs.enrollment = enrollment }
            let tone: ResultLine.Tone
            switch report.kind {
            case .success: tone = .ok
            case .uncertain, .notSent: tone = .warn
            case .failure: tone = .fail
            }
            add(button.title, report.line, tone)
        }
    }

    // MARK: - 4단계 제어: Infotainment 공조·충전 (SFR-025)

    /// Infotainment 버튼(명령과 읽기). 누른 시점에 4단계 규칙으로 다시 확인해 보낼 수 없으면 이유를 결과에 남기고 보내지 않는다.
    /// 깨우지 않고, 자동으로 다시 보내지 않고, 끝난 뒤 `getState` 를 따로 부르지 않는다(`05-key-control-tab.md` §Infotainment controls).
    func pressInfo(_ cmd: InfoCommand) {
        if let why = InfotainmentControl.blockedReason(inputs) {
            add(cmd.label, L("보내지 않음 — \(why)"), .warn)
            return
        }
        Task { await runInfo(cmd) }
    }

    /// 누르기 한 번: `vehicleStatus()`(깨어 있을 때만 계속) → `startSession(INFOTAINMENT)` → 호출 한 번(`InfotainmentRunner`).
    /// 연결이 바뀐 뒤 끝났으면 결과(값, 미확인 표시, 등록 상태, 상태 카드)는 버리고 "버렸다"는 줄만 남긴다.
    func runInfo(_ cmd: InfoCommand) async {
        await exclusive { [self] in
            let gen = generation
            guard let link = backend.openInfotainment() else {
                add(cmd.label, L("먼저 연결하세요"), .warn)
                return
            }
            if cmd.isRead {
                let outcome = await InfotainmentRunner.run(
                    readStatus: { await link.readStatus() },
                    ensureSession: { await link.ensureSession() },
                    call: { await link.read(cmd.category) }
                )
                let current = gen == generation
                info = InfotainmentReducer.afterRead(info, cmd.category, outcome, current: current, at: Date())
                finishInfo(cmd, outcome, current: current)
            } else {
                let outcome = await InfotainmentRunner.run(
                    readStatus: { await link.readStatus() },
                    ensureSession: { await link.ensureSession() },
                    call: { await link.send(cmd) }
                )
                let current = gen == generation
                info = InfotainmentReducer.afterCommand(info, cmd, outcome, current: current)
                finishInfo(cmd, outcome, current: current)
            }
        }
    }

    private func finishInfo<Value>(_ cmd: InfoCommand, _ outcome: InfoOutcome<Value>, current: Bool) {
        guard current else {
            add(cmd.label, InfotainmentRunner.droppedText(cmd), .warn)
            return
        }
        if let enrollment = outcome.enrollment { inputs.enrollment = enrollment }
        if let card = outcome.status { status = card }
        let tone: ResultLine.Tone
        switch outcome.kind {
        case .success: tone = .ok
        case .uncertain, .notSent: tone = .warn
        case .failure: tone = .fail
        }
        add(cmd.label, InfotainmentRunner.resultText(cmd, outcome), tone)
    }

    /// 상태 카드의 "상태 새로고침". `vehicleStatus()` 는 키 없이도 되고 차량을 깨우지 않는다.
    func refreshStatus() async {
        await exclusive { [self] in
            let gen = generation
            let result = await backend.statusCard()
            if gen == generation, let card = result.card { status = card }
            add(L("상태 새로고침"), result.text, result.card == nil ? .warn : .ok)
        }
    }
}
