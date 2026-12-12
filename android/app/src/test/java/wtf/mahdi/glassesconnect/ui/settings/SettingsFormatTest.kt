package wtf.mahdi.glassesconnect.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.protocol.GlassesSettings
import wtf.mahdi.glassesconnect.ui.components.splitNote

class SettingsFormatTest {
    private val cjkRegex = Regex("[\\u4E00-\\u9FFF]")

    @Test fun everyGroupTitleMapsToChinese() {
        for (group in GlassesSettings.groups) {
            val localized = SettingsFormat.title(group)
            assertTrue("Group ${group.field} (${group.title}) missing CJK: '$localized'", cjkRegex.containsMatchIn(localized))
            assertNotEquals("Group ${group.field} remained untranslated", group.title, localized)
        }
    }

    @Test fun everyItemLabelMapsToChinese() {
        for (group in GlassesSettings.groups) {
            for (item in group.items) {
                val localized = SettingsFormat.label(item)
                assertTrue(
                    "Item ${group.field}/${item.path} (${item.label}) missing CJK: '$localized'",
                    cjkRegex.containsMatchIn(localized),
                )
                assertNotEquals("Item ${group.field}/${item.path} remained untranslated", item.label, localized)
            }
        }
    }

    @Test fun everyChoiceOptionMapsToChinese() {
        for (group in GlassesSettings.groups) {
            for (item in group.items) {
                val choice = item.kind as? GlassesSettings.Choice ?: continue
                for ((code, raw) in choice.options) {
                    val pretty = SettingsFormat.pretty(raw)
                    assertTrue(
                        "Choice ${group.field}/${item.path} #$code ($raw) missing CJK: '$pretty'",
                        cjkRegex.containsMatchIn(pretty),
                    )
                    assertNotEquals("Choice ${group.field}/${item.path} #$code remained untranslated", raw, pretty)
                    assertEquals(pretty, SettingsFormat.value(item, code))
                }
                val opts = SettingsFormat.options(choice, null)
                assertEquals(choice.options.size, opts.size)
                assertTrue(opts.all { cjkRegex.containsMatchIn(it.second) })
            }
        }
    }

    @Test fun formatsDurationsAndOverrides() {
        assertEquals("15 秒", SettingsFormat.pretty("15s"))
        assertEquals("1 分钟", SettingsFormat.pretty("60s"))
        assertEquals("10 分钟", SettingsFormat.pretty("600s"))
        assertEquals("20 分钟（解锁上限）", SettingsFormat.pretty("1200s (override)"))
        assertEquals("30 分钟（解锁上限）", SettingsFormat.pretty("1800s (override)"))
        assertEquals("40 分钟（解锁上限）", SettingsFormat.pretty("2400s (override)"))
    }

    @Test fun formatsBoolNullAndUnknownRawValues() {
        val voiceWake = SettingsFormat.voiceWake.second
        assertEquals("开启", SettingsFormat.value(voiceWake, 1L))
        assertEquals("关闭", SettingsFormat.value(voiceWake, 0L))
        assertEquals("未设置", SettingsFormat.value(voiceWake, null))

        val shooting = SettingsFormat.shootingMode.second
        assertEquals("原始值 99", SettingsFormat.value(shooting, 99L))
        val opts = SettingsFormat.options(shooting.kind as GlassesSettings.Choice, 99L)
        assertTrue(opts.any { it == (99L to "原始值 99") })
    }

    @Test fun splitNoteSupportsChineseAndAsciiParentheses() {
        assertEquals("20 分钟" to "解锁上限", splitNote("20 分钟（解锁上限）"))
        assertEquals("支持极低亮度" to "只读", splitNote("支持极低亮度（只读）"))
        assertEquals("Video duration" to "override", splitNote("Video duration (override)"))
        assertEquals("语音唤醒" to null, splitNote("语音唤醒"))
    }
}
