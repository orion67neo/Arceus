package com.autoflowbot.data

import com.autoflowbot.config.DefaultConfig
import kotlinx.coroutines.Dispatchers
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

object TelegramNotifier {

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val timestampFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss")

    suspend fun sendErrorAlert(
        errorMessage: String,
        accountName: String = "",
        stepDescription: String = "",
        botToken: String = DefaultConfig.DEFAULT_TELEGRAM_BOT_TOKEN,
        chatId: String = DefaultConfig.DEFAULT_TELEGRAM_CHAT_ID
    ) = withContext(Dispatchers.IO) {
        val token = botToken.trim()
        val chat = chatId.trim()
        if (token.isBlank() || chat.isBlank()) return@withContext

        val timestamp = LocalDateTime.now().format(timestampFormatter)
        val accountPart = accountName.trim().takeIf { it.isNotEmpty() }?.let { "\n👤 Tài khoản: $it" }.orEmpty()
        val stepPart = stepDescription.trim().takeIf { it.isNotEmpty() }?.let { "\n📍 Bước: $it" }.orEmpty()
        val text = "🚨 AutoFlowBot gặp lỗi và đã dừng!$accountPart$stepPart\n❌ Lỗi: $errorMessage\n🕒 Thời gian: $timestamp"
        sendTextMessage(
            text = text,
            botToken = botToken,
            chatId = chatId,
            successLog = "Đã gửi thông báo lỗi lên Telegram."
        )
    }

    suspend fun sendActionRequiredAlert(
        message: String,
        accountName: String = "",
        stepDescription: String = "",
        botToken: String = DefaultConfig.DEFAULT_TELEGRAM_BOT_TOKEN,
        chatId: String = DefaultConfig.DEFAULT_TELEGRAM_CHAT_ID
    ) {
        val timestamp = LocalDateTime.now().format(timestampFormatter)
        val accountPart = accountName.trim().takeIf { it.isNotEmpty() }?.let { "\n👤 Tài khoản: $it" }.orEmpty()
        val stepPart = stepDescription.trim().takeIf { it.isNotEmpty() }?.let { "\n📍 Bước: $it" }.orEmpty()
        val text = "⚠️ AutoFlowBot đang tạm dừng — cần bạn xác minh thủ công!$accountPart$stepPart\n📝 Chi tiết: $message\n👉 Hãy tự hoàn tất xác minh trên màn hình rồi bấm 'Tiếp tục' trên PiP.\n🕒 Thời gian: $timestamp"
        sendTextMessage(
            text = text,
            botToken = botToken,
            chatId = chatId,
            successLog = "Đã gửi cảnh báo xác minh thủ công lên Telegram."
        )
    }

    private suspend fun sendTextMessage(
        text: String,
        botToken: String,
        chatId: String,
        successLog: String
    ) = withContext(Dispatchers.IO) {
        val token = botToken.trim()
        val chat = chatId.trim()
        if (token.isBlank() || chat.isBlank()) return@withContext

        val payload = buildJsonObject {
            put("chat_id", chat)
            put("text", text)
        }.toString()

        val request = Request.Builder()
            .url("https://api.telegram.org/bot$token/sendMessage")
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    BotRepository.logWarn("Gửi cảnh báo Telegram thất bại (HTTP ${resp.code}).")
                } else {
                    BotRepository.logInfo(successLog)
                }
            }
        }.onFailure { err ->
            BotRepository.logWarn("Không thể gửi cảnh báo Telegram: ${err.message}")
        }
    }
}
