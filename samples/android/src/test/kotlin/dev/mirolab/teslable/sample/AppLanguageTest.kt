package dev.mirolab.teslable.sample

import kotlin.test.Test
import kotlin.test.assertEquals

class AppLanguageTest {
    @Test
    fun translatesKnownKeysAndSubstitutesPlaceholders() {
        assertEquals(AppLanguage.CHINESE, AppLanguageState.current)
        assertEquals("钥匙·控制", tr("키·제어"))
        assertEquals("保存 VIN", tr("VIN 저장"))
        assertEquals("已保存的 VIN: 5YJ...1234", tr("저장된 VIN: {0}", "5YJ...1234"))
        assertEquals("未知原文原样保留", tr("未知原文原样保留"))
    }
}
