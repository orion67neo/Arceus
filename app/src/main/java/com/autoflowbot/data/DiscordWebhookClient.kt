package com.autoflowbot.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

object DiscordWebhookClient {

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val timestampFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss")

    suspend fun sendSuccessNotification(
        webhookUrl: String,
        accountName: String,
        extraDetail: String = ""
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val url = webhookUrl.trim()
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Webhook Discord URL bị trống."))
        }

        val timestamp = LocalDateTime.now().format(timestampFormatter)
        val accountPart = accountName.trim().takeIf { it.isNotEmpty() }?.let { "\n👤 Tài khoản: `$it`" }.orEmpty()
        val detailPart = extraDetail.trim().takeIf { it.isNotEmpty() }?.let { "\n📝 Chi tiết: $it" }.orEmpty()
        val content = "✅ **AutoFlowBot đã hoàn tất quy trình thành công!**$accountPart\n" +
            "📦 Config: `event` (đã Import, Set autoload, Load & hiện `Level info`)$detailPart\n" +
            "🕒 Thời gian: `$timestamp`"

        val payload = buildJsonObject {
            put("content", content)
        }.toString()

        var lastError: Throwable? = null
        for (attempt in 1..3) {
            val result = runCatching {
                val request = Request.Builder()
                    .url(url)
                    .post(payload.toRequestBody(jsonMediaType))
                    .header("User-Agent", "AutoFlowBot/1.0")
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val errBody = response.body?.string().orEmpty().take(200)
                        throw IllegalStateException("Discord Webhook HTTP ${response.code}: $errBody")
                    }
                }
            }
            if (result.isSuccess) {
                return@withContext Result.success(Unit)
            }
            lastError = result.exceptionOrNull()
            if (attempt < 3) delay(2000L)
        }
        Result.failure(lastError ?: IllegalStateException("Không gửi được thông báo Discord Webhook."))
    }
}
