package dev.mirolab.teslable.application.dispatcher

import com.tesla.generated.universalmessage.Domain
import com.tesla.generated.universalmessage.RoutableMessage
import dev.mirolab.teslable.InternalTeslableApi
import dev.mirolab.teslable.model.VehicleResult
import dev.mirolab.teslable.port.AuthMethod
import dev.mirolab.teslable.protocol.RequestHash
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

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
            val subPending = assertIs<VehicleResult.Success<PendingRequest>>(h.dispatcher.send(testCommand(infotainment, "sub"), AuthMethod.GCM)).value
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
                val other = assertIs<VehicleResult.Success<PendingRequest>>(h.dispatcher.send(testCommand(infotainment, "poll-$i"), AuthMethod.GCM)).value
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
}
