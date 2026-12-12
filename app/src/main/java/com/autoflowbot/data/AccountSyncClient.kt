package com.autoflowbot.data

import com.autoflowbot.model.SavedAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64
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

    private val prettyJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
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

            // Nếu là link raw.githubusercontent.com -> tự động đẩy qua GitHub Contents API (PUT)
            val ghMatch = Regex("^https://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$")
                .matchEntire(cleanUrl)
            if (ghMatch != null) {
                val token = apiKey.trim()
                require(token.isNotEmpty()) {
                    "Để lưu trực tiếp lên GitHub accounts.json, vui lòng nhập GitHub Token vào ô API Key (hoặc sửa file accounts.json trực tiếp trên GitHub)."
                }
                val (owner, repo, branch, path) = ghMatch.destructured
                pushToGitHubContents(owner, repo, branch, path, token, accounts)
                return@runCatching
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

    private fun pushToGitHubContents(
        owner: String,
        repo: String,
        branch: String,
        path: String,
        token: String,
        accounts: List<SavedAccount>
    ) {
        val apiUrl = "https://api.github.com/repos/$owner/$repo/contents/$path"
        var currentSha: String? = null

        val getReq = Request.Builder()
            .url("$apiUrl?ref=$branch")
            .get()
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", "AutoFlowBot/1.0")
            .build()

        httpClient.newCall(getReq).execute().use { resp ->
            if (resp.isSuccessful) {
                val obj = runCatching {
                    json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject
                }.getOrNull()
                currentSha = obj?.get("sha")?.jsonPrimitive?.contentOrNull
            }
        }

        val prettyBody = prettyJson.encodeToString(AccountSyncPayload(accounts)) + "\n"
        val base64Content = Base64.getEncoder().encodeToString(prettyBody.toByteArray(Charsets.UTF_8))

        val payloadObj = buildJsonObject {
            put("message", "Update accounts.json from AutoFlowBot")
            put("content", base64Content)
            put("branch", branch)
            if (!currentSha.isNullOrBlank()) {
                put("sha", currentSha)
            }
        }

        val putReq = Request.Builder()
            .url(apiUrl)
            .put(payloadObj.toString().toRequestBody(jsonMediaType))
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", "AutoFlowBot/1.0")
            .build()

        httpClient.newCall(putReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string()?.take(120).orEmpty()
                error("GitHub API lỗi HTTP ${resp.code}${if (errBody.isNotBlank()) ": $errBody" else ""}")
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
