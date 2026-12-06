package dev.mirolab.teslable.sample.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mirolab.teslable.sample.DashboardController
import dev.mirolab.teslable.sample.DashboardTelemetry
import dev.mirolab.teslable.sample.LinkState
import dev.mirolab.teslable.sample.LiveItemKey
import dev.mirolab.teslable.sample.MonitorEngine
import dev.mirolab.teslable.sample.R
import dev.mirolab.teslable.sample.tr
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

private val DashGreen = Color(0xFF29E061)
private val DashAmber = Color(0xFFF59A1E)

/** 横屏全屏仪表盘（按 iOS DashboardView 1:1 复刻：深空极光点阵背景、玻璃双环速度盘、5 视图矢量底栏、黑胶反光唱臂，无速度动画直出）。 */
@Composable
fun DashboardScreen(
    monitor: MonitorEngine,
    controller: DashboardController,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val telemetry by controller.telemetry.collectAsState()
    val link by monitor.link.collectAsState()
    val live by monitor.live.collectAsState()
    val connected = link is LinkState.Connected

    val openDoors =
        listOf(
            LiveItemKey.DRIVER_DOOR,
            LiveItemKey.PASSENGER_DOOR,
            LiveItemKey.REAR_DRIVER_DOOR,
            LiveItemKey.REAR_PASSENGER_DOOR,
            LiveItemKey.FRUNK,
            LiveItemKey.TRUNK,
            LiveItemKey.CHARGE_PORT,
        ).filter { key ->
            val v = live.items[key]?.value?.uppercase().orEmpty()
            v.contains("OPEN") || v == "열림"
        }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }

    DisposableEffect(Unit) {
        controller.dashboardVisible = true
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        activity?.window?.insetsController?.let {
            it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        onDispose {
            controller.dashboardVisible = false
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            activity?.window?.insetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
        }
    }

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 5 })
    val scope = rememberCoroutineScope()
    val clockText = remember(nowMs / 1000) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowMs)) }

    Box(modifier = Modifier.fillMaxSize()) {
        // 深空极光微点阵背景（与 iOS DashboardBackground 1:1 一致）
        DashboardAuroraBackground()

        // 主体三栏：左侧 5 视图分页 | 中央大圆形玻璃速度表盘 | 右侧黑胶唱片 + 曲目进度
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.weight(1f).fillMaxHeight(0.76f),
            ) { page ->
                when (page) {
                    0 -> TirePressurePane(telemetry)
                    1 -> DarkMapPlaceholderPane()
                    2 -> CarMotionPane(telemetry, openDoors)
                    3 -> NavPlaceholderPane()
                    else -> PowertrainTempPane(telemetry)
                }
            }

            DashboardSpeedDial(
                telemetry = telemetry,
                modifier = Modifier.padding(horizontal = 10.dp),
            )

            MediaRightPane(
                telemetry = telemetry,
                nowMs = nowMs,
                modifier = Modifier.weight(1f),
            )
        }

        // 顶部栏 + 底部栏覆盖层（与 iOS 上下布局一致）
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // 顶部栏：第 1 行 车内外温度（带绿图标） + 右侧大字时间；第 2 行 独立返回箭头 ‹
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 36.dp, end = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("●", color = DashGreen, fontSize = 11.sp)
                            Text(
                                telemetry.insideTemp,
                                color = Color.White.copy(alpha = 0.92f),
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("☀", color = DashGreen, fontSize = 15.sp)
                            Text(
                                telemetry.outsideTemp,
                                color = Color.White.copy(alpha = 0.92f),
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                    Text(
                        clockText,
                        color = Color.White.copy(alpha = 0.95f),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Text(
                    "‹",
                    color = Color.White.copy(alpha = 0.92f),
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Light,
                    modifier = Modifier.clickable { onClose() }.padding(horizontal = 6.dp),
                )
            }

            // 底部栏：左侧 5 个纯矢量图标 | 右侧橙色矢量蓝牙图标 + 推送帧间隔 ms
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    for (idx in 0 until 5) {
                        val selected = pagerState.currentPage == idx
                        DockVectorIcon(
                            index = idx,
                            selected = selected,
                            onClick = { scope.launch { pagerState.scrollToPage(idx) } },
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BluetoothVectorBadge(connected = connected, modifier = Modifier.size(16.dp))
                    telemetry.pushIntervalMs?.let { ms ->
                        Text(
                            "${ms}ms",
                            color = Color.White.copy(alpha = 0.58f),
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
}

/** 深空极光蓝渐变 + 双径向光晕 + 22dp 微点阵背景。 */
@Composable
private fun DashboardAuroraBackground() {
    Canvas(modifier = Modifier.fillMaxSize()) {
        drawRect(
            brush =
                Brush.linearGradient(
                    colors = listOf(Color(0xFF060B16), Color(0xFF0B1625), Color(0xFF050911)),
                    start = Offset.Zero,
                    end = Offset(size.width, size.height),
                ),
        )
        drawRect(
            brush =
                Brush.radialGradient(
                    colors = listOf(Color(0x3D1A6B9E), Color(0x1A0A2E57), Color.Transparent),
                    center = Offset(size.width * 0.50f, size.height * 0.38f),
                    radius = size.maxDimension * 0.55f,
                ),
        )
        drawRect(
            brush =
                Brush.radialGradient(
                    colors = listOf(Color(0x29385285), Color.Transparent),
                    center = Offset(size.width * 0.85f, size.height * 0.85f),
                    radius = size.maxDimension * 0.35f,
                ),
        )
        val step = 22.dp.toPx()
        var y = step / 2f
        while (y < size.height) {
            var x = step / 2f
            while (x < size.width) {
                drawCircle(color = Color.White.copy(alpha = 0.045f), radius = 0.7.dp.toPx(), center = Offset(x, y))
                x += step
            }
            y += step
        }
    }
}

/** 中央大圆形玻璃速度表盘（与 iOS DashboardSpeedDial 1:1 一致：续航电量在上、超大车速居中、对称功率条、底部 P R N D + (H)，无外圈刻度线）。 */
@Composable
private fun DashboardSpeedDial(
    telemetry: DashboardTelemetry,
    modifier: Modifier = Modifier,
) {
    val autoHold = telemetry.speedKmh == 0 && telemetry.gear == "D"
    Box(modifier = modifier.size(258.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            drawCircle(
                brush =
                    Brush.radialGradient(
                        colors = listOf(Color.White.copy(alpha = 0.13f), Color.White.copy(alpha = 0.07f), Color.Black.copy(alpha = 0.32f)),
                        center = center,
                        radius = r,
                    ),
            )
            drawCircle(
                brush =
                    Brush.verticalGradient(
                        colors = listOf(Color.White.copy(alpha = 0.28f), Color.White.copy(alpha = 0.10f), Color.White.copy(alpha = 0.18f)),
                    ),
                radius = r - 1.dp.toPx(),
                style = Stroke(width = 2.dp.toPx()),
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.12f),
                radius = r * 0.936f,
                style = Stroke(width = 1.dp.toPx()),
            )
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // ① 续航公里数 + 电量百分比（顶部）
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    telemetry.rangeKmText,
                    color = Color.White.copy(alpha = 0.86f),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    telemetry.batteryPercentText,
                    color = Color.White.copy(alpha = 0.86f),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
            }

            // ② 居中超大车速（无动画直出，无 km/h 字样）
            Text(
                telemetry.speedKmh.toString(),
                color = Color.White,
                fontSize = 86.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )

            // ③ 居中左右对称功率 / 动能回收条
            PowerRegenBar(powerKw = telemetry.powerKw ?: 0.0, modifier = Modifier.width(146.dp).height(5.dp))

            // ④ 底部 P R N D + (H)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf("P", "R", "N", "D").forEach { g ->
                    val active = telemetry.gear == g
                    Text(
                        g,
                        color = if (active) Color.White else Color.White.copy(alpha = 0.28f),
                        fontSize = 14.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    )
                }
                if (autoHold) {
                    Text(
                        "H",
                        color = Color.White.copy(alpha = 0.90f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier =
                            Modifier
                                .border(1.2.dp, Color.White.copy(alpha = 0.72f), CircleShape)
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PowerRegenBar(
    powerKw: Double,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val zeroX = w * 0.5f
        drawRoundRect(Color.White.copy(alpha = 0.14f), cornerRadius = CornerRadius(h / 2, h / 2))
        if (powerKw < 0) {
            val frac = (abs(powerKw) / 70.0).coerceIn(0.0, 1.0).toFloat()
            val barW = zeroX * frac
            drawRoundRect(
                color = DashGreen,
                topLeft = Offset(zeroX - barW, 0f),
                size = Size(barW, h),
                cornerRadius = CornerRadius(h / 2, h / 2),
            )
        } else if (powerKw > 0) {
            val frac = (powerKw / 180.0).coerceIn(0.0, 1.0).toFloat()
            val barW = (w - zeroX) * frac
            drawRoundRect(
                color = Color.White.copy(alpha = 0.90f),
                topLeft = Offset(zeroX, 0f),
                size = Size(barW, h),
                cornerRadius = CornerRadius(h / 2, h / 2),
            )
        }
    }
}

@Composable
private fun TirePressurePane(telemetry: DashboardTelemetry) {
    Row(
        modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(42.dp), horizontalAlignment = Alignment.End) {
            TireCell("左前", telemetry.tireFl)
            TireCell("左后", telemetry.tireRl)
        }
        Image(
            painter = painterResource(id = R.drawable.dashboard_car_rear),
            contentDescription = "Tesla Model 3",
            contentScale = ContentScale.Fit,
            modifier = Modifier.height(160.dp).padding(horizontal = 8.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(42.dp), horizontalAlignment = Alignment.Start) {
            TireCell("右前", telemetry.tireFr)
            TireCell("右后", telemetry.tireRr)
        }
    }
}

@Composable
private fun TireCell(
    label: String,
    bar: Double?,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            bar?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
            color = Color.White,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )
        Text(label, color = Color.White.copy(alpha = 0.52f), fontSize = 11.sp)
    }
}

@Composable
private fun DarkMapPlaceholderPane() {
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(18.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color.White.copy(alpha = 0.05f))
                .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(18.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("地图视图", color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Spacer(modifier = Modifier.height(4.dp))
            Text("BLE 离线模式", color = Color.White.copy(alpha = 0.48f), fontSize = 11.sp)
        }
    }
}

@Composable
private fun CarMotionPane(
    telemetry: DashboardTelemetry,
    openDoors: List<LiveItemKey>,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Image(
            painter = painterResource(id = R.drawable.dashboard_car_rear),
            contentDescription = "Car",
            contentScale = ContentScale.Fit,
            modifier = Modifier.height(145.dp),
        )
        if (openDoors.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                openDoors.take(2).forEach { key ->
                    Text(
                        tr(key.label),
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xFFE53935).copy(alpha = 0.85f))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            "挡位 ${telemetry.gear ?: "—"} · ${telemetry.powerKw?.toInt() ?: 0} kW",
            color = Color.White.copy(alpha = 0.68f),
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun NavPlaceholderPane() {
    Column(
        modifier = Modifier.fillMaxSize().padding(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("导航信息", color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.height(4.dp))
        Text("未开启车机导航", color = Color.White.copy(alpha = 0.48f), fontSize = 11.sp)
    }
}

/** 与 iOS PowertrainTempPane 1:1 对齐：电池（高/低）+ 电机（前/后）+ 四轮刹车温度。 */
@Composable
private fun PowertrainTempPane(telemetry: DashboardTelemetry) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.Start,
    ) {
        Text("电池", color = Color.White.copy(alpha = 0.68f), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(top = 2.dp, bottom = 8.dp)) {
            TempPair("高", null)
            TempPair("低", null)
        }

        Text("电机", color = Color.White.copy(alpha = 0.68f), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(top = 2.dp, bottom = 8.dp)) {
            TempPair("前", null)
            TempPair("后", null)
        }

        Text("刹车", color = Color.White.copy(alpha = 0.68f), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp), modifier = Modifier.padding(top = 2.dp)) {
            BrakeCell("左前", null)
            BrakeCell("右前", null)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp), modifier = Modifier.padding(top = 2.dp)) {
            BrakeCell("左后", null)
            BrakeCell("右后", null)
        }
    }
}

@Composable
private fun TempPair(
    prefix: String,
    value: Double?,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(prefix, color = Color.White.copy(alpha = 0.55f), fontSize = 11.sp)
        Text(
            value?.let { String.format(Locale.US, "%.1f°C", it) } ?: "—",
            color = if (value == null) Color.White.copy(alpha = 0.45f) else DashGreen,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun BrakeCell(
    label: String,
    value: Double?,
) {
    Column(modifier = Modifier.width(56.dp)) {
        Text(label, color = Color.White.copy(alpha = 0.48f), fontSize = 9.5.sp)
        Text(
            value?.let { "${it.toInt()}°C" } ?: "—",
            color = if (value == null) Color.White.copy(alpha = 0.45f) else DashGreen,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )
    }
}

/** 右侧黑胶唱片（带双扇形高光反光 + 3 圈沟槽 + 银灰渐变唱臂与绿色唱头）+ 歌名/作者/1s 递增进度条。 */
@Composable
private fun MediaRightPane(
    telemetry: DashboardTelemetry,
    nowMs: Long,
    modifier: Modifier = Modifier,
) {
    val primary = telemetry.mediaTitle ?: telemetry.mediaAlbum ?: telemetry.mediaStation
    val subtitle =
        listOfNotNull(telemetry.mediaArtist, telemetry.mediaAlbum, telemetry.mediaStation)
            .filter { it != primary }
            .distinct()
            .joinToString(" · ")
            .takeIf(String::isNotEmpty)

    val duration = telemetry.mediaDurationSec
    val liveElapsed =
        telemetry.mediaElapsedSec?.let { base ->
            val delta =
                if (telemetry.mediaPlaying && telemetry.mediaDetailAtMs > 0L) {
                    ((nowMs - telemetry.mediaDetailAtMs) / 1000L).toInt().coerceAtLeast(0)
                } else {
                    0
                }
            val total = base + delta
            if (duration != null) total.coerceAtMost(duration) else total
        }

    Column(
        modifier = modifier.padding(horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .size(134.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color(0xFF141820))
                    .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(22.dp)),
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val discCenter = Offset(size.width * 0.46f, size.height * 0.52f)
                val discR = size.minDimension * 0.39f
                // 唱片底盘
                drawCircle(Color(0xFF0A0A0A), radius = discR, center = discCenter)
                // 双扇形高光反光（对应 iOS AngularGradient）
                drawCircle(
                    brush =
                        Brush.sweepGradient(
                            0.00f to Color.White.copy(alpha = 0.24f),
                            0.10f to Color.Transparent,
                            0.40f to Color.Transparent,
                            0.50f to Color.White.copy(alpha = 0.20f),
                            0.60f to Color.Transparent,
                            0.90f to Color.Transparent,
                            1.00f to Color.White.copy(alpha = 0.24f),
                            center = discCenter,
                        ),
                    radius = discR,
                    center = discCenter,
                )
                // 3 圈同心沟槽
                listOf(0.74f, 0.62f, 0.50f).forEach { ratio ->
                    drawCircle(
                        Color.White.copy(alpha = 0.06f),
                        radius = discR * ratio,
                        center = discCenter,
                        style = Stroke(0.8.dp.toPx()),
                    )
                }
                // 银灰唱标 + 轴孔
                drawCircle(Color(0xFF7A7A7A), radius = discR * 0.28f, center = discCenter)
                drawCircle(Color(0xFF2E2E2E), radius = discR * 0.06f, center = discCenter)

                // 银灰渐变唱臂 + 唱头（播放时搭在唱片上，暂停时停在右侧）
                val pivot = Offset(size.width * 0.86f, size.height * 0.15f)
                val tip =
                    if (telemetry.mediaPlaying) {
                        Offset(size.width * 0.66f, size.height * 0.58f)
                    } else {
                        Offset(size.width * 0.84f, size.height * 0.62f)
                    }
                drawLine(
                    brush = Brush.linearGradient(listOf(Color(0xFFE0E0E0), Color(0xFF8F8F8F)), start = pivot, end = tip),
                    start = pivot,
                    end = tip,
                    strokeWidth = 3.2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawRoundRect(
                    color = if (telemetry.mediaPlaying) DashGreen else Color(0xFF474747),
                    topLeft = Offset(tip.x - 4.dp.toPx(), tip.y - 2.5.dp.toPx()),
                    size = Size(8.dp.toPx(), 5.dp.toPx()),
                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                )
                drawCircle(Color(0xFF424242), radius = 6.dp.toPx(), center = pivot)
                drawCircle(
                    color = if (telemetry.mediaPlaying) DashGreen.copy(alpha = 0.75f) else Color.White.copy(alpha = 0.28f),
                    radius = 6.dp.toPx(),
                    center = pivot,
                    style = Stroke(1.5.dp.toPx()),
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (primary != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    if (telemetry.mediaPlaying) "ılı" else "♪",
                    color = if (telemetry.mediaPlaying) DashGreen else Color.White.copy(alpha = 0.55f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    primary,
                    color = Color.White.copy(alpha = 0.92f),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (subtitle != null) {
            Text(
                subtitle,
                color = Color.White.copy(alpha = 0.62f),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (duration != null && duration > 0) {
            val elap = liveElapsed ?: 0
            val ratio = (elap.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
            Spacer(modifier = Modifier.height(6.dp))
            Box(
                modifier = Modifier.width(136.dp).height(3.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.20f)),
            ) {
                Box(modifier = Modifier.fillMaxWidth(ratio.coerceAtLeast(0.02f)).fillMaxHeight().background(DashGreen))
            }
            Row(modifier = Modifier.width(136.dp).padding(top = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(mmss(elap), color = Color.White.copy(alpha = 0.55f), fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                Text(mmss(duration), color = Color.White.copy(alpha = 0.55f), fontSize = 10.sp, fontFamily = FontFamily.Monospace)
            }
        } else if (liveElapsed != null && liveElapsed > 0) {
            Text(mmss(liveElapsed), color = Color.White.copy(alpha = 0.55f), fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

/** 底部 5 个纯矢量图标（胎压 / 地图 / 车辆 / 导航 / 温度）。 */
@Composable
private fun DockVectorIcon(
    index: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val tint = if (selected) DashGreen else Color.White.copy(alpha = 0.44f)
    Canvas(
        modifier =
            Modifier
                .size(22.dp)
                .clickable { onClick() },
    ) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (index) {
            0 -> {
                // 胎压：圆圈 + 感叹号
                drawCircle(tint, radius = w * 0.40f, style = stroke)
                drawLine(tint, Offset(w * 0.5f, h * 0.28f), Offset(w * 0.5f, h * 0.56f), strokeWidth = 1.8.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(tint, radius = 1.2.dp.toPx(), center = Offset(w * 0.5f, h * 0.72f))
            }

            1 -> {
                // 地图：折纸三段
                val p =
                    Path().apply {
                        moveTo(w * 0.12f, h * 0.24f)
                        lineTo(w * 0.38f, h * 0.16f)
                        lineTo(w * 0.64f, h * 0.26f)
                        lineTo(w * 0.88f, h * 0.18f)
                        lineTo(w * 0.88f, h * 0.76f)
                        lineTo(w * 0.64f, h * 0.84f)
                        lineTo(w * 0.38f, h * 0.74f)
                        lineTo(w * 0.12f, h * 0.82f)
                        close()
                    }
                drawPath(p, color = tint, style = stroke)
            }

            2 -> {
                // 车辆：简化车身轮廓
                drawRoundRect(
                    tint,
                    topLeft = Offset(w * 0.12f, h * 0.38f),
                    size = Size(w * 0.76f, h * 0.32f),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.24f, h * 0.38f), Offset(w * 0.34f, h * 0.20f), strokeWidth = 1.8.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.34f, h * 0.20f), Offset(w * 0.66f, h * 0.20f), strokeWidth = 1.8.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.66f, h * 0.20f), Offset(w * 0.76f, h * 0.38f), strokeWidth = 1.8.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(tint, radius = 2.dp.toPx(), center = Offset(w * 0.28f, h * 0.76f))
                drawCircle(tint, radius = 2.dp.toPx(), center = Offset(w * 0.72f, h * 0.76f))
            }

            3 -> {
                // 导航：箭头
                val p =
                    Path().apply {
                        moveTo(w * 0.50f, h * 0.12f)
                        lineTo(w * 0.82f, h * 0.84f)
                        lineTo(w * 0.50f, h * 0.68f)
                        lineTo(w * 0.18f, h * 0.84f)
                        close()
                    }
                drawPath(p, color = tint, style = stroke)
            }

            else -> {
                // 温度计
                drawLine(tint, Offset(w * 0.5f, h * 0.14f), Offset(w * 0.5f, h * 0.64f), strokeWidth = 2.4.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(tint, radius = w * 0.20f, center = Offset(w * 0.5f, h * 0.74f))
            }
        }
    }
}

/** 右下角矢量蓝牙图标（与 iOS BluetoothBadge 1:1 一致）。 */
@Composable
private fun BluetoothVectorBadge(
    connected: Boolean,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val p =
            Path().apply {
                moveTo(w * 0.22f, h * 0.28f)
                lineTo(w * 0.78f, h * 0.72f)
                lineTo(cx, h * 0.92f)
                lineTo(cx, h * 0.08f)
                lineTo(w * 0.78f, h * 0.28f)
                lineTo(w * 0.22f, h * 0.72f)
            }
        val color = if (connected) DashAmber else Color.White.copy(alpha = 0.32f)
        drawPath(p, color = color, style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

private fun mmss(sec: Int): String = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)
