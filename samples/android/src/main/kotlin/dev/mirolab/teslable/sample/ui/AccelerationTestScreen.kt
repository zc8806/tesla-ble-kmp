package dev.mirolab.teslable.sample.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mirolab.teslable.sample.AccelHistoryStore
import dev.mirolab.teslable.sample.AccelPhase
import dev.mirolab.teslable.sample.AccelSample
import dev.mirolab.teslable.sample.AccelerationEngine
import dev.mirolab.teslable.sample.DashboardController
import dev.mirolab.teslable.sample.LinkState
import dev.mirolab.teslable.sample.MonitorEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val AccelRed = Color(0xFFFF473D)
private val AccelOrange = Color(0xFFFA9E29)
private val AccelGreen = Color(0xFF29E061)
private val AccelGold = Color(0xFFFAC233)

/** 车涯（Dragy）风格 0–100 / 0–150 / 0–200 km/h BLE 直线加速测试页（按 iOS AccelerationTestView 1:1 复刻）。 */
@Composable
fun AccelerationTestScreen(
    monitor: MonitorEngine,
    controller: DashboardController,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val store = remember { AccelHistoryStore(context) }
    val accel = remember { AccelerationEngine() }
    val telemetry by controller.telemetry.collectAsState()
    val link by monitor.link.collectAsState()
    val connected = link is LinkState.Connected

    var history by remember { mutableStateOf(store.load()) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    var lastIngestedMs by remember { mutableStateOf(0L) }

    LaunchedEffect(Unit) {
        accel.reset(telemetry.preciseKmh ?: 0.0)
        tick++
    }

    DisposableEffect(Unit) {
        controller.accelTestVisible = true
        onDispose { controller.accelTestVisible = false }
    }

    LaunchedEffect(telemetry.lastDriveAtMs) {
        val ts = telemetry.lastDriveAtMs
        val kmh = telemetry.preciseKmh
        if (ts > 0L && ts != lastIngestedMs && kmh != null) {
            lastIngestedMs = ts
            val rec = accel.ingest(kmh, ts / 1000.0)
            if (rec != null) {
                history = listOf(rec) + history
                store.save(history)
            }
            tick++
        }
    }

    @Suppress("UNUSED_VARIABLE")
    val refreshTrigger = tick

    val best100 = history.mapNotNull { it.time0To100 }.minOrNull()
    val best150 = history.mapNotNull { it.time0To150 }.minOrNull()
    val best200 = history.mapNotNull { it.time0To200 }.minOrNull()

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0xFF0A0B0F), Color(0xFF0F1116), Color(0xFF08090C))))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 顶部导航栏：返回 | BLE 加速测速 + 采样胶囊 | 历史成绩
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onClose) { Text("‹ 返回", color = Color.White, fontWeight = FontWeight.SemiBold) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("BLE 加速测速", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Row(
                    modifier = Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.10f)).padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(modifier = Modifier.size(7.dp).background(if (connected) AccelGreen else Color.Gray, CircleShape))
                    Text(
                        telemetry.pushIntervalMs?.let { "${it}ms" } ?: if (connected) "BLE" else "未连",
                        color = Color.White.copy(alpha = 0.78f),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
            TextButton(onClick = { showHistoryDialog = true }) {
                Text("成绩 ${if (history.isNotEmpty()) history.size else ""}".trim(), color = Color.White.copy(alpha = 0.9f))
            }
        }

        // 1. 状态横幅（半透明主题色底 + 彩色边框 + 胶囊徽章，与 iOS 1:1 一致）
        val (badge, bannerText, badgeColor) =
            when (accel.phase) {
                AccelPhase.WAITING_FOR_STOP -> Triple("WAIT", "请将车辆完全刹停至 0 km/h，自动进入就绪", AccelOrange)
                AccelPhase.READY -> Triple("READY", "已就绪 · 全电门起步将全自动开始计时", AccelGreen)
                AccelPhase.RUNNING -> Triple("RUN", "正在加速计时中 · 自动锁定 100 / 150 / 200", AccelRed)
                AccelPhase.COMPLETED -> Triple("DONE", "本轮完成并已保存 · 刹停至 0 后再次起步自动开跑", AccelGold)
            }
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(badgeColor.copy(alpha = 0.14f))
                    .border(1.dp, badgeColor.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                badge,
                color = Color.Black,
                fontWeight = FontWeight.Black,
                fontSize = 11.sp,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(badgeColor).padding(horizontal = 8.dp, vertical = 3.dp),
            )
            Text(bannerText, color = Color.White.copy(alpha = 0.88f), fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }

        // 2. 中央车涯主测速卡片（同行基线红色 km/h + 3 栏竖线分隔 + 横向实时 G 力条 + 计时中红框）
        val heroBorder = if (accel.phase == AccelPhase.RUNNING) AccelRed.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.10f)
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White.copy(alpha = 0.055f))
                    .border(1.2.dp, heroBorder, RoundedCornerShape(18.dp))
                    .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    String.format(Locale.US, "%.1f", accel.currentSpeedKmh),
                    color = Color.White,
                    fontSize = 72.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    "km/h",
                    color = AccelRed,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }

            HorizontalDivider(color = Color.White.copy(alpha = 0.10f))

            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                HeroMetricBox(
                    title = "已用时间",
                    value = String.format(Locale.US, "%.2f s", accel.elapsedSec),
                    sub = null,
                    accent = if (accel.phase == AccelPhase.RUNNING) AccelRed else Color.White,
                    modifier = Modifier.weight(1f),
                )
                Box(modifier = Modifier.width(1.dp).height(34.dp).background(Color.White.copy(alpha = 0.10f)))
                HeroMetricBox(
                    title = "纵向 G 值",
                    value = String.format(Locale.US, "%.2f G", accel.currentG),
                    sub = String.format(Locale.US, "峰值 %.2f G", accel.peakG),
                    accent = AccelGreen,
                    modifier = Modifier.weight(1f),
                )
                Box(modifier = Modifier.width(1.dp).height(34.dp).background(Color.White.copy(alpha = 0.10f)))
                HeroMetricBox(
                    title = "本轮极速",
                    value = String.format(Locale.US, "%.0f km/h", accel.maxSpeedKmh),
                    sub = telemetry.pushIntervalMs?.let { "采样 ${it}ms" },
                    accent = Color.White,
                    modifier = Modifier.weight(1f),
                )
            }

            GForceBar(currentG = accel.currentG, peakG = accel.peakG)
        }

        // 3. 0-100 / 0-150 / 0-200 三色主题 Time Slip 卡片（带实时进度条 + 各自历史 Best）
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MilestoneSlipCard("0 - 100", 100.0, accel.currentSpeedKmh, accel.time0To100, best100, AccelRed, Modifier.weight(1f))
            MilestoneSlipCard("0 - 150", 150.0, accel.currentSpeedKmh, accel.time0To150, best150, AccelOrange, Modifier.weight(1f))
            MilestoneSlipCard("0 - 200", 200.0, accel.currentSpeedKmh, accel.time0To200, best200, AccelGreen, Modifier.weight(1f))
        }

        // 4. 车涯双轴实时曲线图（红=车速、绿=G力，170dp 高，带里程碑标注点）
        AccelDualCurveCard(
            samples = accel.samples,
            time100 = accel.time0To100,
            time150 = accel.time0To150,
            time200 = accel.time0To200,
        )

        // 5. 底部操作按钮
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = {
                    accel.reset(telemetry.preciseKmh ?: 0.0)
                    tick++
                },
                colors = ButtonDefaults.buttonColors(containerColor = AccelRed),
                modifier = Modifier.weight(1f),
            ) { Text("手动重置", color = Color.White, fontWeight = FontWeight.SemiBold) }
            if (history.isNotEmpty()) {
                OutlinedButton(
                    onClick = {
                        history = emptyList()
                        store.save(emptyList())
                    },
                ) { Text("清空历史", color = Color.White.copy(alpha = 0.85f)) }
            }
        }
    }

    if (showHistoryDialog) {
        val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
        AlertDialog(
            onDismissRequest = { showHistoryDialog = false },
            title = { Text("历史成绩单 (${history.size})") },
            text = {
                if (history.isEmpty()) {
                    Text("暂无历史成绩")
                } else {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        history.forEach { r ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(fmt.format(Date(r.dateMs)), fontSize = 11.sp, color = Color.Gray)
                                    Text(
                                        "0-100: ${r.time0To100?.let { String.format(Locale.US, "%.2fs", it) } ?: "—"} · " +
                                            "0-150: ${r.time0To150?.let { String.format(Locale.US, "%.2fs", it) } ?: "—"} · " +
                                            "Peak ${String.format(Locale.US, "%.2fG", r.peakG)}",
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                                TextButton(onClick = {
                                    history = history.filterNot { it.id == r.id }
                                    store.save(history)
                                }) { Text("删除") }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showHistoryDialog = false }) { Text("关闭") } },
        )
    }
}

@Composable
private fun HeroMetricBox(
    title: String,
    value: String,
    sub: String?,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, color = Color.White.copy(alpha = 0.52f), fontSize = 11.sp)
        Text(value, color = accent, fontSize = 17.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
        if (sub != null) {
            Text(sub, color = Color.White.copy(alpha = 0.45f), fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

/** 实时纵向 G 值动态条（-0.5G ~ +1.5G，中心零点 + 峰值刻度，与 iOS GForceBar 1:1 一致）。 */
@Composable
private fun GForceBar(
    currentG: Double,
    peakG: Double,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Canvas(modifier = Modifier.fillMaxWidth().height(8.dp)) {
            val w = size.width
            val h = size.height
            val minG = -0.5
            val maxG = 1.5
            fun xOf(g: Double): Float = (((g.coerceIn(minG, maxG) - minG) / (maxG - minG)) * w).toFloat()
            val zeroX = xOf(0.0)
            val curX = xOf(currentG)
            drawRoundRect(Color.White.copy(alpha = 0.12f), cornerRadius = CornerRadius(h / 2, h / 2))
            val left = minOf(zeroX, curX)
            val barW = kotlin.math.abs(curX - zeroX).coerceAtLeast(2f)
            drawRoundRect(
                color = if (currentG >= 0) AccelGreen else AccelRed,
                topLeft = Offset(left, 0f),
                size = Size(barW, h),
                cornerRadius = CornerRadius(h / 2, h / 2),
            )
            // 零点刻度
            drawLine(Color.White.copy(alpha = 0.5f), Offset(zeroX, 0f), Offset(zeroX, h), strokeWidth = 1.5f)
            // 峰值 G 标记
            if (peakG > 0.05) {
                val px = xOf(peakG)
                drawLine(AccelGold, Offset(px, 0f), Offset(px, h), strokeWidth = 2.5f)
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("-0.5G", color = Color.White.copy(alpha = 0.40f), fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            Text("0G", color = Color.White.copy(alpha = 0.40f), fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            Text("+1.5G", color = Color.White.copy(alpha = 0.40f), fontSize = 9.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun MilestoneSlipCard(
    label: String,
    targetKmh: Double,
    currentSpeed: Double,
    resultSec: Double?,
    bestSec: Double?,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val progress = if (resultSec != null) 1f else (currentSpeed / targetKmh).toFloat().coerceIn(0f, 1f)
    Column(
        modifier =
            modifier
                .clip(RoundedCornerShape(14.dp))
                .background(Color.White.copy(alpha = 0.05f))
                .border(1.dp, if (resultSec != null) accent.copy(alpha = 0.6f) else Color.White.copy(alpha = 0.09f), RoundedCornerShape(14.dp))
                .padding(horizontal = 10.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(label, color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Text(
            resultSec?.let { String.format(Locale.US, "%.2fs", it) } ?: "--.--s",
            color = if (resultSec != null) Color.White else Color.White.copy(alpha = 0.42f),
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )
        Box(modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.12f))) {
            Box(modifier = Modifier.fillMaxWidth(progress).fillMaxHeight().background(accent))
        }
        Text(
            bestSec?.let { String.format(Locale.US, "Best %.2fs", it) } ?: "Best —",
            color = Color.White.copy(alpha = 0.48f),
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun AccelDualCurveCard(
    samples: List<AccelSample>,
    time100: Double?,
    time150: Double?,
    time200: Double?,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White.copy(alpha = 0.05f))
                .border(1.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(16.dp))
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("加速曲线 (km/h · G)", color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(6.dp).background(AccelRed, CircleShape))
                    Text("车速", color = Color.White.copy(alpha = 0.65f), fontSize = 11.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(6.dp).background(AccelGreen, CircleShape))
                    Text("G力", color = Color.White.copy(alpha = 0.65f), fontSize = 11.sp)
                }
            }
        }

        Canvas(modifier = Modifier.fillMaxWidth().height(170.dp)) {
            val w = size.width
            val h = size.height
            for (i in 0..4) {
                val y = h * i / 4f
                drawLine(Color.White.copy(alpha = 0.08f), Offset(0f, y), Offset(w, y), strokeWidth = 1f)
            }
            if (samples.size >= 2) {
                val maxT = samples.maxOf { it.elapsedSec }.coerceAtLeast(1.0)
                val maxV = samples.maxOf { it.speedKmh }.coerceAtLeast(100.0)
                val maxG = samples.maxOf { it.gForce }.coerceAtLeast(1.0)
                val speedPath = Path()
                val gPath = Path()
                samples.forEachIndexed { idx, s ->
                    val x = (s.elapsedSec / maxT * w).toFloat()
                    val ySpeed = h - (s.speedKmh / maxV * h).toFloat()
                    val yG = h - ((s.gForce.coerceAtLeast(0.0) / maxG) * h).toFloat()
                    if (idx == 0) {
                        speedPath.moveTo(x, ySpeed)
                        gPath.moveTo(x, yG)
                    } else {
                        speedPath.lineTo(x, ySpeed)
                        gPath.lineTo(x, yG)
                    }
                }
                // 绿=G力、红=车速（与 iOS 1:1 一致）
                drawPath(gPath, color = AccelGreen.copy(alpha = 0.85f), style = Stroke(width = 2.5f, cap = StrokeCap.Round))
                drawPath(speedPath, color = AccelRed, style = Stroke(width = 4f, cap = StrokeCap.Round))

                // 100 / 150 / 200 里程碑标注点
                listOf(
                    Triple(time100, 100.0, AccelRed),
                    Triple(time150, 150.0, AccelOrange),
                    Triple(time200, 200.0, AccelGreen),
                ).forEach { (t, v, color) ->
                    if (t != null) {
                        val mx = (t / maxT * w).toFloat().coerceIn(0f, w)
                        val my = (h - (v / maxV * h).toFloat()).coerceIn(0f, h)
                        drawLine(color.copy(alpha = 0.35f), Offset(mx, 0f), Offset(mx, h), strokeWidth = 1.2f)
                        drawCircle(color, radius = 5.dp.toPx(), center = Offset(mx, my))
                    }
                }
            }
        }
    }
}
