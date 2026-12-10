package com.autoflowbot.data

import com.autoflowbot.model.BotSchemaParser
import com.autoflowbot.model.BotStep
import com.autoflowbot.model.RemoteConfigPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class LinkMode {
    DIRECT_APK,
    MARKET_OR_PLAY_STORE,
    WEB_LINK
}

object RemoteConfigClient {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun isValidHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        return trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
    }

    fun isPlaceholderOrEmpty(value: String): Boolean {
        val trimmed = value.trim()
        return trimmed.isEmpty() ||
            (trimmed.startsWith("[") && trimmed.endsWith("]")) ||
            trimmed.equals("com.example.targetapp", ignoreCase = true) ||
            trimmed.contains("server-cua-ban.com", ignoreCase = true)
    }

    suspend fun fetchRemoteConfig(url: String): Result<Pair<RemoteConfigPayload, List<BotStep>>> {
        val trimmed = url.trim()
        if (!isValidHttpUrl(trimmed)) {
            return Result.failure(IllegalArgumentException("Link Remote Config phải bắt đầu bằng http:// hoặc https://"))
        }

        return withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(trimmed)
                    .header("Accept", "application/json")
                    .get()
                    .build()

                val response = client.newCall(request).await()
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("Server trả về lỗi HTTP ${resp.code}: ${resp.message}")
                    }
                    val bodyText = resp.body?.string().orEmpty()
                    if (bodyText.isBlank()) {
                        throw IOException("File JSON từ server rỗng")
                    }
                    BotSchemaParser.parseRemoteConfig(bodyText).getOrThrow()
                }
            }
        }
    }

    suspend fun probeLinkType(url: String): LinkMode {
        val trimmed = url.trim()
        if (trimmed.startsWith("market://", ignoreCase = true)) {
            return LinkMode.MARKET_OR_PLAY_STORE
        }

        val parsedUri = runCatching { URI(trimmed) }.getOrNull()
        val host = parsedUri?.host?.lowercase().orEmpty()
        val path = parsedUri?.path?.lowercase().orEmpty()

        if (host.contains("play.google.com") || host.contains("market.android.com")) {
            return LinkMode.MARKET_OR_PLAY_STORE
        }

        if (path.endsWith(".apk") || trimmed.substringBefore("?").lowercase().endsWith(".apk")) {
            return LinkMode.DIRECT_APK
        }

        if (!isValidHttpUrl(trimmed)) {
            return LinkMode.WEB_LINK
        }

        return withContext(Dispatchers.IO) {
            runCatching {
                val headReq = Request.Builder().url(trimmed).head().build()
                client.newCall(headReq).await().use { resp ->
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    val disposition = resp.header("Content-Disposition").orEmpty().lowercase()
                    val finalPath = resp.request.url.encodedPath.lowercase()
                    if (
                        contentType.contains("application/vnd.android.package-archive") ||
                        disposition.contains(".apk") ||
                        finalPath.endsWith(".apk")
                    ) {
                        LinkMode.DIRECT_APK
                    } else {
                        LinkMode.WEB_LINK
                    }
                }
            }.getOrDefault(LinkMode.WEB_LINK)
        }
    }

    suspend fun downloadApk(
        url: String,
        destinationFile: File,
        onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        if (!isValidHttpUrl(trimmed)) {
            throw IllegalArgumentException("Link tải APK không hợp lệ: $trimmed")
        }

        destinationFile.parentFile?.mkdirs()
        val tempFile = File(destinationFile.parentFile, "${destinationFile.name}.part")
        if (tempFile.exists()) tempFile.delete()

        val request = Request.Builder().url(trimmed).get().build()
        val call = client.newCall(request)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            val response = call.await()
            response.use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Tải APK thất bại (HTTP ${resp.code} ${resp.message})")
                }
                val body = resp.body ?: throw IOException("Phản hồi tải APK không có dữ liệu")
                val totalBytes = body.contentLength()

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var downloaded = 0L
                        var lastReportedPercent = -1

                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read

                            val percent = if (totalBytes > 0) {
                                ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                -1
                            }
                            if (percent != lastReportedPercent && (percent == -1 || percent % 10 == 0 || percent == 100)) {
                                lastReportedPercent = percent
                                onProgress(percent, downloaded, totalBytes)
                            }
                        }
                        output.flush()
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        } finally {
            cancelHandle?.dispose()
        }

        if (!tempFile.exists() || tempFile.length() == 0L) {
            tempFile.delete()
            throw IOException("File APK tải về bị rỗng")
        }

        if (destinationFile.exists()) destinationFile.delete()
        if (!tempFile.renameTo(destinationFile)) {
            tempFile.copyTo(destinationFile, overwrite = true)
            tempFile.delete()
        }
        destinationFile
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isCancelled) {
                    cont.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                cont.resume(response)
            }
        })
    }
}
