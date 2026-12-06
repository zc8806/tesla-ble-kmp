package dev.mirolab.teslable.sample.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mirolab.teslable.sample.AppLanguage
import dev.mirolab.teslable.sample.AppLanguageState
import dev.mirolab.teslable.sample.DashboardController
import dev.mirolab.teslable.sample.LinkState
import dev.mirolab.teslable.sample.LinkText
import dev.mirolab.teslable.sample.LiveItemKey
import dev.mirolab.teslable.sample.LiveState
import dev.mirolab.teslable.sample.MonitorEngine
import dev.mirolab.teslable.sample.R
import dev.mirolab.teslable.sample.VinMask
import dev.mirolab.teslable.sample.tr
import kotlinx.coroutines.launch

private val ClosureKeys =
    listOf(
        LiveItemKey.DRIVER_DOOR,
        LiveItemKey.PASSENGER_DOOR,
        LiveItemKey.REAR_DRIVER_DOOR,
        LiveItemKey.REAR_PASSENGER_DOOR,
        LiveItemKey.FRUNK,
        LiveItemKey.TRUNK,
        LiveItemKey.CHARGE_PORT,
    )

/**
 * Live 首页（与 iOS LiveTab 完全对齐）：
 * 顶部状态绿点 + 测速/仪表盘/⚙︎ 设置按钮；中部 P R N D 挡位 + 车锁 + 可点击车图（门/盖开启红标高亮）；
 * 底部闭锁摘要 + 人员/休眠状态 + 最近事件；VIN / 连接 / 语言切换收纳在 ⚙︎ 设置弹窗中。
 */
@Composable
fun LiveTab(
    engine: MonitorEngine,
    controller: DashboardController,
    onConnect: () -> Unit,
    onOpenDashboard: () -> Unit = {},
    onOpenAccelTest: () -> Unit = {},
) {
    val currentLang = AppLanguageState.current
    val link by engine.link.collectAsState()
    val live by engine.live.collectAsState()
    val savedVin by engine.savedVin.collectAsState()
    val telemetry by controller.telemetry.collectAsState()
    val now by rememberNow()

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showDetail by rememberSaveable { mutableStateOf(false) }
    var autoPromptedVin by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(savedVin) {
        if (savedVin == null && !autoPromptedVin) {
            autoPromptedVin = true
            showSettings = true
        }
    }

    val isConnected = link is LinkState.Connected
    val isStale = !isConnected
    val activeGear = telemetry.gear ?: live.items[LiveItemKey.GEAR]?.value?.take(1)
    val openClosures =
        ClosureKeys.filter { key ->
            val v = live.items[key]?.value?.uppercase().orEmpty()
            v.contains("OPEN") || v == "열림"
        }
    val closureSummary =
        if (openClosures.isEmpty()) {
            if (currentLang == AppLanguage.CHINESE) "车门与前后备箱均已关闭" else "문과 트렁크 모두 닫힘"
        } else {
            val names = openClosures.joinToString(" · ") { tr(it.label) }
            if (currentLang == AppLanguage.CHINESE) "$names 已打开" else "$names 열림"
        }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0C10))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // 顶部状态栏 + 测速 / 仪表盘 / ⚙︎ 设置按钮
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(9.dp)
                        .background(if (isConnected) Color(0xFF29E061) else Color.Gray, CircleShape),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    tr(LinkText.of(link)),
                    color = Color.White.copy(alpha = 0.88f),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                live.lastStatusAt?.let { last ->
                    Text(
                        formatAgo(last, now),
                        color = Color.White.copy(alpha = 0.50f),
                        fontSize = 11.sp,
                    )
                }
            }
            Text(
                if (currentLang == AppLanguage.CHINESE) "测速" else "측정",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color(0xFFF24038).copy(alpha = 0.28f))
                        .border(0.8.dp, Color(0xFFFF4D42).copy(alpha = 0.55f), RoundedCornerShape(50))
                        .clickable { onOpenAccelTest() }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
            )
            Text(
                if (currentLang == AppLanguage.CHINESE) "仪表盘" else "계기판",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.14f))
                        .clickable { onOpenDashboard() }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
            )
            Text(
                "⚙︎",
                color = Color.White.copy(alpha = 0.90f),
                fontSize = 18.sp,
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .clickable { showSettings = true }
                        .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }

        // 中部：P R N D 挡位 + 车锁状态
        Column(
            modifier = Modifier.fillMaxWidth().alpha(if (isStale) 0.45f else 1f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                listOf("P", "R", "N", "D").forEach { g ->
                    val selected = activeGear == g
                    Text(
                        g,
                        color = if (selected) Color.White else Color.White.copy(alpha = 0.25f),
                        fontSize = 22.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    )
                }
            }
            val lockVal = live.items[LiveItemKey.LOCK]?.value
            Text(
                lockVal?.let { tr(it) } ?: if (currentLang == AppLanguage.CHINESE) "锁车状态未知" else "잠금 상태 모름",
                color = Color.White.copy(alpha = 0.65f),
                fontSize = 13.sp,
            )
        }

        // 中间可点击车辆状态图（门/盖开启红标高亮）
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .alpha(if (isStale) 0.45f else 1f)
                    .clickable { showDetail = true },
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Image(
                    painter = painterResource(id = R.drawable.dashboard_car_rear),
                    contentDescription = "Vehicle",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.height(210.dp),
                )
                if (openClosures.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        openClosures.take(3).forEach { key ->
                            Text(
                                tr(key.label),
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier =
                                    Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(Color(0xFFE53935).copy(alpha = 0.85f))
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
            }
        }

        // 底部摘要：闭锁状态 + 人员/休眠 + 最近事件
        Column(
            modifier = Modifier.fillMaxWidth().alpha(if (isStale) 0.45f else 1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                closureSummary,
                color = if (openClosures.isNotEmpty()) Color(0xFFFF5252) else Color.White.copy(alpha = 0.68f),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val presence = live.items[LiveItemKey.PRESENCE]?.value?.let(::tr) ?: "—"
                val sleep = live.items[LiveItemKey.SLEEP]?.value?.let(::tr) ?: "—"
                Text(
                    "${tr(LiveItemKey.PRESENCE.label)}: $presence",
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 12.sp,
                )
                Text(
                    "${tr(LiveItemKey.SLEEP.label)}: $sleep",
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = 12.sp,
                )
            }
            HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
            Text(
                live.recent.firstOrNull()?.let { "${formatClock(it.at)}  ${it.text}" } ?: tr("최근 이벤트 없음"),
                color = Color.White.copy(alpha = 0.55f),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clickable { showDetail = true },
            )
        }
    }

    if (showSettings) {
        ClusterSettingsDialog(
            engine = engine,
            link = link,
            savedVin = savedVin,
            onConnect = onConnect,
            onDismiss = { showSettings = false },
        )
    }

    if (showDetail) {
        ClusterDetailDialog(
            live = live,
            now = now,
            onDismiss = { showDetail = false },
        )
    }
}

@Composable
private fun ClusterSettingsDialog(
    engine: MonitorEngine,
    link: LinkState<*>,
    savedVin: String?,
    onConnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentLang = AppLanguageState.current
    var vinText by rememberSaveable { mutableStateOf("") }
    var vinError by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("VIN과 연결")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(LinkText.of(link)), style = MaterialTheme.typography.bodyMedium)

                // 언어 · 语言
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("언어 · 语言", style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppLanguage.entries.forEach { lang ->
                            if (currentLang == lang) {
                                Button(onClick = { AppLanguageState.select(context, lang) }) { Text(lang.displayName) }
                            } else {
                                OutlinedButton(onClick = { AppLanguageState.select(context, lang) }) { Text(lang.displayName) }
                            }
                        }
                    }
                }

                if (savedVin == null) {
                    OutlinedTextField(
                        value = vinText,
                        onValueChange = {
                            vinText = it
                            vinError = false
                        },
                        label = { Text(tr("VIN (17자, 한 번만 입력하면 저장됩니다)")) },
                        isError = vinError,
                        supportingText = { if (vinError) Text(tr("VIN 형식이 맞지 않습니다")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(onClick = { vinError = !engine.saveVin(vinText) }) { Text(tr("VIN 저장")) }
                } else {
                    Text(tr("저장된 VIN: {0}", VinMask.maskText(savedVin)))
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = savedVin != null, onClick = onConnect) { Text(tr("연결")) }
                    OutlinedButton(onClick = { scope.launch { engine.disconnect() } }) { Text(tr("연결 끊기")) }
                }
                if (savedVin != null) {
                    OutlinedButton(
                        onClick = { scope.launch { engine.clearVin() } },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text(tr("VIN 지우기")) }
                }
                if (link is LinkState.Stopped) {
                    Text(tr("자동 재연결이 멈춰 있습니다. 연결 버튼을 누르면 다시 시작합니다."), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr("닫기")) } },
    )
}

@Composable
private fun ClusterDetailDialog(
    live: LiveState,
    now: java.time.Instant,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("차량 상태 (브로드캐스트)")) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val lastAt = live.lastStatusAt
                Text(
                    if (lastAt == null) tr("아직 받은 상태 방송이 없습니다") else tr("마지막 방송 {0} ({1})", formatClock(lastAt), formatAgo(lastAt, now)),
                    style = MaterialTheme.typography.bodySmall,
                )
                LiveItemKey.entries.forEach { key ->
                    val item = live.items[key]
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(tr(key.label), style = MaterialTheme.typography.bodySmall)
                        Text(
                            if (item == null) {
                                "—"
                            } else {
                                "${tr(item.value)} · " + (if (item.changed) tr("바뀜 ") else tr("처음 관측 ")) + formatClock(item.since)
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                HorizontalDivider()
                Text(tr("최근 이벤트 (바뀐 것, 인증 요청, 알 수 없는 방송)"), style = MaterialTheme.typography.titleSmall)
                if (live.recent.isEmpty()) Text(tr("없음"), style = MaterialTheme.typography.bodySmall)
                live.recent.take(15).forEach { MonoSmall("${formatClock(it.at)}  ${it.text}") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr("닫기")) } },
    )
}
