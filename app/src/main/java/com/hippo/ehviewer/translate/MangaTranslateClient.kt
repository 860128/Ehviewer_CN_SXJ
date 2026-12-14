package com.hippo.ehviewer.translate

import com.alibaba.fastjson.JSON
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 局域网 WiFi 漫画翻译服务客户端（直连电脑桥接服务，不走 E 站代理/DoH）。
 */
object MangaTranslateClient {

    data class HealthStatus(
        val reachable: Boolean,
        val llmReady: Boolean,
        val modelName: String?,
        val ocrEngine: String?,
        val errorMessage: String? = null
    )

    data class TranslateResponse(
        val imageBytes: ByteArray,
        val translatedBlocks: Int,
        val elapsedMs: Long,
        val untranslatedBlocks: Int = 0
    )

    private val healthClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val translateClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .build()
    }

    fun normalizeServerUrl(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return ""
        }
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
        return withScheme.trimEnd('/')
    }

    fun parseHealthJson(jsonBody: String): HealthStatus {
        return try {
            val obj = JSON.parseObject(jsonBody)
            val status = obj.getString("status")
            val llmReady = obj.getBooleanValue("llm_ready")
            val modelName = obj.getString("model")
            val ocrEngine = obj.getString("ocr_engine")
            HealthStatus(
                reachable = "ok".equals(status, ignoreCase = true) || obj.containsKey("llm_ready"),
                llmReady = llmReady,
                modelName = modelName,
                ocrEngine = ocrEngine,
                errorMessage = obj.getString("error")
            )
        } catch (e: Exception) {
            HealthStatus(
                reachable = false,
                llmReady = false,
                modelName = null,
                ocrEngine = null,
                errorMessage = e.message ?: "Invalid response"
            )
        }
    }

    fun checkHealth(rawServerUrl: String): HealthStatus {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) {
            return HealthStatus(false, false, null, null, "Empty server URL")
        }
        val request = Request.Builder()
            .url("$baseUrl/health")
            .get()
            .build()
        return try {
            healthClient.newCall(request).execute().use { response ->
                val body = response.body()?.string().orEmpty()
                if (!response.isSuccessful) {
                    HealthStatus(false, false, null, null, "HTTP ${response.code()}")
                } else {
                    parseHealthJson(body)
                }
            }
        } catch (e: Exception) {
            HealthStatus(false, false, null, null, e.message ?: e.javaClass.simpleName)
        }
    }

    @Throws(IOException::class)
    fun translateImage(
        rawServerUrl: String,
        imageFile: File,
        sourceLang: String = "auto",
        targetLang: String = "zh-CN",
        galleryKey: String = "",
        onCallCreated: ((Call) -> Unit)? = null
    ): TranslateResponse {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) {
            throw IOException("Translation server URL is empty")
        }
        if (!imageFile.isFile || imageFile.length() == 0L) {
            throw IOException("Source image file missing: ${imageFile.absolutePath}")
        }

        val mediaType = MediaType.parse("image/*")
        val fileBody = RequestBody.create(mediaType, imageFile)
        val requestBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", imageFile.name, fileBody)
            .addFormDataPart("source_lang", sourceLang)
            .addFormDataPart("target_lang", targetLang)
            .apply {
                if (galleryKey.isNotBlank()) {
                    addFormDataPart("gallery_key", galleryKey)
                }
            }
            .build()

        val request = Request.Builder()
            .url("$baseUrl/translate")
            .post(requestBody)
            .build()

        val call = translateClient.newCall(request)
        onCallCreated?.invoke(call)
        call.execute().use { response ->
            if (!response.isSuccessful) {
                val errBody = try {
                    response.body()?.string().orEmpty()
                } catch (_: Exception) {
                    ""
                }
                throw IOException("HTTP ${response.code()}: $errBody")
            }
            val bytes = response.body()?.bytes() ?: ByteArray(0)
            if (bytes.isEmpty()) {
                throw IOException("Server returned empty image")
            }
            val blocks = response.header("X-Translated-Blocks")?.toIntOrNull() ?: 0
            val elapsedMs = response.header("X-Elapsed-Ms")?.toLongOrNull() ?: 0L
            val untranslatedBlocks = response.header("X-Untranslated-Count")?.toIntOrNull() ?: 0
            return TranslateResponse(
                imageBytes = bytes,
                translatedBlocks = blocks,
                elapsedMs = elapsedMs,
                untranslatedBlocks = untranslatedBlocks
            )
        }
    }
}
