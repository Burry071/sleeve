package com.sleeve.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigureSheetTest {
    private val src =
        File("src/main/java/com/sleeve/app/ui/page/downloadv2/configure/ConfigureComponents.kt").readText()

    @Test
    fun `tapping the preset card selects it and editing has its own button`() {
        val preset = src.substringAfter("internal fun Preset(").substringBefore("internal fun Custom(")
        assertTrue(preset.contains("onClick = onClick,"))
        assertTrue(preset.contains("IconButton(onClick = onEdit)"))
        assertFalse(preset.contains("if (showEditIcon) {\n                onEdit()"))
    }

    @Test
    fun `cancel and download share the bottom row`() {
        val actions = src.substringAfter("internal fun ActionButtons(")
        assertFalse(actions.contains("LazyRow("))
        assertTrue(actions.contains("OutlinedButton(onClick = onCancel"))
        assertTrue(actions.contains("enabled = canProceed"))
    }

    @Test
    fun `choice cards keep every option and mark the chosen one`() {
        val item = src.substringAfter("internal fun SingleChoiceItem(").substringBefore("internal fun Header(")
        assertFalse(item.contains("minLines = 2"))
        assertTrue(item.contains("Icons.Filled.CheckCircle"))
        val page = File("src/main/java/com/sleeve/app/ui/page/downloadv2/configure/DownloadDialogV2.kt").readText()
        for (part in listOf("DownloadTypeSelectionGroup(", "Preset(", "Custom(", "ActionButtons(", "settingChips")) {
            assertTrue(part, page.contains(part))
        }
    }
}
