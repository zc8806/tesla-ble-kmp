package dev.mirolab.teslable.application.infotainment

import com.squareup.wire.FieldEncoding
import com.squareup.wire.ProtoAdapter
import com.squareup.wire.ProtoReader
import com.tesla.generated.carserver.server.EncryptedData
import com.tesla.generated.carserver.server.PiiKeyResponse
import com.tesla.generated.carserver.server.Response
import com.tesla.generated.carserver.vehicle.ChargeState
import com.tesla.generated.carserver.vehicle.ClimateState
import com.tesla.generated.carserver.vehicle.ClosuresState
import com.tesla.generated.carserver.vehicle.DriveState
import com.tesla.generated.carserver.vehicle.MediaDetailState
import com.tesla.generated.carserver.vehicle.MediaState
import com.tesla.generated.carserver.vehicle.TirePressureState
import com.tesla.generated.carserver.vehicle.VehicleData
import dev.mirolab.teslable.InternalTeslableApi
import dev.mirolab.teslable.application.observe.ObservationLog
import dev.mirolab.teslable.model.PublicKeyBytes
import dev.mirolab.teslable.port.CryptoPrimitives
import dev.mirolab.teslable.port.EcdhPrivateKey
import dev.mirolab.teslable.port.LogLevel
import dev.mirolab.teslable.port.TeslaLogger
import dev.mirolab.teslable.protocol.SessionKeys
import dev.mirolab.teslable.protocol.decodeOrNull
import dev.mirolab.teslable.util.toHex
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** `VehicleDataSubscription.PiiKeyRequest.subscriber_public_key` 인코딩 후보 형식. */
public enum class PiiKeyFormat {
    /** X.509 SubjectPublicKeyInfo PEM (`-----BEGIN PUBLIC KEY-----`). */
    PEM_SPKI,

    /** X.509 SubjectPublicKeyInfo DER Base64(헤더 없음). */
    BASE64_SPKI,

    /** 65바이트 비압축 SEC1 공개키(`0x04 || X || Y`) Base64. */
    BASE64_RAW,

    /** 65바이트 비압축 SEC1 공개키 소문자 Hex(130자). */
    HEX_RAW,

    /** `PiiKeyRequest` 미포함(폴백). */
    NONE,
}

/**
 * `VehicleData.encrypted_data` 복호화 및 스키마 진단 결과.
 *
 * @property data 복호화된 섹션이 병합된 `VehicleData`.
 * @property decryptedFieldNumbers 복호화에 성공한 `VehicleDataFields` 번호 목록.
 * @property failedFieldNumbers 복호화하지 못해 `VehicleDataAck.decryption_error_field`로 재요청할 번호 목록.
 */
public class ResolvedVehiclePush(
    public val data: VehicleData,
    public val decryptedFieldNumbers: List<Int>,
    public val failedFieldNumbers: List<Int>,
)

/**
 * `VehicleDataSubscription` 푸시의 PII 키 협상(`PiiKeyRequest`/`PiiKeyResponse`/`wrapped_key`)과
 * `VehicleData.encrypted_data`(`EncryptedData`) 복호화 및 구조 관찰 로그(`[push:schema]`)를 담당한다.
 *
 * 모든 관찰 로그는 필드 존재 여부·태그 번호·바이트 길이만 기록하며 위치·속도·목적지·키 바이트는 절대 남기지 않는다(FR-112).
 */
@OptIn(InternalTeslableApi::class, ExperimentalEncodingApi::class)
@Suppress("TooManyFunctions", "LargeClass")
public class PiiSubscriptionCodec(
    private val privateKey: EcdhPrivateKey?,
    private val crypto: CryptoPrimitives,
    private val logger: TeslaLogger = TeslaLogger.NoOp,
) {
    private val activePiiKeys = ArrayList<ByteArray>(MAX_CACHED_PII_KEYS)
    private var cachedStaticPeer: PublicKeyBytes? = null
    private var cachedStaticKeys: List<ByteArray> = emptyList()
    private val loggedSchemas = LinkedHashSet<String>()
    private val triedFormats = LinkedHashSet<PiiKeyFormat>()
    private var lastAcceptedFormat: PiiKeyFormat? = null
    private var lockedFormat: PiiKeyFormat? = null
    private var sawUndecryptedFields = false

    /**
     * 현재 구독 요청에 사용할 `PiiKeyFormat` 후보 순서.
     *
     * 첫 구독은 실차에서 푸시 수신이 검증된 [PiiKeyFormat.NONE]으로 안전하게 시작해 불필요한 요청 거부를 막고,
     * 실제로 복호화되지 않은 `encrypted_data`가 관찰된 뒤에만 아직 시도하지 않은 공개키 형식을 순서대로 시도한다.
     */
    public fun candidateFormats(): List<PiiKeyFormat> {
        if (privateKey == null) return listOf(PiiKeyFormat.NONE)
        lockedFormat?.let { return listOf(it, PiiKeyFormat.NONE).distinct() }
        if (!sawUndecryptedFields) return listOf(PiiKeyFormat.NONE)
        val untried = NEGOTIATION_ORDER.filter { it !in triedFormats }
        return if (untried.isEmpty()) {
            listOf(PiiKeyFormat.NONE)
        } else {
            untried + PiiKeyFormat.NONE
        }
    }

    /** 이번 구독 시도에 사용한 [format]을 기록한다. */
    public fun noteFormatAttempted(format: PiiKeyFormat) {
        if (format != PiiKeyFormat.NONE) {
            triedFormats += format
        }
    }

    /** 차량이 [format]을 수락했음을 기록하고, 대칭 PII 키가 이미 있거나 이후 비동기 푸시로 도착하면 해당 형식으로 고정한다. */
    public fun noteFormatAccepted(format: PiiKeyFormat) {
        if (format != PiiKeyFormat.NONE) {
            lastAcceptedFormat = format
            if (activePiiKeys.isNotEmpty()) {
                lockedFormat = format
            }
        }
    }

    /**
     * 암호화된 `encrypted_data`가 도착했지만 아직 PII 키가 없고, 시도해 볼 공개키 인코딩 형식이 남아 있는지 돌려준다.
     * 클라이언트는 이 값이 `true`일 때만 즉시 재구독해 다음 공개키 형식을 협상하며, 모든 형식을 다 시도한 뒤에는 `false`가 되어
     * 무한 재구독 루프에 빠지지 않는다.
     */
    public fun shouldUpgradeForPiiKey(): Boolean =
        privateKey != null &&
            lockedFormat == null &&
            activePiiKeys.isEmpty() &&
            sawUndecryptedFields &&
            NEGOTIATION_ORDER.any { it !in triedFormats }

    /** 로컬 P-256 공개키를 [format]에 맞는 `subscriber_public_key` 문자열로 인코딩한다. */
    public fun encodeSubscriberPublicKey(format: PiiKeyFormat): String? {
        val raw = privateKey?.publicKey?.toByteArray() ?: return null
        return when (format) {
            PiiKeyFormat.PEM_SPKI -> {
                val b64 = Base64.encode(P256_SPKI_PREFIX + raw)
                val lines = b64.chunked(PEM_LINE_LENGTH).joinToString("\n")
                "-----BEGIN PUBLIC KEY-----\n$lines\n-----END PUBLIC KEY-----\n"
            }

            PiiKeyFormat.BASE64_SPKI -> {
                Base64.encode(P256_SPKI_PREFIX + raw)
            }

            PiiKeyFormat.BASE64_RAW -> {
                Base64.encode(raw)
            }

            PiiKeyFormat.HEX_RAW -> {
                raw.toHex()
            }

            PiiKeyFormat.NONE -> {
                null
            }
        }
    }

    /** 구독 응답 또는 푸시 `Response`에서 PII 키와 `VehicleData`를 처리하고 필요 시 스키마 관찰 줄을 남긴다. */
    public suspend fun processResponse(
        response: Response,
        vehiclePublicKey: PublicKeyBytes?,
    ): ResolvedVehiclePush? {
        response.vehicleDataSubscriptionResponse?.let { subResp ->
            observeOnce("subResp:unknownLen=${subResp.unknown.length}:hasPii=${subResp.pii_key_response != null}") {
                "[push:sub-resp] idLen=${subResp.unknown.length} hasPiiResp=${subResp.pii_key_response != null}"
            }
            subResp.pii_key_response?.let { ingestPiiKeyResponse("subResp", it, vehiclePublicKey) }
        }
        response.piiKeyResponse?.let { ingestPiiKeyResponse("topResp", it, vehiclePublicKey) }

        val vd = response.vehicleData
        if (vd == null) {
            observeNonVehicleDataResponse(response)
            return null
        }
        return resolveVehicleData(vd, vehiclePublicKey)
    }

    private fun observeNonVehicleDataResponse(response: Response) {
        if (response.vehicleDataSubscriptionResponse != null || response.actionStatus != null) return
        val kind =
            buildList {
                response.streamMessage?.let { add("stream(${it.data_.size}B)") }
                if (response.vitalsSubscriptionResponse != null) add("vitalsResp")
                if (response.ping != null) add("ping")
                if (response.unknownFields.size > 0) add("unknown(${wireTags(response.unknownFields)})")
            }.joinToString(",")
        observeOnce("nonVd:$kind") { "[push:schema] non-vehicleData=[$kind]" }
    }

    /** `VehicleData` 내부의 PII 키 엔벨로프와 `encrypted_data`를 복호화해 평문 필드로 병합한다. */
    public suspend fun resolveVehicleData(
        data: VehicleData,
        vehiclePublicKey: PublicKeyBytes?,
    ): ResolvedVehiclePush {
        ingestVehicleDataEnvelopes(data, vehiclePublicKey)
        if (data.encrypted_data.isEmpty()) {
            observeVehicleDataSchema(data, emptyList(), emptyList())
            return ResolvedVehiclePush(data, emptyList(), emptyList())
        }

        val wrappedBytes = data.wrapped_key.toByteArray()
        val candidateKeys = buildCandidateContentKeys(vehiclePublicKey)
        var resolved = data
        val decryptedFields = mutableListOf<Int>()
        val failedFields = mutableListOf<Int>()

        for (entryBytes in data.encrypted_data) {
            val enc = EncryptedData.ADAPTER.decodeOrNull(entryBytes.toByteArray()) ?: continue
            val fieldNo = enc.field_number
            val plain = decryptEncryptedField(enc, wrappedBytes, candidateKeys)
            val merged = if (plain != null) mergePlainField(resolved, fieldNo, plain) else null
            if (merged != null) {
                resolved = merged
                decryptedFields += fieldNo
            } else {
                failedFields += fieldNo
            }
        }

        if (failedFields.isNotEmpty()) {
            sawUndecryptedFields = true
        }
        observeVehicleDataSchema(resolved, decryptedFields, failedFields, rawEncrypted = data.encrypted_data)
        return ResolvedVehiclePush(resolved, decryptedFields, failedFields)
    }

    private suspend fun ingestVehicleDataEnvelopes(
        data: VehicleData,
        vehiclePublicKey: PublicKeyBytes?,
    ) {
        for (rawResp in data.pii_key_responses) {
            val bytes = rawResp.toByteArray()
            val parsed = PiiKeyResponse.ADAPTER.decodeOrNull(bytes)
            if (parsed != null && parsed.encrypted_pii_key.size > 0) {
                ingestPiiKeyResponse("vd.900", parsed, vehiclePublicKey)
            } else if (bytes.isNotEmpty()) {
                tryUnwrapEnvelope("vd.900.raw", bytes, vehiclePublicKey)
            }
        }
        val wrappedBytes = data.wrapped_key.toByteArray()
        if (wrappedBytes.isNotEmpty()) {
            tryUnwrapEnvelope("vd.901", wrappedBytes, vehiclePublicKey)
        }
    }

    private suspend fun ingestPiiKeyResponse(
        source: String,
        pii: PiiKeyResponse,
        vehiclePublicKey: PublicKeyBytes?,
    ) {
        val bytes = pii.encrypted_pii_key.toByteArray()
        if (bytes.isEmpty()) return
        tryUnwrapEnvelope(source, bytes, vehiclePublicKey)
    }

    private suspend fun tryUnwrapEnvelope(
        source: String,
        envelope: ByteArray,
        vehiclePublicKey: PublicKeyBytes?,
    ) {
        val headHex = envelope.take(HEAD_PREVIEW_BYTES).toByteArray().toHex()
        val unwrapped = unwrapSymmetricKey(envelope, vehiclePublicKey)
        if (unwrapped != null) {
            rememberPiiKey(unwrapped)
            observeOnce("pii-ok:$source:${envelope.size}:${unwrapped.size}") {
                "[push:pii-key] source=$source len=${envelope.size}B unwrapped=ok keyLen=${unwrapped.size}B"
            }
        } else {
            val nestedTags = wireTags(envelope.toByteString())
            observeOnce("pii-pending:$source:${envelope.size}:$headHex:$nestedTags") {
                "[push:pii-key] source=$source len=${envelope.size}B head=0x$headHex protoTags=$nestedTags unwrapped=false"
            }
        }
    }

    private suspend fun unwrapSymmetricKey(
        envelope: ByteArray,
        vehiclePublicKey: PublicKeyBytes?,
    ): ByteArray? {
        val key = privateKey ?: return null
        val peerSplits = extractPeerCandidates(envelope, vehiclePublicKey)
        for ((peer, rest) in peerSplits) {
            val sharedX = runCatching { key.sharedX(peer) }.getOrNull() ?: continue
            val peerBytes = peer.toByteArray()
            val keks = deriveCandidateKeys(sharedX, peerBytes, key.publicKey.toByteArray())
            tryDecryptKeyBlob(rest, keks)?.let { return it }
            tryDecryptX963KeyBlob(rest, deriveX963KeyIvPairs(sharedX, peerBytes))?.let { return it }
        }
        return null
    }

    private fun extractPeerCandidates(
        envelope: ByteArray,
        vehiclePublicKey: PublicKeyBytes?,
    ): List<Pair<PublicKeyBytes, ByteArray>> {
        val out = ArrayList<Pair<PublicKeyBytes, ByteArray>>(MAX_PEER_CANDIDATES)
        if (envelope.size > PublicKeyBytes.SIZE && envelope[0] == UNCOMPRESSED_POINT_PREFIX) {
            runCatching { PublicKeyBytes(envelope.copyOfRange(0, PublicKeyBytes.SIZE)) }.getOrNull()?.let { pub ->
                out += pub to envelope.copyOfRange(PublicKeyBytes.SIZE, envelope.size)
            }
        }
        if (envelope.size > TINK_PREFIX_BYTES + PublicKeyBytes.SIZE && envelope[TINK_PREFIX_BYTES] == UNCOMPRESSED_POINT_PREFIX) {
            val pubEnd = TINK_PREFIX_BYTES + PublicKeyBytes.SIZE
            runCatching { PublicKeyBytes(envelope.copyOfRange(TINK_PREFIX_BYTES, pubEnd)) }.getOrNull()?.let { pub ->
                out += pub to envelope.copyOfRange(pubEnd, envelope.size)
            }
        }
        val tailStart = envelope.size - PublicKeyBytes.SIZE
        if (tailStart > 0 && envelope[tailStart] == UNCOMPRESSED_POINT_PREFIX) {
            runCatching { PublicKeyBytes(envelope.copyOfRange(tailStart, envelope.size)) }.getOrNull()?.let { pub ->
                out += pub to envelope.copyOfRange(0, tailStart)
            }
        }
        extractProtoEmbeddedPeer(envelope)?.let { out += it }
        if (vehiclePublicKey != null) {
            out += vehiclePublicKey to envelope
        }
        return out
    }

    private fun extractProtoEmbeddedPeer(envelope: ByteArray): Pair<PublicKeyBytes, ByteArray>? {
        val chunks = readLengthDelimitedChunks(envelope)
        val pubChunk =
            chunks.firstOrNull { (_, bytes) ->
                bytes.size == PublicKeyBytes.SIZE && bytes[0] == UNCOMPRESSED_POINT_PREFIX
            } ?: return null
        val pub = runCatching { PublicKeyBytes(pubChunk.second) }.getOrNull() ?: return null
        val others = chunks.filter { it !== pubChunk }.map { it.second }
        if (others.isEmpty()) return null
        val combined = Buffer().apply { others.forEach(::write) }.readByteArray()
        return pub to combined
    }

    private fun tryDecryptKeyBlob(
        blob: ByteArray,
        keks: List<ByteArray>,
    ): ByteArray? {
        val slices = buildKeyBlobSlices(blob).filter { isValidSymKeySize(it.second.size) }
        for (kek in keks) {
            val hit = decryptFirstMatchingSlice(kek, slices)
            if (hit != null) return hit
        }
        return null
    }

    private fun tryDecryptX963KeyBlob(
        blob: ByteArray,
        keyIvPairs: List<Pair<ByteArray, ByteArray>>,
    ): ByteArray? {
        val ctLen = blob.size - GCM_TAG_BYTES
        if (!isValidSymKeySize(ctLen)) return null
        val ct = blob.copyOfRange(0, ctLen)
        val tag = blob.copyOfRange(ctLen, blob.size)
        for ((kek, iv) in keyIvPairs) {
            val plain = crypto.aesGcmDecrypt(kek, iv, ct, tag, EMPTY_BYTES)
            if (plain != null && isValidSymKeySize(plain.size)) return plain
        }
        return null
    }

    private fun decryptFirstMatchingSlice(
        kek: ByteArray,
        slices: List<Triple<ByteArray, ByteArray, ByteArray>>,
    ): ByteArray? {
        for ((nonce, ct, tag) in slices) {
            val plain = crypto.aesGcmDecrypt(kek, nonce, ct, tag, EMPTY_BYTES)
            if (plain != null && isValidSymKeySize(plain.size)) return plain
        }
        return null
    }

    private fun isValidSymKeySize(size: Int): Boolean = size == AES_128_KEY_BYTES || size == AES_256_KEY_BYTES

    private fun buildKeyBlobSlices(blob: ByteArray): List<Triple<ByteArray, ByteArray, ByteArray>> {
        val out = ArrayList<Triple<ByteArray, ByteArray, ByteArray>>(MAX_SLICE_CANDIDATES)
        if (blob.size >= GCM_NONCE_BYTES + AES_128_KEY_BYTES + GCM_TAG_BYTES) {
            val nonce = blob.copyOfRange(0, GCM_NONCE_BYTES)
            val ct = blob.copyOfRange(GCM_NONCE_BYTES, blob.size - GCM_TAG_BYTES)
            val tag = blob.copyOfRange(blob.size - GCM_TAG_BYTES, blob.size)
            out += Triple(nonce, ct, tag)
        }
        if (blob.size == AES_128_KEY_BYTES + GCM_TAG_BYTES || blob.size == AES_256_KEY_BYTES + GCM_TAG_BYTES) {
            val ct = blob.copyOfRange(0, blob.size - GCM_TAG_BYTES)
            val tag = blob.copyOfRange(blob.size - GCM_TAG_BYTES, blob.size)
            out += Triple(ZERO_NONCE, ct, tag)
        }
        out.addAll(extractProtoBlobSlices(blob))
        return out
    }

    private fun extractProtoBlobSlices(blob: ByteArray): List<Triple<ByteArray, ByteArray, ByteArray>> {
        val chunks = readLengthDelimitedChunks(blob).map { it.second }
        val nonce = chunks.firstOrNull { it.size == GCM_NONCE_BYTES } ?: return emptyList()
        val tags = chunks.filter { it.size == GCM_TAG_BYTES }
        val cts = chunks.filter { isValidSymKeySize(it.size) }
        return tags.flatMap { tag -> cts.filter { it !== tag }.map { ct -> Triple(nonce, ct, tag) } }
    }

    private suspend fun buildCandidateContentKeys(vehiclePublicKey: PublicKeyBytes?): List<ByteArray> {
        val result = ArrayList<ByteArray>(activePiiKeys.size + MAX_STATIC_DERIVED_KEYS)
        result.addAll(activePiiKeys)
        val key = privateKey
        if (key != null && vehiclePublicKey != null) {
            if (cachedStaticPeer != vehiclePublicKey) {
                val sharedX = runCatching { key.sharedX(vehiclePublicKey) }.getOrNull()
                cachedStaticPeer = vehiclePublicKey
                cachedStaticKeys =
                    if (sharedX != null) {
                        deriveCandidateKeys(sharedX, vehiclePublicKey.toByteArray(), key.publicKey.toByteArray())
                    } else {
                        emptyList()
                    }
            }
            result.addAll(cachedStaticKeys)
        }
        return result
    }

    private fun decryptEncryptedField(
        enc: EncryptedData,
        wrappedKeyBytes: ByteArray,
        candidateKeys: List<ByteArray>,
    ): ByteArray? {
        if (candidateKeys.isEmpty()) return null
        val unknownChunks = readLengthDelimitedChunks(enc.unknownFields.toByteArray()).map { it.second }
        val splits =
            buildFieldCipherSplits(
                ct = enc.ciphertext.toByteArray(),
                tag = enc.tag.toByteArray(),
                wrappedKey = wrappedKeyBytes,
                unknownChunks = unknownChunks,
            )
        if (splits.isEmpty()) return null
        val aads = buildFieldAads(enc.field_number)
        for (symKey in candidateKeys) {
            tryDecryptFieldWithKey(symKey, enc.field_number, splits, aads)?.let { return it }
        }
        return null
    }

    private fun tryDecryptFieldWithKey(
        symKey: ByteArray,
        fieldNumber: Int,
        splits: List<Triple<ByteArray, ByteArray, ByteArray>>,
        aads: List<ByteArray>,
    ): ByteArray? {
        for ((nonce, body, tag) in splits) {
            for (aad in aads) {
                val plain = crypto.aesGcmDecrypt(symKey, nonce, body, tag, aad)
                if (plain != null && isPlausibleProtoPayload(fieldNumber, plain)) return plain
            }
        }
        return null
    }

    private fun buildFieldCipherSplits(
        ct: ByteArray,
        tag: ByteArray,
        wrappedKey: ByteArray,
        unknownChunks: List<ByteArray> = emptyList(),
    ): List<Triple<ByteArray, ByteArray, ByteArray>> {
        val out = ArrayList<Triple<ByteArray, ByteArray, ByteArray>>(MAX_SLICE_CANDIDATES)
        if (tag.size == GCM_TAG_BYTES) {
            // 0) EncryptedData의 미공개 필드(예: tag 4)에 12바이트 IV/nonce가 별도로 실려 온 경우 최우선 시도
            for (iv in unknownChunks) {
                if (iv.size == GCM_NONCE_BYTES) {
                    out += Triple(iv, ct, tag)
                }
            }
            if (ct.size > GCM_NONCE_BYTES) {
                out += Triple(ct.copyOfRange(0, GCM_NONCE_BYTES), ct.copyOfRange(GCM_NONCE_BYTES, ct.size), tag)
                val split = ct.size - GCM_NONCE_BYTES
                out += Triple(ct.copyOfRange(split, ct.size), ct.copyOfRange(0, split), tag)
            }
            if (wrappedKey.size == GCM_NONCE_BYTES) {
                out += Triple(wrappedKey, ct, tag)
            }
            out += Triple(ZERO_NONCE, ct, tag)
        } else if (tag.isEmpty() && ct.size > GCM_NONCE_BYTES + GCM_TAG_BYTES) {
            val nonce = ct.copyOfRange(0, GCM_NONCE_BYTES)
            val body = ct.copyOfRange(GCM_NONCE_BYTES, ct.size - GCM_TAG_BYTES)
            val tailTag = ct.copyOfRange(ct.size - GCM_TAG_BYTES, ct.size)
            out += Triple(nonce, body, tailTag)
        }
        return out
    }

    private fun buildFieldAads(fieldNumber: Int): List<ByteArray> =
        listOf(
            EMPTY_BYTES,
            byteArrayOf(fieldNumber.toByte()),
            byteArrayOf(
                (fieldNumber ushr SHIFT_24).toByte(),
                (fieldNumber ushr SHIFT_16).toByte(),
                (fieldNumber ushr SHIFT_8).toByte(),
                fieldNumber.toByte(),
            ),
            byteArrayOf(
                fieldNumber.toByte(),
                (fieldNumber ushr SHIFT_8).toByte(),
                (fieldNumber ushr SHIFT_16).toByte(),
                (fieldNumber ushr SHIFT_24).toByte(),
            ),
        )

    private fun isPlausibleProtoPayload(
        fieldNumber: Int,
        plain: ByteArray,
    ): Boolean {
        val merger = FIELD_MERGERS[fieldNumber]
        return if (merger != null) {
            merger(EMPTY_VEHICLE_DATA, plain) != null
        } else {
            plain.isNotEmpty()
        }
    }

    private fun mergePlainField(
        current: VehicleData,
        fieldNumber: Int,
        plain: ByteArray,
    ): VehicleData? {
        val merger = FIELD_MERGERS[fieldNumber] ?: return null
        return merger(current, plain)
    }

    private fun deriveCandidateKeys(
        sharedX: ByteArray,
        peerPub: ByteArray,
        localPub: ByteArray,
    ): List<ByteArray> {
        val sha256Full = crypto.sha256(sharedX)
        val sha256Half = sha256Full.copyOf(AES_128_KEY_BYTES)
        val sha1Key = SessionKeys.deriveK(sharedX, crypto)
        val hkdfEmpty32 = hkdfSha256(ikm = sharedX, salt = EMPTY_BYTES, info = EMPTY_BYTES, length = AES_256_KEY_BYTES)
        val hkdfPii32 = hkdfSha256(ikm = sharedX, salt = EMPTY_BYTES, info = INFO_PII, length = AES_256_KEY_BYTES)
        val hkdfTranscript32 =
            hkdfSha256(
                ikm = sharedX,
                salt = peerPub + localPub,
                info = EMPTY_BYTES,
                length = AES_256_KEY_BYTES,
            )
        val hkdfTink32 =
            hkdfSha256(
                ikm = peerPub + sharedX,
                salt = EMPTY_BYTES,
                info = EMPTY_BYTES,
                length = AES_256_KEY_BYTES,
            )
        return listOf(
            sha256Full,
            sha256Half,
            sha1Key,
            hkdfEmpty32,
            hkdfEmpty32.copyOf(AES_128_KEY_BYTES),
            hkdfPii32,
            hkdfPii32.copyOf(AES_128_KEY_BYTES),
            hkdfTranscript32,
            hkdfTranscript32.copyOf(AES_128_KEY_BYTES),
            hkdfTink32,
            hkdfTink32.copyOf(AES_128_KEY_BYTES),
        )
    }

    private fun deriveX963KeyIvPairs(
        sharedX: ByteArray,
        peerPub: ByteArray,
    ): List<Pair<ByteArray, ByteArray>> {
        val out = ArrayList<Pair<ByteArray, ByteArray>>(MAX_X963_CANDIDATES)
        for (sharedInfo in listOf(EMPTY_BYTES, peerPub)) {
            val block1 = crypto.sha256(sharedX + X963_COUNTER_1 + sharedInfo)
            val block2 = crypto.sha256(sharedX + X963_COUNTER_2 + sharedInfo)
            out += block1.copyOf(AES_128_KEY_BYTES) to block1.copyOfRange(AES_128_KEY_BYTES, AES_128_KEY_BYTES + GCM_NONCE_BYTES)
            out += block1 to block2.copyOf(GCM_NONCE_BYTES)
        }
        return out
    }

    private fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray {
        val actualSalt = if (salt.isEmpty()) ByteArray(SHA256_BYTES) else salt
        val prk = crypto.hmacSha256(actualSalt, ikm)
        val t1 = crypto.hmacSha256(prk, info + byteArrayOf(1))
        return t1.copyOf(length.coerceAtMost(t1.size))
    }

    private fun rememberPiiKey(key: ByteArray) {
        if (lockedFormat == null && lastAcceptedFormat != null) {
            lockedFormat = lastAcceptedFormat
        }
        if (activePiiKeys.any { it.contentEquals(key) }) return
        activePiiKeys.add(0, key.copyOf())
        if (activePiiKeys.size > MAX_CACHED_PII_KEYS) {
            activePiiKeys.removeAt(activePiiKeys.lastIndex).fill(0)
        }
    }

    private fun observeVehicleDataSchema(
        vd: VehicleData,
        decrypted: List<Int>,
        failed: List<Int>,
        rawEncrypted: List<ByteString> = vd.encrypted_data,
    ) {
        val sections = presentSections(vd)
        val driveShape =
            vd.drive_state?.let { d ->
                "speed=${d.speed != null}/float=${d.speed_float != null}/shift=${d.shift_state != null}/" +
                    "power=${d.power != null}/ts=${d.timestamp != null}/unk=${wireTags(d.unknownFields)}"
            } ?: "null"
        val encKeyShape =
            rawEncrypted.map { raw ->
                val e = EncryptedData.ADAPTER.decodeOrNull(raw.toByteArray())
                if (e != null) {
                    "f${e.field_number}:nonEmpty=${e.ciphertext.size > 0}/tag=${e.tag.size}/unk=${wireTags(e.unknownFields)}"
                } else {
                    "rawNonEmpty=${raw.size > 0}"
                }
            }
        val encLogShape =
            rawEncrypted.map { raw ->
                val e = EncryptedData.ADAPTER.decodeOrNull(raw.toByteArray())
                if (e != null) {
                    "f${e.field_number}:ct=${e.ciphertext.size}B/tag=${e.tag.size}B/unk=${wireTags(e.unknownFields)}"
                } else {
                    "raw=${raw.size}B"
                }
            }
        val keyKey =
            "sec=$sections|drive=($driveShape)|enc=$encKeyShape|dec=$decrypted|fail=$failed|" +
                "hasWrap=${vd.wrapped_key.size > 0}|pii900=${vd.pii_key_responses.size}|unk=${wireTags(vd.unknownFields)}"
        observeOnce(keyKey) {
            "[push:schema] sections=$sections drive=($driveShape) enc=$encLogShape " +
                "decrypted=$decrypted failed=$failed wrapped=${vd.wrapped_key.size}B " +
                "pii900=${vd.pii_key_responses.size} vdUnknown=${wireTags(vd.unknownFields)}"
        }
    }

    private fun presentSections(vd: VehicleData): List<String> =
        buildList {
            if (vd.drive_state != null) add("drive")
            if (vd.charge_state != null) add("charge")
            if (vd.climate_state != null) add("climate")
            if (vd.closures_state != null) add("closures")
            if (vd.vehicle_state != null) add("vehicleState18")
            if (vd.legacy_vehicle_state != null) add("legacyState6")
            if (vd.media_state != null) add("media")
            if (vd.media_detail_state != null) add("mediaDetail")
            if (vd.tire_pressure_state != null) add("tire")
            if (vd.location_state != null) add("location")
        }

    private inline fun observeOnce(
        signature: String,
        crossinline line: () -> String,
    ) {
        if (loggedSchemas.size >= MAX_LOGGED_SCHEMAS) return
        if (loggedSchemas.add(signature)) {
            logger.log(LogLevel.DEBUG, ObservationLog.TAG) { line() }
        }
    }

    private fun readLengthDelimitedChunks(bytes: ByteArray): List<Pair<Int, ByteArray>> {
        val out = mutableListOf<Pair<Int, ByteArray>>()
        try {
            val reader = ProtoReader(Buffer().write(bytes))
            val token = reader.beginMessage()
            var tag = reader.nextTag()
            while (tag != -1) {
                val enc = reader.peekFieldEncoding()
                if (enc == FieldEncoding.LENGTH_DELIMITED) {
                    out += tag to ProtoAdapter.BYTES.decode(reader).toByteArray()
                } else if (enc != null) {
                    enc.rawProtoAdapter().decode(reader)
                }
                tag = if (enc == null) -1 else reader.nextTag()
            }
            reader.endMessageAndGetUnknownFields(token)
        } catch (_: Exception) {
            return emptyList()
        }
        return out
    }

    private fun wireTags(bytes: ByteString): List<Int> {
        if (bytes.size == 0) return emptyList()
        val tags = mutableListOf<Int>()
        try {
            val reader = ProtoReader(Buffer().write(bytes))
            val token = reader.beginMessage()
            var tag = reader.nextTag()
            while (tag != -1) {
                tags += tag
                val enc = reader.peekFieldEncoding()
                enc?.rawProtoAdapter()?.decode(reader)
                tag = if (enc == null) -1 else reader.nextTag()
            }
            reader.endMessageAndGetUnknownFields(token)
        } catch (_: Exception) {
            return tags
        }
        return tags.distinct()
    }

    /** `VehicleDataFields` 상수 및 키 인코딩 유틸리티. */
    public companion object {
        /** `VehicleDataFields.charge_state` (3). */
        public const val FIELD_CHARGE_STATE: Int = 3

        /** `VehicleDataFields.climate_state` (4). */
        public const val FIELD_CLIMATE_STATE: Int = 4

        /** `VehicleDataFields.drive_state` (5). */
        public const val FIELD_DRIVE_STATE: Int = 5

        /** `VehicleDataFields.closures_state` (9). */
        public const val FIELD_CLOSURES_STATE: Int = 9

        /** `VehicleDataFields.media_state` (13). */
        public const val FIELD_MEDIA_STATE: Int = 13

        /** `VehicleDataFields.media_detail_state` (14). */
        public const val FIELD_MEDIA_DETAIL_STATE: Int = 14

        /** `VehicleDataFields.tire_pressure_state` (15). */
        public const val FIELD_TIRE_PRESSURE_STATE: Int = 15

        private const val AES_128_KEY_BYTES = 16
        private const val AES_256_KEY_BYTES = 32
        private const val SHA256_BYTES = 32
        private const val GCM_NONCE_BYTES = 12
        private const val GCM_TAG_BYTES = 16
        private const val PEM_LINE_LENGTH = 64
        private const val TINK_PREFIX_BYTES = 5
        private const val MAX_CACHED_PII_KEYS = 4
        private const val MAX_PEER_CANDIDATES = 5
        private const val MAX_SLICE_CANDIDATES = 4
        private const val MAX_STATIC_DERIVED_KEYS = 12
        private const val MAX_X963_CANDIDATES = 4
        private const val MAX_LOGGED_SCHEMAS = 32
        private const val HEAD_PREVIEW_BYTES = 2
        private const val SHIFT_8 = 8
        private const val SHIFT_16 = 16
        private const val SHIFT_24 = 24
        private const val UNCOMPRESSED_POINT_PREFIX: Byte = 0x04

        private val EMPTY_BYTES = ByteArray(0)
        private val ZERO_NONCE = ByteArray(GCM_NONCE_BYTES)
        private val INFO_PII = "pii".encodeToByteArray()
        private val X963_COUNTER_1 = byteArrayOf(0, 0, 0, 1)
        private val X963_COUNTER_2 = byteArrayOf(0, 0, 0, 2)
        private val EMPTY_VEHICLE_DATA = VehicleData()

        private val FIELD_MERGERS: Map<Int, (VehicleData, ByteArray) -> VehicleData?> =
            mapOf(
                FIELD_DRIVE_STATE to { vd, raw -> DriveState.ADAPTER.decodeOrNull(raw)?.let { vd.copy(drive_state = it) } },
                FIELD_CHARGE_STATE to { vd, raw -> ChargeState.ADAPTER.decodeOrNull(raw)?.let { vd.copy(charge_state = it) } },
                FIELD_CLIMATE_STATE to { vd, raw -> ClimateState.ADAPTER.decodeOrNull(raw)?.let { vd.copy(climate_state = it) } },
                FIELD_CLOSURES_STATE to { vd, raw -> ClosuresState.ADAPTER.decodeOrNull(raw)?.let { vd.copy(closures_state = it) } },
                FIELD_MEDIA_STATE to { vd, raw -> MediaState.ADAPTER.decodeOrNull(raw)?.let { vd.copy(media_state = it) } },
                FIELD_MEDIA_DETAIL_STATE to
                    { vd, raw -> MediaDetailState.ADAPTER.decodeOrNull(raw)?.let { vd.copy(media_detail_state = it) } },
                FIELD_TIRE_PRESSURE_STATE to
                    { vd, raw -> TirePressureState.ADAPTER.decodeOrNull(raw)?.let { vd.copy(tire_pressure_state = it) } },
            )

        private val NEGOTIATION_ORDER =
            listOf(
                PiiKeyFormat.PEM_SPKI,
                PiiKeyFormat.BASE64_SPKI,
                PiiKeyFormat.BASE64_RAW,
                PiiKeyFormat.HEX_RAW,
            )

        /** X.509 SubjectPublicKeyInfo DER header for NIST P-256 (secp256r1) uncompressed public key (26 bytes). */
        private val P256_SPKI_PREFIX =
            byteArrayOf(
                0x30,
                0x59,
                0x30,
                0x13,
                0x06,
                0x07,
                0x2a,
                0x86.toByte(),
                0x48,
                0xce.toByte(),
                0x3d,
                0x02,
                0x01,
                0x06,
                0x08,
                0x2a,
                0x86.toByte(),
                0x48,
                0xce.toByte(),
                0x3d,
                0x03,
                0x01,
                0x07,
                0x03,
                0x42,
                0x00,
            )
    }
}
