package dev.mirolab.teslable

import com.tesla.generated.carserver.common.ChargeSchedule
import com.tesla.generated.carserver.common.PreconditionSchedule
import com.tesla.generated.carserver.server.Response
import com.tesla.generated.carserver.vehicle.VehicleData
import dev.mirolab.teslable.application.dispatcher.SessionEvent
import dev.mirolab.teslable.application.infotainment.ResolvedVehiclePush
import dev.mirolab.teslable.application.vcsec.VcsecBroadcasts
import dev.mirolab.teslable.application.vehicle.VehicleSession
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
import dev.mirolab.teslable.model.VehicleError
import dev.mirolab.teslable.model.VehicleEvent
import dev.mirolab.teslable.model.VehicleResult
import dev.mirolab.teslable.model.VehicleStatus
import dev.mirolab.teslable.model.Vin
import dev.mirolab.teslable.model.WhitelistEntry
import dev.mirolab.teslable.model.WhitelistSummary
import dev.mirolab.teslable.port.ConnectScanObservation
import dev.mirolab.teslable.port.Transport
import dev.mirolab.teslable.port.TransportState
import dev.mirolab.teslable.protocol.decodeOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** [Vehicle] 구현: [VehicleSession] + 상태 흐름. [scope]는 연결 하나의 수명이며 [disconnect]가 취소하고 [onDisconnected]로 알린다. */
@Suppress("LongParameterList", "TooManyFunctions") // 조각들은 TeslaBle.connect만 만들고, 메서드는 Vehicle 공개 API와 1:1
internal class DefaultVehicle(
    override val vin: Vin,
    override val hasKey: Boolean,
    private val transport: Transport,
    private val session: VehicleSession,
    restored: Set<VehicleDomain>,
    private val scope: CoroutineScope,
    private val config: TeslaBleConfig,
    private val broadcasts: Flow<ByteArray>,
    private val onDisconnected: suspend (DefaultVehicle) -> Unit = {},
) : Vehicle {
    private val states =
        MutableStateFlow(
            VehicleDomain.ALL.associateWith { if (it in restored) SessionStatus.Ready(fromCache = true) else SessionStatus.None },
        )

    override val scanObservation: ConnectScanObservation? = transport.scanObservation
    override val connection: StateFlow<TransportState> = transport.state
    override val sessions: StateFlow<Map<VehicleDomain, SessionStatus>> = states.asStateFlow()

    private val closed = MutableStateFlow(false)
    private val resolvedPushes =
        MutableSharedFlow<VehicleData>(
            replay = 0,
            extraBufferCapacity = RESOLVED_PUSH_BUFFER,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    @Volatile
    private var pushPipelineJob: Job? = null

    @Volatile
    private var lastErrorAckMark: TimeMark? = null

    @Volatile
    private var errorAckCount = 0

    @Volatile
    private var ackInFlight = false

    @Volatile
    private var acceptedDriveRateMs: Int? = null

    override val needsDriveSubscriptionUpgrade: Boolean
        get() = session.piiCodec.shouldUpgradeForPiiKey()

    /** 연결이 끝났는지: 링크가 끊겼거나(`Disconnected`, 이유와 상관없이) [disconnect]가 불렸다. 둘 다 한 번 서면 되돌아가지 않는다. */
    private val ended: Flow<Boolean> = combine(connection, closed) { state, isClosed -> isClosed || state is TransportState.Disconnected }

    // 수집자마다 구독 하나(replay 0). 끝 신호가 오면 구독을 취소하고 채널을 닫아 정상 완료한다 — 앱의 수집 코루틴은 취소되지 않는다.
    // RENDEZVOUS: 느린 수집자를 위한 버퍼는 디스패처의 64개 하나뿐이다(넘치면 디스패처가 버리고 WARN, 문서의 숫자와 같게).
    override val events: Flow<VehicleEvent> =
        channelFlow {
            val frames =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    broadcasts.collect { frame -> VcsecBroadcasts.events(frame).forEach { send(it) } }
                }
            ended.first { it }
            frames.cancel()
        }.buffer(Channel.RENDEZVOUS)

    override val drivePushEvents: Flow<VehicleData> =
        channelFlow {
            ensurePushPipeline()
            val frames =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    resolvedPushes.collect { send(it) }
                }
            ended.first { it }
            frames.cancel()
        }.conflate()

    @OptIn(InternalTeslableApi::class)
    private fun ensurePushPipeline() {
        if (pushPipelineJob != null || closed.value) return
        pushPipelineJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val collector =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        session.infotainmentPushes.collect { msg ->
                            val raw = msg.protobuf_message_as_bytes?.toByteArray() ?: return@collect
                            val resp = Response.ADAPTER.decodeOrNull(raw) ?: return@collect
                            val resolved =
                                session.piiCodec.processResponse(resp, session.infotainmentVehiclePublicKey())
                                    ?: return@collect
                            resolvedPushes.tryEmit(resolved.data)
                            if (resolved.failedFieldNumbers.isNotEmpty()) {
                                maybeScheduleDecryptionErrorAck(resolved)
                            }
                        }
                    }
                ended.first { it }
                collector.cancel()
            }
    }

    private fun resetSessions() {
        states.value = VehicleDomain.ALL.associateWith { SessionStatus.None }
    }

    init {
        // 차량이 링크를 끊었는데(이유 있는 Disconnected) 아무도 close()하지 않으면 플랫폼 링크가 샌다 — 전송만 닫는다(멱등).
        // 의도한 종료는 reason == null이라 여기 걸리지 않으며, 세션 정리·캐시 저장은 disconnect()의 몫이다.
        scope.launch {
            connection.first { it is TransportState.Disconnected && it.reason != null }
            transport.close()
            resetSessions() // connection과 sessions가 어긋나지 않게
        }
        // 세션 사건이 오면 그 도메인의 표시를 실제 SessionState에 맞춘다(설계 구체화 2·3).
        // 사건은 신호일 뿐이고 원천은 session.isReady(domain)이다 — 사건이 유실돼도 다음 사건이나 NoSession 결과가 다시 맞춘다.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.sessionEvents.collect { event ->
                val domain =
                    when (event) {
                        is SessionEvent.StaleCache -> event.domain
                        is SessionEvent.Updated -> event.domain
                    }
                VehicleDomain.of(domain)?.let(::reconcile)
            }
        }
    }

    /** [domain]의 표시를 실제 세션에 맞춘다. 핸드셰이크 중이거나 disconnect 뒤에는 건드리지 않는다. */
    private fun reconcile(domain: VehicleDomain) {
        if (closed.value) return
        val ready = session.isReady(domain.wire)
        states.update { current ->
            if (closed.value) return@update current // disconnect와 겹쳐도 Ready를 되쓰지 않는다
            when (current[domain]) {
                SessionStatus.Handshaking -> current
                is SessionStatus.Ready -> if (ready) current else current + (domain to SessionStatus.None)
                else -> if (ready) current + (domain to SessionStatus.Ready(fromCache = false)) else current
            }
        }
    }

    /** 명령이 `NoSession`으로 끝나면 표시를 다시 맞춘다(사건 유실 대비). */
    private fun <T> VehicleResult<T>.reconciling(domain: VehicleDomain): VehicleResult<T> =
        also { if (it is VehicleResult.Failure && it.error == VehicleError.NoSession) reconcile(domain) }

    override suspend fun startSession(
        domains: Set<VehicleDomain>,
        timeout: Duration?,
    ): VehicleResult<Unit> {
        states.update { current ->
            current.mapValues { (d, s) -> if (d in domains && s !is SessionStatus.Ready) SessionStatus.Handshaking else s }
        }
        var success = false
        try {
            val result = session.startSession(domains.map { it.wire }.toSet(), timeout ?: config.handshakeTimeout)
            success = result is VehicleResult.Success
            return result
        } finally {
            // 취소·예외·실패는 None으로 되돌린다(Ready는 유지). disconnect와 겹쳤으면(closed) 전부 None — 같은 update 안에서 읽는다.
            states.update { current ->
                current.mapValues { (d, s) ->
                    when {
                        closed.value -> SessionStatus.None
                        d !in domains || s is SessionStatus.Ready -> s
                        success -> SessionStatus.Ready(fromCache = false)
                        else -> SessionStatus.None
                    }
                }
            }
        }
    }

    override suspend fun disconnect() {
        closed.value = true // 상태를 지우기 전에 — 진행 중인 startSession이 Ready를 되쓰지 못하게
        try {
            session.disconnect()
        } finally {
            resetSessions()
            scope.cancel()
            withContext(NonCancellable) { onDisconnected(this@DefaultVehicle) } // TeslaBle.close()가 다시 끊지 않게 목록에서 뺀다
        }
    }

    override suspend fun vehicleStatus(timeout: Duration?): VehicleResult<VehicleStatus> =
        session.info.vehicleStatus(timeout ?: config.commandTimeout)

    override suspend fun getState(
        category: StateCategory,
        timeout: Duration?,
    ): VehicleResult<VehicleData> =
        session.infotainment.getState(category, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun subscribeDriveState(
        durationSeconds: Int,
        maxUpdateRateMs: Int,
        timeout: Duration?,
    ): VehicleResult<String> {
        ensurePushPipeline()
        val formats = session.piiCodec.candidateFormats()
        var lastResult: VehicleResult<Response>? = null
        for ((index, format) in formats.withIndex()) {
            session.piiCodec.noteFormatAttempted(format)
            val result = sendDriveSubscriptionWithRateFallback(durationSeconds, maxUpdateRateMs, format, timeout)
            lastResult = result
            when (result) {
                is VehicleResult.Success -> {
                    return VehicleResult.Success(handleAcceptedSubscription(format, result.value))
                }

                is VehicleResult.Failure -> {
                    if (result.error is VehicleError.InfotainmentRejected && index < formats.lastIndex) continue
                    return result
                }

                is VehicleResult.Uncertain -> {
                    return result
                }
            }
        }
        return when (val final = lastResult) {
            is VehicleResult.Failure -> final
            is VehicleResult.Uncertain -> final
            else -> VehicleResult.Success("OK")
        }
    }

    override suspend fun cancelDriveSubscription(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.cancelDriveSubscription(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    private suspend fun sendDriveSubscriptionWithRateFallback(
        durationSeconds: Int,
        maxUpdateRateMs: Int,
        format: dev.mirolab.teslable.application.infotainment.PiiKeyFormat,
        timeout: Duration?,
    ): VehicleResult<Response> {
        val preferredRate = acceptedDriveRateMs?.coerceAtLeast(maxUpdateRateMs) ?: maxUpdateRateMs
        val first = sendDriveSubscription(durationSeconds, preferredRate, format, timeout)
        if (first is VehicleResult.Success) {
            acceptedDriveRateMs = preferredRate
            return first
        }
        if (first is VehicleResult.Failure &&
            first.error is VehicleError.InfotainmentRejected &&
            preferredRate < SAFE_FALLBACK_RATE_MS
        ) {
            val fallback = sendDriveSubscription(durationSeconds, SAFE_FALLBACK_RATE_MS, format, timeout)
            if (fallback is VehicleResult.Success) {
                acceptedDriveRateMs = SAFE_FALLBACK_RATE_MS
            }
            return fallback
        }
        return first
    }

    private suspend fun sendDriveSubscription(
        durationSeconds: Int,
        maxUpdateRateMs: Int,
        format: dev.mirolab.teslable.application.infotainment.PiiKeyFormat,
        timeout: Duration?,
    ): VehicleResult<Response> =
        session.infotainment
            .subscribeDriveState(
                durationSeconds = durationSeconds,
                maxUpdateRateMs = maxUpdateRateMs,
                subscriberPublicKey = session.piiCodec.encodeSubscriberPublicKey(format),
                includeDashboardStates = false,
                timeout = timeout ?: config.commandTimeout,
            ).reconciling(VehicleDomain.INFOTAINMENT)

    private suspend fun handleAcceptedSubscription(
        format: dev.mirolab.teslable.application.infotainment.PiiKeyFormat,
        response: Response,
    ): String {
        val resolved = session.piiCodec.processResponse(response, session.infotainmentVehiclePublicKey())
        session.piiCodec.noteFormatAccepted(format)
        resolved?.let { resolvedPushes.tryEmit(it.data) }
        return buildList {
            add("piiFmt=$format")
            response.actionStatus?.result?.let { add("status=$it") }
            response.actionStatus
                ?.result_reason
                ?.plain_text
                ?.takeIf { it.isNotEmpty() }
                ?.let { add("reasonLen=${it.length}") }
            if (response.vehicleDataSubscriptionResponse != null) add("subResp=ok")
            if (response.vehicleData != null) add("hasVehicleData=true")
        }.joinToString(" ")
    }

    private fun maybeScheduleDecryptionErrorAck(resolved: ResolvedVehiclePush) {
        if (closed.value || ackInFlight || errorAckCount >= MAX_ERROR_ACKS_PER_CONNECTION) return
        val prev = lastErrorAckMark
        if (prev != null && prev.elapsedNow() < ERROR_ACK_MIN_INTERVAL) return

        lastErrorAckMark = TimeSource.Monotonic.markNow()
        errorAckCount++
        ackInFlight = true
        scope.launch {
            try {
                session.infotainment.ackVehicleData(
                    driveTimestamp = resolved.data.drive_state?.timestamp,
                    decryptionErrorFields = resolved.failedFieldNumbers,
                    timeout = ACK_TIMEOUT_MS.milliseconds,
                )
            } catch (_: Throwable) {
                // ACK 전송 실패는 스트림 소비에 영향을 주지 않는다
            } finally {
                ackInFlight = false
            }
        }
    }

    override suspend fun keySummary(timeout: Duration?): VehicleResult<WhitelistSummary> =
        session.info.keySummary(timeout ?: config.commandTimeout)

    override suspend fun listKeys(timeout: Duration?): VehicleResult<List<WhitelistEntry>> =
        session.info.listKeys(timeout ?: config.commandTimeout)

    override suspend fun sessionInfo(
        publicKey: PublicKeyBytes,
        domain: VehicleDomain,
        timeout: Duration?,
    ): VehicleResult<SessionInfoSummary> = session.keys.sessionInfo(publicKey, domain.wire, timeout ?: config.commandTimeout)

    override fun addKeyRequest(
        publicKey: PublicKeyBytes,
        role: KeyRole,
        formFactor: KeyFormFactor,
        timeout: Duration?,
    ): Flow<PairingEvent> = session.pairing.addKeyRequest(publicKey, role, formFactor, timeout ?: config.pairingTimeout)

    override suspend fun addKey(
        publicKey: PublicKeyBytes,
        role: KeyRole,
        formFactor: KeyFormFactor,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.keys.addKey(publicKey, role, formFactor, timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun removeKey(
        publicKey: PublicKeyBytes,
        timeout: Duration?,
    ): VehicleResult<Unit> = session.keys.removeKey(publicKey, timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun lock(timeout: Duration?): VehicleResult<Unit> =
        session.control.lock(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun unlock(timeout: Duration?): VehicleResult<Unit> =
        session.control.unlock(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun wakeUp(timeout: Duration?): VehicleResult<Unit> =
        session.control.wakeUp(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun remoteDrive(timeout: Duration?): VehicleResult<Unit> =
        session.control.remoteDrive(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun autoSecureVehicle(timeout: Duration?): VehicleResult<Unit> =
        session.control.autoSecureVehicle(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun openTrunk(timeout: Duration?): VehicleResult<Unit> =
        session.control.openTrunk(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun actuateTrunk(timeout: Duration?): VehicleResult<Unit> =
        session.control.actuateTrunk(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun closeTrunk(timeout: Duration?): VehicleResult<Unit> =
        session.control.closeTrunk(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun openFrunk(timeout: Duration?): VehicleResult<Unit> =
        session.control.openFrunk(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun openTonneau(timeout: Duration?): VehicleResult<Unit> =
        session.control.openTonneau(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun closeTonneau(timeout: Duration?): VehicleResult<Unit> =
        session.control.closeTonneau(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun stopTonneau(timeout: Duration?): VehicleResult<Unit> =
        session.control.stopTonneau(timeout ?: config.commandTimeout).reconciling(VehicleDomain.VCSEC)

    override suspend fun climateOn(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.climateOn(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun climateOff(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.climateOff(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setSeatHeater(
        levels: Map<SeatPosition, SeatClimateLevel>,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.setSeatHeater(levels, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setClimateTemp(
        driverCelsius: Float,
        passengerCelsius: Float,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment
            .setClimateTemp(driverCelsius, passengerCelsius, timeout ?: config.commandTimeout)
            .reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setSeatCooler(
        level: SeatClimateLevel,
        seat: SeatPosition,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.setSeatCooler(level, seat, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setSteeringWheelHeater(
        enabled: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.setSteeringWheelHeater(enabled, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun autoSeatAndClimate(
        seats: List<SeatPosition>,
        enabled: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.autoSeatAndClimate(seats, enabled, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setPreconditioningMax(
        enabled: Boolean,
        manualOverride: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment
            .setPreconditioningMax(enabled, manualOverride, timeout ?: config.commandTimeout)
            .reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setClimateKeeperMode(
        mode: ClimateKeeperMode,
        manualOverride: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment
            .setClimateKeeperMode(mode, manualOverride, timeout ?: config.commandTimeout)
            .reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setBioweaponDefenseMode(
        enabled: Boolean,
        manualOverride: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment
            .setBioweaponDefenseMode(enabled, manualOverride, timeout ?: config.commandTimeout)
            .reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setCabinOverheatProtection(
        enabled: Boolean,
        fanOnly: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment
            .setCabinOverheatProtection(enabled, fanOnly, timeout ?: config.commandTimeout)
            .reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setCabinOverheatProtectionTemperature(
        temperature: CabinOverheatProtectionTemperature,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment
            .setCabinOverheatProtectionTemperature(temperature, timeout ?: config.commandTimeout)
            .reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun chargeStart(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.chargeStart(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun chargeStop(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.chargeStop(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setChargeLimit(
        percent: Int,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.setChargeLimit(percent, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setChargingAmps(
        amps: Int,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.setChargingAmps(amps, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun chargeStandardRange(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.chargeStandardRange(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun chargeMaxRange(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.chargeMaxRange(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun scheduleCharging(
        enabled: Boolean,
        minutesAfterMidnight: Int,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment
            .scheduleCharging(enabled, minutesAfterMidnight, timeout ?: config.commandTimeout)
            .reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun scheduleDeparture(
        departAtMinutes: Int,
        offPeakEndMinutes: Int,
        preconditioning: ChargingPolicy,
        offPeak: ChargingPolicy,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment
            .scheduleDeparture(departAtMinutes, offPeakEndMinutes, preconditioning, offPeak, timeout ?: config.commandTimeout)
            .reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun clearScheduledDeparture(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.clearScheduledDeparture(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setLowPowerMode(
        enabled: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.setLowPowerMode(enabled, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setKeepAccessoryPowerMode(
        enabled: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.setKeepAccessoryPowerMode(enabled, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun addChargeSchedule(
        schedule: ChargeSchedule,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.addChargeSchedule(schedule, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun removeChargeSchedule(
        id: Long,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.removeChargeSchedule(id, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun batchRemoveChargeSchedules(
        home: Boolean,
        work: Boolean,
        other: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment
            .batchRemoveChargeSchedules(home, work, other, timeout ?: config.commandTimeout)
            .reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun addPreconditionSchedule(
        schedule: PreconditionSchedule,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.addPreconditionSchedule(schedule, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun removePreconditionSchedule(
        id: Long,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.removePreconditionSchedule(id, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun batchRemovePreconditionSchedules(
        home: Boolean,
        work: Boolean,
        other: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment
            .batchRemovePreconditionSchedules(home, work, other, timeout ?: config.commandTimeout)
            .reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun openChargePort(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.openChargePort(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun closeChargePort(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.closeChargePort(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun ping(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.ping(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun ventWindows(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.ventWindows(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun closeWindows(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.closeWindows(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setSunroof(
        level: Int,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.setSunroof(level, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun honkHorn(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.honkHorn(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun flashLights(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.flashLights(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setSentryMode(
        enabled: Boolean,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.setSentryMode(enabled, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun enableValetMode(
        pin: String,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.enableValetMode(pin, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun disableValetMode(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.disableValetMode(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun resetValetPin(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.resetValetPin(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun volumeUp(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.volumeUp(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun volumeDown(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.volumeDown(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun setVolume(
        volume: Float,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.setVolume(volume, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun mediaNextTrack(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.mediaNextTrack(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun mediaPreviousTrack(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.mediaPreviousTrack(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun mediaNextFavorite(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.mediaNextFavorite(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun mediaPreviousFavorite(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.mediaPreviousFavorite(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun toggleMediaPlayback(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.toggleMediaPlayback(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun scheduleSoftwareUpdate(
        delaySeconds: Int,
        timeout: Duration?,
    ): VehicleResult<Unit> =
        session.infotainment.scheduleSoftwareUpdate(delaySeconds, timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    override suspend fun cancelSoftwareUpdate(timeout: Duration?): VehicleResult<Unit> =
        session.infotainment.cancelSoftwareUpdate(timeout ?: config.commandTimeout).reconciling(VehicleDomain.INFOTAINMENT)

    private companion object {
        private const val RESOLVED_PUSH_BUFFER = 32
        private const val SAFE_FALLBACK_RATE_MS = 50
        private const val ACK_TIMEOUT_MS = 1_500
        private const val MAX_ERROR_ACKS_PER_CONNECTION = 2
        private val ERROR_ACK_MIN_INTERVAL = 15.seconds
    }
}
