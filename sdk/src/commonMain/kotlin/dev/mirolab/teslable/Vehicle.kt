package dev.mirolab.teslable

import com.tesla.generated.carserver.common.ChargeSchedule
import com.tesla.generated.carserver.common.PreconditionSchedule
import com.tesla.generated.carserver.vehicle.VehicleData
import dev.mirolab.teslable.model.CabinOverheatProtectionTemperature
import dev.mirolab.teslable.model.ChargingPolicy
import dev.mirolab.teslable.model.ClimateKeeperMode
import dev.mirolab.teslable.model.KeyFormFactor
import dev.mirolab.teslable.model.KeyRole
import dev.mirolab.teslable.model.PairingEvent
import dev.mirolab.teslable.model.PublicKeyBytes
import dev.mirolab.teslable.model.SeatClimateLevel
import dev.mirolab.teslable.model.SeatPosition
import dev.mirolab.teslable.model.SessionInfoSummary
import dev.mirolab.teslable.model.StateCategory
import dev.mirolab.teslable.model.VehicleDomain
import dev.mirolab.teslable.model.VehicleEvent
import dev.mirolab.teslable.model.VehicleResult
import dev.mirolab.teslable.model.VehicleStatus
import dev.mirolab.teslable.model.Vin
import dev.mirolab.teslable.model.WhitelistEntry
import dev.mirolab.teslable.model.WhitelistSummary
import dev.mirolab.teslable.port.ConnectScanObservation
import dev.mirolab.teslable.port.TransportState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/**
 * 연결된 차량(SDD §2.3). 연결 하나에 객체 하나 — [disconnect] 뒤에는 명령이 `Failure(NotConnected)`이고, 다시 쓰려면
 * `TeslaBle.connect`로 새로 연결한다(설계 구체화 13). Infotainment 명령(M5)의 공통 규칙은 [climateOn]에 있다.
 * 모든 `timeout`은 null이면 설정 기본값.
 */
@Suppress("TooManyFunctions") // 공개 API 1:1 — 조회, 키, VCSEC 제어 12종, Infotainment 명령 51종(M5)
public interface Vehicle {
    /** VIN. */
    public val vin: Vin

    /** 개인키로 연결했는지(인증 명령·핸드셰이크 가능 여부). */
    public val hasKey: Boolean

    /**
     * 이 연결을 연 광고에 대해 `connect`가 스스로 본 값(FR-038, #134). 발견까지 걸린 시간, 신호 세기, 열기 시도 번호.
     * `connect(target = null)`이면 항상 있다. `scan`에서 받은 광고를 `target`으로 넘겨 그 광고로 열었으면 null이다 — 이 호출이
     * 본 것이 없고, 앱이 이미 그 광고를 가지고 있다. 연결 하나의 고정값이라 [disconnect] 뒤에도 그대로 읽을 수 있다.
     * 실패한 연결에는 결과가 없다 — 그 경우의 발견은 관찰 로그(`[connect:scan-hit]`)에 남는다.
     */
    public val scanObservation: ConnectScanObservation? get() = null

    /** BLE 연결 상태. 링크가 끊겨도(`Disconnected`) 세션 키와 스코프를 풀려면 [disconnect]를 불러야 한다. */
    public val connection: StateFlow<TransportState>

    /** 도메인별 세션 상태. */
    public val sessions: StateFlow<Map<VehicleDomain, SessionStatus>>

    /**
     * 차량이 요청 없이 보낸 **평문** VCSEC 브로드캐스트(FR-035). 원본 Go는 이 프레임을 버린다 — 원본에 없는 동작이다. 키도 세션도
     * 필요 없다(차량이 처음부터 평문으로 보낸 프레임만 나오고, 라이브러리가 복호화한 것은 나오지 않는다 — FR-112).
     *
     * - 연결 하나의 hot 스트림이다. 수집을 시작할 때 구독하며 그 전에 온 브로드캐스트는 받지 못한다(replay 0). 여러 곳에서 수집하면
     *   각자 같은 이벤트를 받는다.
     * - 프레임 하나에서 `vehicleStatus`는 [VehicleEvent.Status], `authenticationRequest`는 [VehicleEvent.AuthenticationRequest]가
     *   된다(둘 다 있으면 이 순서로 둘). 둘 다 없으면 [VehicleEvent.Unrecognized]. 차량은 바뀐 것이 없어도 상태를 반복해 보낸다 —
     *   반복은 변화가 아니며 비교는 앱이 한다.
     * - [connection]이 `Disconnected`가 되거나(이유와 상관없이) [disconnect]가 불리면, 먼저 온 쪽에서 **정상 완료**한다(예외 없음).
     *   이미 끝난 연결에서 수집하면 바로 끝난다. 그 순간 아직 넘겨주지 못한 프레임은 버려질 수 있다. 끊긴 이유와 재연결 판단은
     *   [connection]으로 하고(흐름 완료로 판단하지 않는다), 링크 손실 뒤에도 [disconnect]는 불러야 한다. 새 연결은 새 [Vehicle]의 새 흐름이다.
     * - 수집이 느리면 라이브러리가 프레임 64개까지 쌓아 두고, 넘치면 새 프레임을 버리고 WARN 로그를 남긴다. 버린 프레임은 이 연결의 모든
     *   수집자에게서 빠진다. 오류가 아니다.
     * - [VehicleEvent.raw]는 받은 프레임 그대로이며 VIN을 가리지 않는다 — 저장·공유 전에 앱이 가린다.
     */
    public val events: Flow<VehicleEvent>

    /**
     * 핸드셰이크(FR-012). 캐시로 준비된 도메인은 요청 없이 성공. 기기가 잠겨 개인키를 쓸 수 없으면(잠기기 전에 얻은 iOS `WHEN_UNLOCKED`
     * Secure Enclave 키) 차량의 첫 응답 직후 `Failure(KeyStoreError.Locked)` — 다시 시도하지 않는다. 키를 지우지 말고 잠금이 풀린 뒤
     * 다시 부른다(FR-037).
     */
    public suspend fun startSession(
        domains: Set<VehicleDomain> = VehicleDomain.ALL,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 연결을 끊는다(FR-005). 세션 캐시를 저장한 뒤 세션 키를 지운다. 멱등. */
    public suspend fun disconnect()

    /** 잠금·개폐·수면 상태(FR-031). 인증 없음. */
    public suspend fun vehicleStatus(timeout: Duration? = null): VehicleResult<VehicleStatus>

    /**
     * Infotainment 상태 [category] 하나를 조회한다(FR-033). Infotainment(GCM). 요청 하나에 종류 하나이며 합쳐서 묻는 방법은 없다.
     *
     * - 세션이 필요하다: 세션을 스스로 시작하지 않는다. `INFOTAINMENT` 세션이 없으면 보내지 않고 `Failure(NoSession)`이므로 [startSession]을 먼저 부른다.
     * - 차를 깨우지 않는다: Infotainment가 잠들어 있으면 `Uncertain(Timeout(afterSend = true))`로 끝난다. 깨우려면 [wakeUp]을 먼저 부른다.
     * - 값이 없는 것과 0은 다르다: 차량이 보내지 않은 필드는 null로 남고 0으로 바꾸지 않는다. `vehicleData`가 없는 응답은
     *   `Success(VehicleData())`이고 응답의 내용을 [category]와 맞춰 보지도 않으므로, 쓰는 필드마다 null을 확인한다.
     * - 응답이 차량의 크기 상한을 넘으면 `Uncertain(ProtocolFault(RESPONSE_MTU_EXCEEDED))`이며 다시 보내지 않는다(#116).
     * - `VehicleData`는 Wire 생성 타입이다. 공식 proto의 필드만 지원한다: `TESLEMETRY-EXT` 필드는 요청하지 않고, 값이 있어도 의미를 보장하지 않는다.
     * - 결과에는 위치·목적지가 들어 있을 수 있다. `toString()`을 포함해 로그에 남기지 않는다(FR-112).
     */
    public suspend fun getState(
        category: StateCategory,
        timeout: Duration? = null,
    ): VehicleResult<VehicleData>

    /** Experimental: unsolicited Infotainment VehicleData pushes (e.g. from [subscribeDriveState]). */
    public val drivePushEvents: Flow<VehicleData>

    /** Experimental: true when encrypted push frames arrived without a PII key and an untried public-key format remains. */
    public val needsDriveSubscriptionUpgrade: Boolean

    /** Experimental: send `VehicleDataSubscription` for `drive_state` and return a diagnostic summary string. */
    public suspend fun subscribeDriveState(
        durationSeconds: Int = 120,
        maxUpdateRateMs: Int = 20,
        timeout: Duration? = null,
    ): VehicleResult<String>

    /** Experimental: cancel active `VehicleDataSubscription` so the vehicle stops streaming push notifications. */
    public suspend fun cancelDriveSubscription(timeout: Duration? = null): VehicleResult<Unit>

    /** 화이트리스트 요약(FR-032). 인증 없음. */
    public suspend fun keySummary(timeout: Duration? = null): VehicleResult<WhitelistSummary>

    /** 등록된 키 목록(FR-025). 인증 없음. [timeout]은 전체 시간. */
    public suspend fun listKeys(timeout: Duration? = null): VehicleResult<List<WhitelistEntry>>

    /**
     * [publicKey]에 대한 [domain]의 세션정보(FR-024). 인증 없음. 등록돼 있지 않으면 `Failure(KeyNotPaired)`.
     * 페어링 확정은 `sessionInfo(publicKey, INFOTAINMENT)`로 확인한다. 이 연결의 키로 물으면 세션이 만들어져 [sessions]에도 반영된다
     * (기기가 잠겨 개인키를 쓸 수 없으면 조회는 성공하지만 세션은 만들어지지 않는다, FR-037).
     */
    public suspend fun sessionInfo(
        publicKey: PublicKeyBytes,
        domain: VehicleDomain,
        timeout: Duration? = null,
    ): VehicleResult<SessionInfoSummary>

    /**
     * 키 등록을 요청한다(FR-022, FR-023). 사용자가 키카드를 태그하고 차량 화면에서 승인해야 한다. 차가운 Flow — 수집할 때마다 한 번 보낸다.
     * 이벤트: `Sent`, `WaitingForTap`, `Unknown(raw)`가 중간에 오고, 끝 이벤트(`Accepted`, `Rejected`, `Failed`, `TimedOut`) 뒤 Flow가 끝난다.
     * 등록 확정은 `sessionInfo(publicKey, INFOTAINMENT)`. [timeout]이 null이면 [TeslaBleConfig.pairingTimeout].
     */
    public fun addKeyRequest(
        publicKey: PublicKeyBytes,
        role: KeyRole = KeyRole.OWNER,
        formFactor: KeyFormFactor = platformKeyFormFactor(),
        timeout: Duration? = null,
    ): Flow<PairingEvent>

    /**
     * 키를 바로 등록한다(FR-027, 이미 승인된 세션에서). VCSEC(GCM). 세션이 없으면 `NoSession`.
     * 실패는 `InsufficientPrivileges`/`KeychainRejected`. `Uncertain`이면 다시 보내지 말고 `listKeys()`로 확인.
     */
    public suspend fun addKey(
        publicKey: PublicKeyBytes,
        role: KeyRole = KeyRole.OWNER,
        formFactor: KeyFormFactor = platformKeyFormFactor(),
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 키를 삭제한다(FR-026). VCSEC(GCM). 실패는 `InsufficientPrivileges`/`KeychainRejected`. `Uncertain`이면 `listKeys()`로 확인. */
    public suspend fun removeKey(
        publicKey: PublicKeyBytes,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 잠금 (FR-040). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun lock(timeout: Duration? = null): VehicleResult<Unit>

    /** 잠금 해제 (FR-041). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun unlock(timeout: Duration? = null): VehicleResult<Unit>

    /** 차량 깨우기(VCSEC 세션만 필요) (FR-042). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun wakeUp(timeout: Duration? = null): VehicleResult<Unit>

    /** 원격 주행 허용 (FR-043). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun remoteDrive(timeout: Duration? = null): VehicleResult<Unit>

    /** 자동 잠금(Auto Secure) (FR-044). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun autoSecureVehicle(timeout: Duration? = null): VehicleResult<Unit>

    /** 트렁크 열기(`actuateTrunk`와 같다 — 토글) (FR-045). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun openTrunk(timeout: Duration? = null): VehicleResult<Unit>

    /** 트렁크 토글 (FR-045). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun actuateTrunk(timeout: Duration? = null): VehicleResult<Unit>

    /** 트렁크 닫기 (FR-045). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun closeTrunk(timeout: Duration? = null): VehicleResult<Unit>

    /** 프렁크 열기(닫기 명령은 없다) (FR-046). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun openFrunk(timeout: Duration? = null): VehicleResult<Unit>

    /** 토노 커버 열기(Cybertruck) (FR-047). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun openTonneau(timeout: Duration? = null): VehicleResult<Unit>

    /** 토노 커버 닫기(Cybertruck) (FR-047). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun closeTonneau(timeout: Duration? = null): VehicleResult<Unit>

    /** 토노 커버 멈춤(Cybertruck) (FR-047). VCSEC(GCM). 세션이 없으면 `NoSession`. `Uncertain`이면 다시 보내지 말고 `vehicleStatus()`로 확인(FR-102). */
    public suspend fun stopTonneau(timeout: Duration? = null): VehicleResult<Unit>

    /**
     * 공조 켜기 (FR-060). Infotainment(GCM). 아래 공조·충전 명령은 모두 같은 규칙을 따른다.
     *
     * - 세션이 필요하다: 스스로 시작하지 않는다. `INFOTAINMENT` 세션이 없으면 보내지 않고 `Failure(NoSession)`이므로 [startSession]을 먼저 부른다.
     * - 차를 깨우지 않는다: Infotainment가 잠들어 있으면 `Uncertain(Timeout(afterSend = true))`로 끝난다. 깨우려면 [wakeUp]을 먼저 부른다.
     * - `Uncertain`이면 차량이 실행했을 수 있다. 다시 보내지 말고 `getState`로 확인한다(FR-102). 라이브러리도 다시 보내지 않는다.
     * - 차량이 거부하면 `Failure(InfotainmentRejected(reason))`. `reason`은 차량이 준 문장이다.
     * - 인자 검증은 원본(Go)에 있는 것만 한다. 실패하면 아무것도 보내지 않고 `Failure(InvalidArgument)`.
     *
     * 확인: `getState(CLIMATE)`.
     */
    public suspend fun climateOn(timeout: Duration? = null): VehicleResult<Unit>

    /** 공조 끄기 (FR-060). 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`. */
    public suspend fun climateOff(timeout: Duration? = null): VehicleResult<Unit>

    /**
     * 좌석 히터 (FR-061). [levels]의 좌석마다 단계 하나. 좌석은 [SeatPosition] 선언 순서로 보내고(넣은 순서와 상관없다) 빈 맵도 보낸다.
     * 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`.
     */
    public suspend fun setSeatHeater(
        levels: Map<SeatPosition, SeatClimateLevel>,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 운전석·조수석 설정 온도, 섭씨 (FR-062). 범위를 검사하지 않는다(차량이 판단한다). 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`. */
    public suspend fun setClimateTemp(
        driverCelsius: Float,
        passengerCelsius: Float,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /**
     * 좌석 쿨러 (FR-063). [seat]는 `FRONT_LEFT`·`FRONT_RIGHT`만 받는다 — 그 밖이면 보내지 않고 `Failure(InvalidArgument)`.
     * 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`.
     */
    public suspend fun setSeatCooler(
        level: SeatClimateLevel,
        seat: SeatPosition,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 스티어링 휠 히터 (FR-064). 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`. */
    public suspend fun setSteeringWheelHeater(
        enabled: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /**
     * 자동 좌석 공조 (FR-065). 원본이 다루는 좌석(`UNKNOWN`, `FRONT_LEFT`, `FRONT_RIGHT`)만 보내고 나머지는 오류 없이 뺀다. 순서와 중복은
     * 그대로이고, 남은 좌석이 없어도 보낸다. 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`.
     */
    public suspend fun autoSeatAndClimate(
        seats: List<SeatPosition>,
        enabled: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 최대 사전 공조 (FR-066). 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`. */
    public suspend fun setPreconditioningMax(
        enabled: Boolean,
        manualOverride: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 공조 유지 모드 (FR-067). 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`. */
    public suspend fun setClimateKeeperMode(
        mode: ClimateKeeperMode,
        manualOverride: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 생화학 무기 방어 모드 (FR-068). 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`. */
    public suspend fun setBioweaponDefenseMode(
        enabled: Boolean,
        manualOverride: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 실내 과열 방지 (FR-069). 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`. */
    public suspend fun setCabinOverheatProtection(
        enabled: Boolean,
        fanOnly: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 실내 과열 방지가 동작하는 온도 단계 (FR-069). 규칙은 [climateOn]과 같다. 확인: `getState(CLIMATE)`. */
    public suspend fun setCabinOverheatProtectionTemperature(
        temperature: CabinOverheatProtectionTemperature,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 충전 시작 (FR-070). 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE)`. */
    public suspend fun chargeStart(timeout: Duration? = null): VehicleResult<Unit>

    /** 충전 중지 (FR-070). 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE)`. */
    public suspend fun chargeStop(timeout: Duration? = null): VehicleResult<Unit>

    /** 충전 한도(%) (FR-071). 값을 검사하지 않는다(차량이 판단한다). 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE)`. */
    public suspend fun setChargeLimit(
        percent: Int,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 충전 전류(A) (FR-072). 값을 검사하지 않는다(차량이 판단한다). 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE)`. */
    public suspend fun setChargingAmps(
        amps: Int,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 표준 범위까지 충전 (FR-073). 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE)`. */
    public suspend fun chargeStandardRange(timeout: Duration? = null): VehicleResult<Unit>

    /** 최대 범위까지 충전 (FR-073). 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE)`. */
    public suspend fun chargeMaxRange(timeout: Duration? = null): VehicleResult<Unit>

    /**
     * 예약 충전 (FR-074). [minutesAfterMidnight]는 차량 현지 시각 자정 뒤 분이며 검사하지 않는다. 규칙은 [climateOn]과 같다.
     * 확인: `getState(CHARGE)`.
     */
    public suspend fun scheduleCharging(
        enabled: Boolean,
        minutesAfterMidnight: Int,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /**
     * 예약 출발 (FR-075). 시각은 차량 현지 시각 자정 뒤 분이다. [departAtMinutes]가 0..1440(양 끝 포함) 밖이면 보내지 않고
     * `Failure(InvalidArgument)`이고 [offPeakEndMinutes]는 검사하지 않는다. 정책이 `OFF`면 그 부분을 보내지 않는다. 규칙은 [climateOn]과
     * 같다. 확인: `getState(CHARGE)`.
     */
    public suspend fun scheduleDeparture(
        departAtMinutes: Int,
        offPeakEndMinutes: Int,
        preconditioning: ChargingPolicy,
        offPeak: ChargingPolicy,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 예약 출발 해제 (FR-075). 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE)`. */
    public suspend fun clearScheduledDeparture(timeout: Duration? = null): VehicleResult<Unit>

    /** 저전력 모드 (FR-076). 규칙은 [climateOn]과 같다. 공식 `VehicleData`에 이 상태가 없어 `getState`로는 확인할 수 없다. */
    public suspend fun setLowPowerMode(
        enabled: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 하차 뒤 액세서리 전원 유지 (FR-077). 규칙은 [climateOn]과 같다. 공식 `VehicleData`에 이 상태가 없어 `getState`로는 확인할 수 없다. */
    public suspend fun setKeepAccessoryPowerMode(
        enabled: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /**
     * 충전 일정 추가 (FR-078). Wire 생성 타입 [schedule]을 그대로 보낸다(시각은 자정 뒤 분, `id`는 uint64를 담은 `Long`). 규칙은
     * [climateOn]과 같다. 확인: `getState(CHARGE_SCHEDULE)`.
     */
    public suspend fun addChargeSchedule(
        schedule: ChargeSchedule,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 충전 일정 삭제 (FR-079). [id]는 uint64를 담은 `Long`이다. 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE_SCHEDULE)`. */
    public suspend fun removeChargeSchedule(
        id: Long,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 종류별 충전 일정 일괄 삭제 (FR-080). 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE_SCHEDULE)`. */
    public suspend fun batchRemoveChargeSchedules(
        home: Boolean,
        work: Boolean,
        other: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /**
     * 사전 공조 일정 추가 (FR-081). Wire 생성 타입 [schedule]을 그대로 보낸다(시각은 자정 뒤 분, `id`는 uint64를 담은 `Long`). 규칙은
     * [climateOn]과 같다. 확인: `getState(PRECONDITIONING_SCHEDULE)`.
     */
    public suspend fun addPreconditionSchedule(
        schedule: PreconditionSchedule,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 사전 공조 일정 삭제 (FR-082). [id]는 uint64를 담은 `Long`이다. 규칙은 [climateOn]과 같다. 확인: `getState(PRECONDITIONING_SCHEDULE)`. */
    public suspend fun removePreconditionSchedule(
        id: Long,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 종류별 사전 공조 일정 일괄 삭제 (FR-083). 규칙은 [climateOn]과 같다. 확인: `getState(PRECONDITIONING_SCHEDULE)`. */
    public suspend fun batchRemovePreconditionSchedules(
        home: Boolean,
        work: Boolean,
        other: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 충전 포트 열기 (FR-052). 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE)`(`charge_port_door_open`). */
    public suspend fun openChargePort(timeout: Duration? = null): VehicleResult<Unit>

    /** 충전 포트 닫기 (FR-052). 규칙은 [climateOn]과 같다. 확인: `getState(CHARGE)`(`charge_port_door_open`). */
    public suspend fun closeChargePort(timeout: Duration? = null): VehicleResult<Unit>

    /**
     * 인증된 빈 명령 (FR-034). 아무것도 바꾸지 않는다. `Success`면 차량이 이 키를 알고 Infotainment가 답했다는 뜻이다. 규칙은
     * [climateOn]과 같다(세션이 없으면 `NoSession`, 잠들어 있으면 `Uncertain(Timeout(afterSend = true))`). 상태를 바꾸지 않으므로
     * `Uncertain` 뒤에 앱이 다시 불러도 된다. 라이브러리는 다시 보내지 않는다.
     */
    public suspend fun ping(timeout: Duration? = null): VehicleResult<Unit>

    /** 창문 환기 (FR-050). 규칙은 [climateOn]과 같다. 확인: `getState(CLOSURES)`(`window_open_*`). */
    public suspend fun ventWindows(timeout: Duration? = null): VehicleResult<Unit>

    /** 창문 닫기 (FR-050). 규칙은 [climateOn]과 같다. 확인: `getState(CLOSURES)`(`window_open_*`). */
    public suspend fun closeWindows(timeout: Duration? = null): VehicleResult<Unit>

    /**
     * 선루프 절대 단계 (FR-051). 값을 검사하지 않고(차량이 판단한다) 0도 보낸다. 규칙은 [climateOn]과 같다.
     * 확인: `getState(CLOSURES)`(`sun_roof_percent_open`, `sun_roof_state`).
     */
    public suspend fun setSunroof(
        level: Int,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 경적 (FR-053). 규칙은 [climateOn]과 같다. 되읽을 상태가 없으므로 `Uncertain`이면 다시 보내지 말고 결과를 모름으로 둔다. */
    public suspend fun honkHorn(timeout: Duration? = null): VehicleResult<Unit>

    /** 라이트 점멸 (FR-053). 규칙은 [climateOn]과 같다. 되읽을 상태가 없으므로 `Uncertain`이면 다시 보내지 말고 결과를 모름으로 둔다. */
    public suspend fun flashLights(timeout: Duration? = null): VehicleResult<Unit>

    /** 센트리 모드 (FR-084). 규칙은 [climateOn]과 같다. 확인: `getState(CLOSURES)`(`sentry_mode_state`). */
    public suspend fun setSentryMode(
        enabled: Boolean,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /**
     * 발레 모드 켜기 (FR-085). [pin]은 ASCII 숫자(`0`~`9`) 정확히 네 개여야 하며, 아니면 보내지 않고
     * `Failure(InvalidArgument("PIN codes must be four digits"))`다. 라이브러리는 PIN을 오류·로그에 남기지 않으며 앱도 남기지 않는다.
     * 규칙은 [climateOn]과 같다. 확인: `getState(CLOSURES)`(`valet_mode`).
     */
    public suspend fun enableValetMode(
        pin: String,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /**
     * 발레 모드 끄기 (FR-085). 차량이 거부하며 준 사유가 "already off"로 끝나면(대소문자 구분) 이미 꺼진 것이므로 `Success`다.
     * 규칙은 [climateOn]과 같다. 확인: `getState(CLOSURES)`(`valet_mode`).
     */
    public suspend fun disableValetMode(timeout: Duration? = null): VehicleResult<Unit>

    /** 발레 PIN 초기화 (FR-085). 규칙은 [climateOn]과 같다. 확인: `getState(CLOSURES)`(`valet_pin_needed`). */
    public suspend fun resetValetPin(timeout: Duration? = null): VehicleResult<Unit>

    /** 볼륨 한 단계 올리기 (FR-090). 규칙은 [climateOn]과 같다. 확인: `getState(MEDIA)`(`audio_volume`). */
    public suspend fun volumeUp(timeout: Duration? = null): VehicleResult<Unit>

    /** 볼륨 한 단계 내리기 (FR-090). 규칙은 [climateOn]과 같다. 확인: `getState(MEDIA)`(`audio_volume`). */
    public suspend fun volumeDown(timeout: Duration? = null): VehicleResult<Unit>

    /**
     * 볼륨 절대값 (FR-090). [volume]이 0..10 밖이거나 NaN이면 보내지 않고 `Failure(InvalidArgument("invalid volume (should be in
     * [0, 10])"))`다. 0도 보낸다. 규칙은 [climateOn]과 같다. 확인: `getState(MEDIA)`(`audio_volume`).
     */
    public suspend fun setVolume(
        volume: Float,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 다음 곡 (FR-091). 규칙은 [climateOn]과 같다. 확인: `getState(MEDIA)`(`now_playing_title`). */
    public suspend fun mediaNextTrack(timeout: Duration? = null): VehicleResult<Unit>

    /** 이전 곡 (FR-091). 규칙은 [climateOn]과 같다. 확인: `getState(MEDIA)`(`now_playing_title`). */
    public suspend fun mediaPreviousTrack(timeout: Duration? = null): VehicleResult<Unit>

    /** 다음 즐겨찾기 (FR-091). 규칙은 [climateOn]과 같다. 확인: `getState(MEDIA)`(`now_playing_title`). */
    public suspend fun mediaNextFavorite(timeout: Duration? = null): VehicleResult<Unit>

    /** 이전 즐겨찾기 (FR-091). 규칙은 [climateOn]과 같다. 확인: `getState(MEDIA)`(`now_playing_title`). */
    public suspend fun mediaPreviousFavorite(timeout: Duration? = null): VehicleResult<Unit>

    /**
     * 재생·일시정지 토글 (FR-091). 두 번 실행되면 원래 상태로 돌아가므로 `Uncertain`이면 **절대 다시 보내지 말고**
     * `getState(MEDIA)`(`media_playback_status`)로 확인한 뒤 판단한다. 규칙은 [climateOn]과 같다.
     */
    public suspend fun toggleMediaPlayback(timeout: Duration? = null): VehicleResult<Unit>

    /**
     * 소프트웨어 업데이트 예약 (FR-092). [delaySeconds] 초 뒤에 시작하며 값을 검사하지 않는다. 규칙은 [climateOn]과 같다.
     * 확인: `getState(SOFTWARE_UPDATE)`(`status`, `scheduled_time_ms`).
     */
    public suspend fun scheduleSoftwareUpdate(
        delaySeconds: Int,
        timeout: Duration? = null,
    ): VehicleResult<Unit>

    /** 예약한 소프트웨어 업데이트 취소 (FR-092). 규칙은 [climateOn]과 같다. 확인: `getState(SOFTWARE_UPDATE)`(`status`). */
    public suspend fun cancelSoftwareUpdate(timeout: Duration? = null): VehicleResult<Unit>
}
