package com.autoflowbot

import com.autoflowbot.config.DefaultConfig
import com.autoflowbot.model.BotSchemaParser
import com.autoflowbot.model.BotStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BotSchemaParserTest {

    @Test
    fun parseDefaultStepsJson_succeeds() {
        val result = BotSchemaParser.parseStepsArray(DefaultConfig.DEFAULT_STEPS_JSON)
        assertTrue(result.isSuccess)
        val steps = result.getOrThrow()
        assertEquals(21, steps.size)
        assertTrue(steps[0] is BotStep.Wait)
        assertTrue(steps[1] is BotStep.ClickText)
        assertTrue(steps[2] is BotStep.CloseApp)
        assertTrue(steps[3] is BotStep.Wait)
        assertTrue(steps[4] is BotStep.OpenUrl)
        assertTrue(steps[6] is BotStep.EnsureWebLogin)
        assertTrue(steps[15] is BotStep.ReadQuickCode)
    }

    @Test
    fun parseAllSupportedActions_succeedsWithAllNineTypes() {
        val allActionsJson = """
            [
              { "action": "wait", "ms": 3000 },
              { "action": "click_text", "value": "Cho phép|Allow", "timeout_ms": 8000 },
              { "action": "click_id", "value": "com.example.targetapp:id/btn_next", "timeout_ms": 8000 },
              { "action": "input_text", "value": "noi_dung_can_dien", "target_id": "com.example.targetapp:id/edt_input", "index": 0 },
              { "action": "swipe", "x1": 500, "y1": 1500, "x2": 500, "y2": 400, "duration_ms": 400 },
              { "action": "click_coord", "x": 540, "y": 1200 },
              { "action": "back" },
              { "action": "home" },
              { "action": "launch_app", "value": "com.example.targetapp" }
            ]
        """.trimIndent()

        val result = BotSchemaParser.parseStepsArray(allActionsJson)
        assertTrue(result.isSuccess)
        val steps = result.getOrThrow()
        assertEquals(9, steps.size)
        assertTrue(steps[0] is BotStep.Wait)
        assertTrue(steps[1] is BotStep.ClickText)
        assertTrue(steps[2] is BotStep.ClickId)
        assertTrue(steps[3] is BotStep.InputText)
        assertTrue(steps[4] is BotStep.Swipe)
        assertTrue(steps[5] is BotStep.ClickCoord)
        assertTrue(steps[6] is BotStep.Back)
        assertTrue(steps[7] is BotStep.Home)
        assertTrue(steps[8] is BotStep.LaunchApp)
    }

    @Test
    fun parseRemoteConfig_succeeds() {
        val raw = """
            {
              "config_version": 2,
              "download_url": "https://example.com/app.apk",
              "target_package": "com.example.demo",
              "default_delay_ms": 1800,
              "steps": [
                { "action": "wait", "ms": 1000 },
                { "action": "click_text", "value": "OK|Đồng ý", "timeout_ms": 5000 }
              ]
            }
        """.trimIndent()

        val result = BotSchemaParser.parseRemoteConfig(raw)
        assertTrue(result.isSuccess)
        val (payload, steps) = result.getOrThrow()
        assertEquals(2, payload.configVersion)
        assertEquals("https://example.com/app.apk", payload.downloadUrl)
        assertEquals("com.example.demo", payload.targetPackage)
        assertEquals(1800L, payload.defaultDelayMs)
        assertEquals(2, steps.size)
    }

    @Test
    fun parseStepsArray_rejectsUnknownActionAndMissingFields() {
        val badAction = """[{"action": "unknown_action"}]"""
        assertTrue(BotSchemaParser.parseStepsArray(badAction).isFailure)

        val missingCoord = """[{"action": "click_coord", "x": 100}]"""
        assertTrue(BotSchemaParser.parseStepsArray(missingCoord).isFailure)
    }
}
