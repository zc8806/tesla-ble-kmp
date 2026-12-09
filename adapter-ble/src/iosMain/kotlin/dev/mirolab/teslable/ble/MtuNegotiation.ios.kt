package dev.mirolab.teslable.ble

import com.juul.kable.Peripheral
import com.juul.kable.WriteType
import dev.mirolab.teslable.port.LogLevel
import dev.mirolab.teslable.port.TeslaLogger

internal actual val isAndroid: Boolean = false

/**
 * iOS CoreBluetooth `maximumWriteValueLength(.withResponse)`는 항상 ATT Long Write 상한(512B, `ATT_PREPARE_WRITE_REQ`)을 돌려주지만,
 * Tesla BLE `0x0212` 특성은 Long Write를 지원하지 않고 단일 `ATT_WRITE_REQ`(`ATT_MTU - 3`, 보통 244B)만 받는다.
 * 실제 협상된 `ATT_MTU - 3`은 `.withoutResponse`가 돌려주므로 이를 우선 사용한다.
 */
internal actual suspend fun negotiateBlockLength(
    peripheral: Peripheral,
    logger: TeslaLogger,
): Int {
    val withoutResp = peripheral.maximumWriteValueLengthForType(WriteType.WithoutResponse)
    val withResp = peripheral.maximumWriteValueLengthForType(WriteType.WithResponse)
    val chosen = if (withoutResp >= BlockLength.DEFAULT) minOf(withoutResp, withResp) else withResp
    val resolved = BlockLength.fromMaxWriteLength(chosen)
    logger.log(LogLevel.DEBUG, "observe") {
        "[connect:mtu] ios withoutResp=$withoutResp withResp=$withResp blockLength=$resolved"
    }
    return resolved
}
