package com.autoflowbot.data

import com.autoflowbot.model.SavedAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

@Serializable
data class AccountSyncPayload(
    val accounts: List<SavedAccount> = emptyList()
)

object AccountSyncClient {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    internal fun encodePayload(accounts: List<SavedAccount>): String {
        return json.encodeToString(AccountSyncPayload(accounts))
    }

    internal fun decodeAccounts(rawJson: String): List<SavedAccount> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        val element = json.parseToJsonElement(trimmed)
        val rawList = when (element) {
            is JsonArray -> json.decodeFromJsonElement<List<SavedAccount>>(element)
            is JsonObject -> {
                val arr = element["accounts"]
                if (arr is JsonArray) {
                    json.decodeFromJsonElement<List<SavedAccount>>(arr)
                } else {
                    emptyList()
                }
            }
            else -> emptyList()
        }
        return rawList
            .map { SavedAccount(it.username.trim(), it.password) }
            .filter { it.username.isNotBlank() && it.password.isNotBlank() }
    }

    suspend fun pushAccounts(
        serverUrl: String,
        apiKey: String,
        accounts: List<SavedAccount>
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanUrl = serverUrl.trim()
            require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
                "URL máy chủ phải bắt đầu bằng http:// hoặc https://"
            }

            val bodyStr = encodePayload(accounts)
            val reqBuilder = Request.Builder()
                .url(cleanUrl)
                .post(bodyStr.toRequestBody(jsonMediaType))
                .header("Accept", "application/json")
                .header("User-Agent", "AutoFlowBot/1.0")

            val key = apiKey.trim()
            if (key.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer $key")
                reqBuilder.header("X-API-Key", key)
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string()?.take(120).orEmpty()
                    error("Server trả về lỗi HTTP ${resp.code}${if (errBody.isNotBlank()) ": $errBody" else ""}")
                }
            }
        }
    }

    suspend fun pullAccounts(
        serverUrl: String,
        apiKey: String
    ): Result<List<SavedAccount>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanUrl = serverUrl.trim()
            require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
                "URL máy chủ phải bắt đầu bằng http:// hoặc https://"
            }

            val reqBuilder = Request.Builder()
                .url(cleanUrl)
                .get()
                .header("Accept", "application/json")
                .header("User-Agent", "AutoFlowBot/1.0")

            val key = apiKey.trim()
            if (key.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer $key")
                reqBuilder.header("X-API-Key", key)
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("Server trả về lỗi HTTP ${resp.code}")
                }
                val body = resp.body?.string().orEmpty()
                decodeAccounts(body)
            }
        }
    }
}
