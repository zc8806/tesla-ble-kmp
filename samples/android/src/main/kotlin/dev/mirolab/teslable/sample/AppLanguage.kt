package dev.mirolab.teslable.sample

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Android App 显示语言（与 iOS AppLanguage 一致：한국어 / 中文），持久化在 SharedPreferences。 */
enum class AppLanguage(
    val code: String,
    val displayName: String,
) {
    KOREAN("ko", "한국어"),
    CHINESE("zh-Hans", "中文"),
}

object AppLanguageState {
    private const val PREFS = "tesla_ble_monitor"
    private const val KEY = "appLanguage"

    var current: AppLanguage by mutableStateOf(AppLanguage.CHINESE)
        private set

    fun init(context: Context) {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        current = AppLanguage.entries.firstOrNull { it.code == saved } ?: AppLanguage.CHINESE
    }

    fun select(
        context: Context,
        language: AppLanguage,
    ) {
        current = language
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, language.code).apply()
    }
}

/** 将韩文原文按当前语言翻译（支持 `{0}`, `{1}` 占位符）；未命中翻译表则保留原文。 */
fun tr(
    template: String,
    vararg args: Any?,
): String {
    var result =
        if (AppLanguageState.current == AppLanguage.CHINESE) {
            ZhStrings.table[template] ?: template
        } else {
            template
        }
    args.forEachIndexed { index, arg ->
        result = result.replace("{$index}", arg?.toString().orEmpty())
    }
    return result
}
