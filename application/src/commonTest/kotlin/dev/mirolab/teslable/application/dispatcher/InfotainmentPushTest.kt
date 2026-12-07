package dev.mirolab.teslable.application.dispatcher

import com.tesla.generated.carserver.server.EncryptedData
import com.tesla.generated.carserver.server.PiiKeyResponse
import com.tesla.generated.carserver.server.Response
import com.tesla.generated.carserver.server.VehicleDataSubscriptionResponse
import com.tesla.generated.carserver.vehicle.DriveState
import com.tesla.generated.carserver.vehicle.VehicleData
import com.tesla.generated.universalmessage.Domain
import com.tesla.generated.universalmessage.RoutableMessage
import dev.mirolab.teslable.InternalTeslableApi
import dev.mirolab.teslable.application.infotainment.PiiKeyFormat
import dev.mirolab.teslable.application.infotainment.PiiSubscriptionCodec
import dev.mirolab.teslable.model.VehicleResult
import dev.mirolab.teslable.port.AuthMethod
import dev.mirolab.teslable.protocol.RequestHash
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `VehicleDataSubscription` 이후 닫힌 요청의 `requestHash`로 비요청 GCM 푸시를 복호화해 `infotainmentPushes`로 내보낸다. */
@OptIn(InternalTeslableApi::class, ExperimentalCoroutinesApi::class)
class InfotainmentPushTest {
    private val infotainment = Domain.DOMAIN_INFOTAINMENT

    @Test
    fun encryptedInfotainmentPushDecryptsUsingCachedRequestHashAndSurvivesConcurrentRequests() =
        runTest {
            val h = dispatcherHarness()
            h.manualHandshake(infotainment)

            val pushes = mutableListOf<RoutableMessage>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                h.dispatcher.infotainmentPushes.collect { pushes += it }
            }

            // 1. 구독 요청 전송 후 초기 ACK 수신 및 핸들러 종료(실차에서 subscribeDriveState ACK 완료 상태)
            val subPending =
                assertIs<VehicleResult.Success<PendingRequest>>(
                    h.dispatcher.send(testCommand(infotainment, "sub"), AuthMethod.GCM),
                ).value
            val subRequest = RoutableMessage.ADAPTER.decode(h.transport.sent.last())
            val subHash = checkNotNull(RequestHash.of(subRequest))
            subPending.use { it.receive() }

            val verifier = h.fake.verifier(infotainment)

            // 2. 첫 번째 비요청 암호화 푸시 수신 → 원 구독의 requestHash로 복호화 성공
            val firstPayload = "drive-frame-1".encodeToByteArray()
            val firstPush = verifier.encryptResponse(replyTo(subRequest, firstPayload), subHash, counter = 1u)
            h.transport.deliver(encode(firstPush))
            runCurrent()
            assertEquals(1, pushes.size)
            assertContentEquals(firstPayload, pushes[0].protobuf_message_as_bytes?.toByteArray())

            // 3. 다른 Infotainment 요청이 70번(> RECENT_HASH_LIMIT=64) 오가더라도, 중간에 푸시가 계속 들어오면 LRU 갱신으로 살아남는다
            var pushCounter = 2u
            for (i in 1..70) {
                val other =
                    assertIs<VehicleResult.Success<PendingRequest>>(
                        h.dispatcher.send(testCommand(infotainment, "poll-$i"), AuthMethod.GCM),
                    ).value
                other.use { it.receive() }
                if (i % 20 == 0) {
                    val payload = "drive-frame-$pushCounter".encodeToByteArray()
                    val push = verifier.encryptResponse(replyTo(subRequest, payload), subHash, counter = pushCounter++)
                    h.transport.deliver(encode(push))
                    runCurrent()
                }
            }

            val finalPayload = "drive-frame-final".encodeToByteArray()
            val finalPush = verifier.encryptResponse(replyTo(subRequest, finalPayload), subHash, counter = pushCounter)
            h.transport.deliver(encode(finalPush))
            runCurrent()

            assertEquals(5, pushes.size)
            assertContentEquals(finalPayload, pushes.last().protobuf_message_as_bytes?.toByteArray())
        }

    @Test
    fun pushFrameWithEmptyRequestUuidFallsBackToRecentRequestHash() =
        runTest {
            val h = dispatcherHarness()
            h.manualHandshake(infotainment)

            val pushes = mutableListOf<RoutableMessage>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                h.dispatcher.infotainmentPushes.collect { pushes += it }
            }

            val subPending =
                assertIs<VehicleResult.Success<PendingRequest>>(
                    h.dispatcher.send(testCommand(infotainment, "sub"), AuthMethod.GCM),
                ).value
            val subRequest = RoutableMessage.ADAPTER.decode(h.transport.sent.last())
            val subHash = checkNotNull(RequestHash.of(subRequest))
            subPending.use { it.receive() }

            val payload = "empty-uuid-push".encodeToByteArray()
            val pushWithoutUuid =
                h.fake
                    .verifier(infotainment)
                    .encryptResponse(replyTo(subRequest, payload).copy(request_uuid = ByteString.EMPTY), subHash, counter = 1u)
            h.transport.deliver(encode(pushWithoutUuid))
            runCurrent()

            assertEquals(1, pushes.size)
            assertContentEquals(payload, pushes.single().protobuf_message_as_bytes?.toByteArray())
        }

    @Test
    fun piiCodecUnwrapsEciesPiiKeyAndDecryptsEncryptedDriveState() =
        runTest {
            val h = dispatcherHarness()
            h.manualHandshake(infotainment)

            val localKey = checkNotNull(h.dispatcher.localKey)
            val crypto = h.dispatcher.cryptoPrimitives
            val vehiclePub = checkNotNull(h.dispatcher.vehiclePublicKey(infotainment))
            val codec = PiiSubscriptionCodec(localKey, crypto)

            val pemKey = checkNotNull(codec.encodeSubscriberPublicKey(PiiKeyFormat.PEM_SPKI))
            assertTrue(pemKey.startsWith("-----BEGIN PUBLIC KEY-----\n"))
            assertTrue(pemKey.endsWith("-----END PUBLIC KEY-----\n"))

            // 1. 키 수신 전 암호화된 drive_state(field 5)가 먼저 도착하면 failedFieldNumbers=[5]로 보고되어 ACK 재요청을 유도한다
            val symPiiKey = ByteArray(16) { (it + 7).toByte() }
            val drivePlain = DriveState(speed = 39, speed_float = 38.8f, power = 42).encode()
            val fieldNonce = ByteArray(12) { (it + 1).toByte() }
            val fieldOut = crypto.aesGcmEncrypt(symPiiKey, fieldNonce, drivePlain, ByteArray(0))
            val encryptedEntry =
                EncryptedData(
                    field_number = PiiSubscriptionCodec.FIELD_DRIVE_STATE,
                    ciphertext = (fieldNonce + fieldOut.ciphertext).toByteString(),
                    tag = fieldOut.tag.toByteString(),
                ).encode().toByteString()
            val lockedResp = Response(vehicleData = VehicleData(encrypted_data = listOf(encryptedEntry)))

            val beforeKey = checkNotNull(codec.processResponse(lockedResp, vehiclePub))
            assertEquals(listOf(PiiSubscriptionCodec.FIELD_DRIVE_STATE), beforeKey.failedFieldNumbers)

            // 2. 차량이 PiiKeyResponse(ECDH sharedX 기반 KEK로 감싼 대칭 PII 키)를 보내면 언래핑 후 즉시 DriveState가 복원된다
            val sharedX = localKey.sharedX(vehiclePub)
            val kek = crypto.sha256(sharedX)
            val wrapNonce = ByteArray(12) { (0x20 + it).toByte() }
            val wrapOut = crypto.aesGcmEncrypt(kek, wrapNonce, symPiiKey, ByteArray(0))
            val piiEnvelope = (vehiclePub.toByteArray() + wrapNonce + wrapOut.ciphertext + wrapOut.tag).toByteString()
            val subAck =
                Response(
                    vehicleDataSubscriptionResponse =
                        VehicleDataSubscriptionResponse(
                            unknown = "sub-1",
                            pii_key_response = PiiKeyResponse(encrypted_pii_key = piiEnvelope),
                        ),
                )
            codec.processResponse(subAck, vehiclePub)

            val afterKey = checkNotNull(codec.processResponse(lockedResp, vehiclePub))
            assertEquals(emptyList(), afterKey.failedFieldNumbers)
            assertEquals(listOf(PiiSubscriptionCodec.FIELD_DRIVE_STATE), afterKey.decryptedFieldNumbers)
            val restoredDrive = assertNotNull(afterKey.data.drive_state)
            assertEquals(39, restoredDrive.speed)
            assertEquals(38.8f, restoredDrive.speed_float)
            assertEquals(42, restoredDrive.power)
        }

    @Test
    fun piiCodecStartsWithNoneAndUpgradesFormatsWithoutInfiniteLoopAndReadsUnknownFieldNonce() =
        runTest {
            val h = dispatcherHarness()
            h.manualHandshake(infotainment)

            val localKey = checkNotNull(h.dispatcher.localKey)
            val crypto = h.dispatcher.cryptoPrimitives
            val vehiclePub = checkNotNull(h.dispatcher.vehiclePublicKey(infotainment))
            val codec = PiiSubscriptionCodec(localKey, crypto)

            // 1. 첫 구독은 실차 검증된 NONE으로 시작하며 아직 업그레이드 요청이 없다
            assertEquals(listOf(PiiKeyFormat.NONE), codec.candidateFormats())
            assertEquals(false, codec.shouldUpgradeForPiiKey())

            // 2. EncryptedData의 unknownFields(예: tag 4 = 0x22 0x0c <12B IV>)에 IV가 실린 암호화 프레임이 도착하면 업그레이드 플래그가 켜진다
            val symKey = crypto.sha256(localKey.sharedX(vehiclePub)).copyOf(16)
            val iv = ByteArray(12) { (0x50 + it).toByte() }
            val driveBytes = DriveState(speed = 55, speed_float = 54.6f).encode()
            val gcmOut = crypto.aesGcmEncrypt(symKey, iv, driveBytes, ByteArray(0))
            val unknownTag4Iv = (byteArrayOf(0x22, 0x0c) + iv).toByteString()
            val encWithUnknownIv =
                EncryptedData(
                    field_number = PiiSubscriptionCodec.FIELD_DRIVE_STATE,
                    ciphertext = gcmOut.ciphertext.toByteString(),
                    tag = gcmOut.tag.toByteString(),
                    unknownFields = unknownTag4Iv,
                ).encode().toByteString()

            // 정적 ECDH 후보(vehiclePub)로 unknownFields 안의 12B IV를 찾아 바로 복호화 성공하는지 확인
            val resolvedStatic =
                checkNotNull(
                    codec.processResponse(
                        Response(vehicleData = VehicleData(encrypted_data = listOf(encWithUnknownIv))),
                        vehiclePub,
                    ),
                )
            assertEquals(55, assertNotNull(resolvedStatic.data.drive_state).speed)

            // 3. 정적 키로도 풀리지 않는 프레임이 오면 4개 형식을 한 번씩만 시도하고 더 이상 무한 루프를 돌지 않는다
            val badEnc =
                EncryptedData(
                    field_number = PiiSubscriptionCodec.FIELD_DRIVE_STATE,
                    ciphertext = ByteArray(32).toByteString(),
                    tag = ByteArray(16).toByteString(),
                ).encode().toByteString()
            codec.processResponse(
                Response(vehicleData = VehicleData(encrypted_data = listOf(badEnc))),
                vehiclePublicKey = null,
            )
            assertTrue(codec.shouldUpgradeForPiiKey())

            val expectedOrder = listOf(PiiKeyFormat.PEM_SPKI, PiiKeyFormat.BASE64_SPKI, PiiKeyFormat.BASE64_RAW, PiiKeyFormat.HEX_RAW)
            for (expected in expectedOrder) {
                assertEquals(expected, codec.candidateFormats().first())
                codec.noteFormatAttempted(expected)
            }
            assertEquals(false, codec.shouldUpgradeForPiiKey())
            assertEquals(listOf(PiiKeyFormat.NONE), codec.candidateFormats())
        }

    @Test
    fun asyncPiiKeyResponseLocksAcceptedFormatForRenewalAndUnwrapsX963AndTinkEnvelopes() =
        runTest {
            val h = dispatcherHarness()
            h.manualHandshake(infotainment)

            val localKey = checkNotNull(h.dispatcher.localKey)
            val crypto = h.dispatcher.cryptoPrimitives
            val vehiclePub = checkNotNull(h.dispatcher.vehiclePublicKey(infotainment))
            val codec = PiiSubscriptionCodec(localKey, crypto)

            // 1. 암호화 프레임이 먼저 도착해 업그레이드 협상이 시작됨
            val symPiiKey = ByteArray(16) { (0x31 + it).toByte() }
            val drivePlain = DriveState(speed = 62, speed_float = 62.4f, power = 110).encode()
            val fieldIv = ByteArray(12) { (0x11 + it).toByte() }
            val fieldOut = crypto.aesGcmEncrypt(symPiiKey, fieldIv, drivePlain, ByteArray(0))
            val encryptedEntry =
                EncryptedData(
                    field_number = PiiSubscriptionCodec.FIELD_DRIVE_STATE,
                    ciphertext = (fieldIv + fieldOut.ciphertext).toByteString(),
                    tag = fieldOut.tag.toByteString(),
                ).encode().toByteString()
            val encryptedPush = Response(vehicleData = VehicleData(encrypted_data = listOf(encryptedEntry)))

            val initial = checkNotNull(codec.processResponse(encryptedPush, vehiclePublicKey = null))
            assertEquals(listOf(PiiSubscriptionCodec.FIELD_DRIVE_STATE), initial.failedFieldNumbers)
            assertEquals(PiiKeyFormat.PEM_SPKI, codec.candidateFormats().first())

            // 2. 실차처럼 subscribeDriveState 동기 응답(2B ActionStatus=OK) 시점에는 아직 PII 키가 없지만 PEM_SPKI 수락을 기록
            codec.noteFormatAttempted(PiiKeyFormat.PEM_SPKI)
            codec.noteFormatAccepted(PiiKeyFormat.PEM_SPKI)

            // 3. 80ms 뒤 비동기 푸시로 Apple Security.framework X9.63 SHA-256 ECIES(와이어 IV 없음: 65B pub || 16B ct || 16B tag) 도착
            val sharedX = localKey.sharedX(vehiclePub)
            val x963Block = crypto.sha256(sharedX + byteArrayOf(0, 0, 0, 1))
            val x963Key16 = x963Block.copyOf(16)
            val x963Iv12 = x963Block.copyOfRange(16, 28)
            val x963Wrap = crypto.aesGcmEncrypt(x963Key16, x963Iv12, symPiiKey, ByteArray(0))
            val x963Envelope = (vehiclePub.toByteArray() + x963Wrap.ciphertext + x963Wrap.tag).toByteString()

            codec.processResponse(
                Response(
                    vehicleDataSubscriptionResponse =
                        VehicleDataSubscriptionResponse(
                            unknown = "async-sub",
                            pii_key_response = PiiKeyResponse(encrypted_pii_key = x963Envelope),
                        ),
                ),
                vehiclePub,
            )

            // 비동기 키 언래핑 직후 PEM_SPKI가 고정되어 45s/90s 갱신 시에도 BASE64_SPKI로 밀리지 않고 PEM_SPKI를 유지한다
            assertEquals(false, codec.shouldUpgradeForPiiKey())
            assertEquals(listOf(PiiKeyFormat.PEM_SPKI, PiiKeyFormat.NONE), codec.candidateFormats())

            val decrypted = checkNotNull(codec.processResponse(encryptedPush, vehiclePub))
            assertEquals(62.4f, assertNotNull(decrypted.data.drive_state).speed_float)

            // 4. Google Tink 5바이트 프리픽스(0x01 + 4B keyId + 65B pub + 12B iv + 16B ct + 16B tag)도 정상 언래핑되는지 검증
            val tinkCodec = PiiSubscriptionCodec(localKey, crypto)
            val peerBytes = vehiclePub.toByteArray()
            val tinkPrk = crypto.hmacSha256(ByteArray(32), peerBytes + sharedX)
            val tinkKek = crypto.hmacSha256(tinkPrk, byteArrayOf(1)).copyOf(16)
            val tinkIv = ByteArray(12) { (0x40 + it).toByte() }
            val tinkWrap = crypto.aesGcmEncrypt(tinkKek, tinkIv, symPiiKey, ByteArray(0))
            val tinkPrefix = byteArrayOf(0x01, 0x10, 0x20, 0x30, 0x40)
            val tinkEnvelope = (tinkPrefix + peerBytes + tinkIv + tinkWrap.ciphertext + tinkWrap.tag).toByteString()

            tinkCodec.processResponse(
                Response(piiKeyResponse = PiiKeyResponse(encrypted_pii_key = tinkEnvelope)),
                vehiclePub,
            )
            val tinkDecrypted = checkNotNull(tinkCodec.processResponse(encryptedPush, vehiclePub))
            assertEquals(110, assertNotNull(tinkDecrypted.data.drive_state).power)
        }
}
