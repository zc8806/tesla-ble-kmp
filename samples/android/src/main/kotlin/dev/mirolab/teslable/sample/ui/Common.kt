package dev.mirolab.teslable.sample.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import dev.mirolab.teslable.sample.tr
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val TICK_MILLIS = 1_000L
private const val SECONDS_PER_MINUTE = 60
private const val SECONDS_PER_HOUR = 3_600

private val clockFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

fun formatClock(at: Instant): String = clockFormat.format(at)

/** 1초마다 갱신되는 현재 시각("n초 전" 표시용). */
@Composable
fun rememberNow(): State<Instant> =
    produceState(Instant.now()) {
        while (true) {
            delay(TICK_MILLIS)
            value = Instant.now()
        }
    }

/** 지난 시간을 짧게: 7초, 3분 12초, 1시간 5분. */
fun formatAgo(
    since: Instant,
    now: Instant,
): String {
    val s = (now.epochSecond - since.epochSecond).coerceAtLeast(0)
    return when {
        s < SECONDS_PER_MINUTE -> tr("{0}초 전", s)
        s < SECONDS_PER_HOUR -> tr("{0}분 {1}초 전", s / SECONDS_PER_MINUTE, s % SECONDS_PER_MINUTE)
        else -> tr("{0}시간 {1}분 전", s / SECONDS_PER_HOUR, (s % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE)
    }
}

@Composable
fun SectionTitle(text: String) = Text(tr(text), style = MaterialTheme.typography.titleSmall, modifier = Modifier)

@Composable
fun MonoSmall(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
