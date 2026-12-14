package com.autoflowbot.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class BotStepDto(
    val action: String,
    val ms: Long? = null,
    val value: String? = null,
    @SerialName("timeout_ms") val timeoutMs: Long? = null,
    @SerialName("target_id") val targetId: String? = null,
    val hint: String? = null,
    val index: Int? = null,
    val x1: Int? = null,
    val y1: Int? = null,
    val x2: Int? = null,
    val y2: Int? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    val x: Int? = null,
    val y: Int? = null,
    @SerialName("x_pct") val xPct: Double? = null,
    @SerialName("y_pct") val yPct: Double? = null,
    @SerialName("expect_text") val expectText: String? = null,
    val required: Boolean? = null
)

@Serializable
data class RemoteConfigPayload(
    @SerialName("config_version") val configVersion: Int = 1,
    @SerialName("download_url") val downloadUrl: String = "",
    @SerialName("target_package") val targetPackage: String = "",
    @SerialName("default_delay_ms") val defaultDelayMs: Long = 2500L,
    val steps: List<BotStepDto> = emptyList()
)

sealed interface BotStep {
    val actionName: String

    data class Wait(val ms: Long) : BotStep {
        override val actionName: String = "wait"
    }

    data class ClickText(
        val value: String,
        val timeoutMs: Long = DEFAULT_ACTION_TIMEOUT_MS,
        val index: Int = 0,
        val targetId: String? = null,
        val fallbackXPct: Double? = null,
        val fallbackYPct: Double? = null,
        val expectText: String? = null,
        val required: Boolean = false
    ) : BotStep {
        override val actionName: String = "click_text"
    }

    data class WaitText(
        val value: String,
        val timeoutMs: Long = DEFAULT_ACTION_TIMEOUT_MS
    ) : BotStep {
        override val actionName: String = "wait_text"
    }

    data class ClickId(
        val value: String,
        val timeoutMs: Long = DEFAULT_ACTION_TIMEOUT_MS,
        val index: Int = 0
    ) : BotStep {
        override val actionName: String = "click_id"
    }

    data class InputText(
        val value: String,
        val targetId: String? = null,
        val hint: String? = null,
        val index: Int = 0,
        val timeoutMs: Long = DEFAULT_ACTION_TIMEOUT_MS
    ) : BotStep {
        override val actionName: String = "input_text"
    }

    data class Swipe(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val durationMs: Long = DEFAULT_SWIPE_DURATION_MS
    ) : BotStep {
        override val actionName: String = "swipe"
    }

    data class ClickCoord(
        val x: Int,
        val y: Int
    ) : BotStep {
        override val actionName: String = "click_coord"
    }

    data object Back : BotStep {
        override val actionName: String = "back"
    }

    data object Home : BotStep {
        override val actionName: String = "home"
    }

    data class LaunchApp(val packageName: String) : BotStep {
        override val actionName: String = "launch_app"
    }

    data class CloseApp(val packageName: String) : BotStep {
        override val actionName: String = "close_app"
    }

    data class OpenUrl(
        val url: String,
        val packageName: String? = null
    ) : BotStep {
        override val actionName: String = "open_url"
    }

    data class ReadQuickCode(
        val timeoutMs: Long = DEFAULT_ACTION_TIMEOUT_MS
    ) : BotStep {
        override val actionName: String = "read_quick_code"
    }

    data class EnsureWebLogin(
        val maxAttempts: Int = 10
    ) : BotStep {
        override val actionName: String = "ensure_web_login"
    }

    companion object {
        const val DEFAULT_ACTION_TIMEOUT_MS = 8000L
        const val DEFAULT_SWIPE_DURATION_MS = 400L
    }
}

object BotSchemaParser {
    val json: Json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = false
    }

    fun parseStepsArray(stepsJson: String): Result<List<BotStep>> {
        if (stepsJson.isBlank()) {
            return Result.success(emptyList())
        }
        return runCatching {
            val dtos = json.decodeFromString<List<BotStepDto>>(stepsJson.trim())
            dtos.mapIndexed { idx, dto -> validateAndConvert(dto, idx + 1) }
        }
    }

    fun parseRemoteConfig(rawJson: String): Result<Pair<RemoteConfigPayload, List<BotStep>>> {
        return runCatching {
            val payload = json.decodeFromString<RemoteConfigPayload>(rawJson.trim())
            val steps = payload.steps.mapIndexed { idx, dto -> validateAndConvert(dto, idx + 1) }
            payload to steps
        }
    }

    fun encodeSteps(steps: List<BotStepDto>): String = json.encodeToString(steps)

    fun formatStepsJson(stepsJson: String): Result<String> {
        return runCatching {
            val dtos = json.decodeFromString<List<BotStepDto>>(stepsJson.trim())
            dtos.forEachIndexed { idx, dto -> validateAndConvert(dto, idx + 1) }
            json.encodeToString(dtos)
        }
    }

    private fun validateAndConvert(dto: BotStepDto, stepNumber: Int): BotStep {
        val action = dto.action.trim().lowercase()
        return when (action) {
            "wait" -> {
                val ms = dto.ms ?: throw IllegalArgumentException("Bước #$stepNumber (wait): thiếu trường 'ms'")
                require(ms >= 0) { "Bước #$stepNumber (wait): 'ms' phải >= 0" }
                BotStep.Wait(ms)
            }

            "click_text" -> {
                val value = dto.value?.trim().orEmpty()
                require(value.isNotEmpty()) { "Bước #$stepNumber (click_text): thiếu 'value'" }
                val timeout = (dto.timeoutMs ?: BotStep.DEFAULT_ACTION_TIMEOUT_MS).coerceAtLeast(300L)
                val index = dto.index ?: 0
                val targetId = dto.targetId?.trim()?.takeIf { it.isNotEmpty() }
                val expectText = dto.expectText?.trim()?.takeIf { it.isNotEmpty() }
                val required = dto.required ?: (expectText != null)
                BotStep.ClickText(
                    value = value,
                    timeoutMs = timeout,
                    index = index,
                    targetId = targetId,
                    fallbackXPct = dto.xPct,
                    fallbackYPct = dto.yPct,
                    expectText = expectText,
                    required = required
                )
            }

            "wait_text" -> {
                val value = dto.value?.trim().orEmpty()
                require(value.isNotEmpty()) { "Bước #$stepNumber (wait_text): thiếu 'value'" }
                val timeout = (dto.timeoutMs ?: BotStep.DEFAULT_ACTION_TIMEOUT_MS).coerceAtLeast(300L)
                BotStep.WaitText(value = value, timeoutMs = timeout)
            }

            "click_id" -> {
                val value = dto.value?.trim().orEmpty()
                require(value.isNotEmpty()) { "Bước #$stepNumber (click_id): thiếu 'value'" }
                val timeout = (dto.timeoutMs ?: BotStep.DEFAULT_ACTION_TIMEOUT_MS).coerceAtLeast(300L)
                val index = (dto.index ?: 0).coerceAtLeast(0)
                BotStep.ClickId(value = value, timeoutMs = timeout, index = index)
            }

            "input_text" -> {
                val value = dto.value
                    ?: throw IllegalArgumentException("Bước #$stepNumber (input_text): thiếu 'value'")
                val targetId = dto.targetId?.trim()?.takeIf { it.isNotEmpty() }
                val hint = dto.hint?.trim()?.takeIf { it.isNotEmpty() }
                val index = (dto.index ?: 0).coerceAtLeast(0)
                val timeout = (dto.timeoutMs ?: BotStep.DEFAULT_ACTION_TIMEOUT_MS).coerceAtLeast(300L)
                BotStep.InputText(
                    value = value,
                    targetId = targetId,
                    hint = hint,
                    index = index,
                    timeoutMs = timeout
                )
            }

            "swipe" -> {
                val x1 = dto.x1 ?: throw IllegalArgumentException("Bước #$stepNumber (swipe): thiếu 'x1'")
                val y1 = dto.y1 ?: throw IllegalArgumentException("Bước #$stepNumber (swipe): thiếu 'y1'")
                val x2 = dto.x2 ?: throw IllegalArgumentException("Bước #$stepNumber (swipe): thiếu 'x2'")
                val y2 = dto.y2 ?: throw IllegalArgumentException("Bước #$stepNumber (swipe): thiếu 'y2'")
                val duration = (dto.durationMs ?: BotStep.DEFAULT_SWIPE_DURATION_MS).coerceAtLeast(50L)
                BotStep.Swipe(x1 = x1, y1 = y1, x2 = x2, y2 = y2, durationMs = duration)
            }

            "click_coord" -> {
                val x = dto.x ?: throw IllegalArgumentException("Bước #$stepNumber (click_coord): thiếu 'x'")
                val y = dto.y ?: throw IllegalArgumentException("Bước #$stepNumber (click_coord): thiếu 'y'")
                BotStep.ClickCoord(x = x, y = y)
            }

            "back" -> BotStep.Back

            "home" -> BotStep.Home

            "launch_app" -> {
                val pkg = dto.value?.trim().orEmpty()
                require(pkg.isNotEmpty()) { "Bước #$stepNumber (launch_app): thiếu 'value' (package name)" }
                BotStep.LaunchApp(pkg)
            }

            "close_app" -> {
                val pkg = dto.value?.trim().orEmpty()
                require(pkg.isNotEmpty()) { "Bước #$stepNumber (close_app): thiếu 'value' (package name)" }
                BotStep.CloseApp(pkg)
            }

            "open_url" -> {
                val url = dto.value?.trim().orEmpty()
                require(url.isNotEmpty()) { "Bước #$stepNumber (open_url): thiếu 'value' (URL)" }
                val pkg = dto.targetId?.trim()?.takeIf { it.isNotEmpty() }
                BotStep.OpenUrl(url = url, packageName = pkg)
            }

            "read_quick_code" -> {
                val timeout = (dto.timeoutMs ?: BotStep.DEFAULT_ACTION_TIMEOUT_MS).coerceAtLeast(300L)
                BotStep.ReadQuickCode(timeoutMs = timeout)
            }

            "ensure_web_login" -> {
                val attempts = (dto.index ?: 10).coerceIn(1, 50)
                BotStep.EnsureWebLogin(maxAttempts = attempts)
            }

            else -> throw IllegalArgumentException(
                "Bước #$stepNumber: action '${dto.action}' không hợp lệ. Hỗ trợ: wait, wait_text, click_text, click_id, input_text, swipe, click_coord, back, home, launch_app, close_app, open_url, read_quick_code, ensure_web_login"
            )
        }
    }
}
