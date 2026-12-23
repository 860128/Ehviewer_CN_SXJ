package com.hippo.ehviewer.translate

import com.alibaba.fastjson.JSON
import com.alibaba.fastjson.JSONObject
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
 * 支持路线 A（逐页实时翻译 /translate）和路线 B（电脑端异步任务队列 /jobs）。
 */
object MangaTranslateClient {

    data class HealthStatus(
        val reachable: Boolean,
        val llmReady: Boolean,
        val modelName: String?,
        val ocrEngine: String?,
        val errorMessage: String? = null,
        val queueSupported: Boolean = false,
        val queueVersion: Int = 0
    )

    data class TranslateResponse(
        val imageBytes: ByteArray,
        val translatedBlocks: Int,
        val elapsedMs: Long,
        val untranslatedBlocks: Int = 0
    )

    data class PcJobInfo(
        val jobId: String,
        val galleryKey: String,
        val gid: Long,
        val title: String,
        val status: String,
        val totalPages: Int,
        val uploadedPages: Set<Int>,
        val donePages: Set<Int>,
        val partialPages: Set<Int>,
        val failedPages: Map<Int, String>,
        val lastError: String? = null
    )

    data class PulledPageResponse(
        val imageBytes: ByteArray,
        val isPartial: Boolean
    )

    private val JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8")

    private val healthClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val fastHealthClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .writeTimeout(2500, TimeUnit.MILLISECONDS)
            .build()
    }

    private val queueIoClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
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
            val queueSupported = obj.getBooleanValue("queue_supported")
            val queueVersion = obj.getIntValue("queue_version")
            HealthStatus(
                reachable = "ok".equals(status, ignoreCase = true) || obj.containsKey("llm_ready"),
                llmReady = llmReady,
                modelName = modelName,
                ocrEngine = ocrEngine,
                errorMessage = obj.getString("error"),
                queueSupported = queueSupported,
                queueVersion = queueVersion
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

    fun parsePcJobJson(jsonBody: String): PcJobInfo {
        val obj = JSON.parseObject(jsonBody) ?: throw IOException("Empty PC job JSON")
        return parsePcJobObject(obj)
    }

    fun parsePcJobListJson(jsonBody: String): List<PcJobInfo> {
        val obj = JSON.parseObject(jsonBody) ?: return emptyList()
        val arr = obj.getJSONArray("jobs") ?: return emptyList()
        val out = ArrayList<PcJobInfo>(arr.size)
        for (i in 0 until arr.size) {
            val item = arr.getJSONObject(i) ?: continue
            out.add(parsePcJobObject(item))
        }
        return out
    }

    private fun parsePcJobObject(obj: JSONObject): PcJobInfo {
        val uploaded = HashSet<Int>()
        obj.getJSONArray("uploaded_pages")?.let { arr ->
            for (i in 0 until arr.size) {
                uploaded.add(arr.getIntValue(i))
            }
        }
        val done = HashSet<Int>()
        obj.getJSONArray("done_pages")?.let { arr ->
            for (i in 0 until arr.size) {
                done.add(arr.getIntValue(i))
            }
        }
        val partial = HashSet<Int>()
        obj.getJSONArray("partial_pages")?.let { arr ->
            for (i in 0 until arr.size) {
                partial.add(arr.getIntValue(i))
            }
        }
        val failed = LinkedHashMap<Int, String>()
        obj.getJSONObject("failed_pages")?.let { fObj ->
            for (key in fObj.keys) {
                val pageIdx = key.toIntOrNull() ?: continue
                failed[pageIdx] = fObj.getString(key).orEmpty()
            }
        }
        return PcJobInfo(
            jobId = obj.getString("job_id").orEmpty(),
            galleryKey = obj.getString("gallery_key").orEmpty(),
            gid = obj.getLongValue("gid"),
            title = obj.getString("title").orEmpty(),
            status = obj.getString("status").orEmpty(),
            totalPages = obj.getIntValue("total_pages"),
            uploadedPages = uploaded,
            donePages = done,
            partialPages = partial,
            failedPages = failed,
            lastError = obj.getString("last_error")
        )
    }

    fun checkHealth(rawServerUrl: String): HealthStatus {
        return checkHealthWithClient(rawServerUrl, healthClient)
    }

    fun checkHealthFast(rawServerUrl: String): HealthStatus {
        return checkHealthWithClient(rawServerUrl, fastHealthClient)
    }

    private fun checkHealthWithClient(rawServerUrl: String, client: OkHttpClient): HealthStatus {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) {
            return HealthStatus(false, false, null, null, "Empty server URL")
        }
        val request = Request.Builder()
            .url("$baseUrl/health")
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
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
    fun createOrResumePcJob(
        rawServerUrl: String,
        galleryKey: String,
        gid: Long,
        title: String,
        totalPages: Int,
        sourceLang: String = "auto",
        targetLang: String = "zh-CN"
    ): PcJobInfo {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) throw IOException("Translation server URL is empty")
        val payload = hashMapOf<String, Any>(
            "gallery_key" to galleryKey,
            "gid" to gid,
            "title" to title,
            "total_pages" to totalPages,
            "source_lang" to sourceLang,
            "target_lang" to targetLang
        )
        val request = Request.Builder()
            .url("$baseUrl/jobs")
            .post(RequestBody.create(JSON_MEDIA_TYPE, JSON.toJSONString(payload)))
            .build()
        queueIoClient.newCall(request).execute().use { response ->
            val body = response.body()?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code()}: $body")
            }
            return parsePcJobJson(body)
        }
    }

    @Throws(IOException::class)
    fun uploadPcJobPage(
        rawServerUrl: String,
        jobId: String,
        pageIndex: Int,
        imageFile: File,
        onCallCreated: ((Call) -> Unit)? = null
    ): PcJobInfo {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) throw IOException("Translation server URL is empty")
        if (!imageFile.isFile || imageFile.length() == 0L) {
            throw IOException("Source image file missing: ${imageFile.absolutePath}")
        }
        val fileBody = RequestBody.create(MediaType.parse("image/*"), imageFile)
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", imageFile.name, fileBody)
            .build()
        val request = Request.Builder()
            .url("$baseUrl/jobs/$jobId/pages/$pageIndex")
            .post(body)
            .build()
        val call = queueIoClient.newCall(request)
        onCallCreated?.invoke(call)
        call.execute().use { response ->
            val respBody = response.body()?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code()}: $respBody")
            }
            return parsePcJobJson(respBody)
        }
    }

    @Throws(IOException::class)
    fun commitPcJob(
        rawServerUrl: String,
        jobId: String,
        totalPages: Int? = null
    ): PcJobInfo {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) throw IOException("Translation server URL is empty")
        val payload = hashMapOf<String, Any>()
        if (totalPages != null && totalPages > 0) {
            payload["total_pages"] = totalPages
        }
        val request = Request.Builder()
            .url("$baseUrl/jobs/$jobId/commit")
            .post(RequestBody.create(JSON_MEDIA_TYPE, JSON.toJSONString(payload)))
            .build()
        queueIoClient.newCall(request).execute().use { response ->
            val respBody = response.body()?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code()}: $respBody")
            }
            return parsePcJobJson(respBody)
        }
    }

    @Throws(IOException::class)
    fun listPcJobs(rawServerUrl: String): List<PcJobInfo> {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) return emptyList()
        val request = Request.Builder()
            .url("$baseUrl/jobs")
            .get()
            .build()
        queueIoClient.newCall(request).execute().use { response ->
            val respBody = response.body()?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code()}: $respBody")
            }
            return parsePcJobListJson(respBody)
        }
    }

    @Throws(IOException::class)
    fun getPcJob(rawServerUrl: String, jobId: String): PcJobInfo? {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) return null
        val request = Request.Builder()
            .url("$baseUrl/jobs/$jobId")
            .get()
            .build()
        queueIoClient.newCall(request).execute().use { response ->
            if (response.code() == 404) return null
            val respBody = response.body()?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code()}: $respBody")
            }
            return parsePcJobJson(respBody)
        }
    }

    @Throws(IOException::class)
    fun downloadPcJobPage(
        rawServerUrl: String,
        jobId: String,
        pageIndex: Int,
        onCallCreated: ((Call) -> Unit)? = null
    ): PulledPageResponse? {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) throw IOException("Translation server URL is empty")
        val request = Request.Builder()
            .url("$baseUrl/jobs/$jobId/pages/$pageIndex")
            .get()
            .build()
        val call = queueIoClient.newCall(request)
        onCallCreated?.invoke(call)
        call.execute().use { response ->
            if (response.code() == 404) return null
            if (!response.isSuccessful) {
                val err = response.body()?.string().orEmpty()
                throw IOException("HTTP ${response.code()}: $err")
            }
            val bytes = response.body()?.bytes() ?: ByteArray(0)
            if (bytes.isEmpty()) return null
            val isPartial = response.header("X-Is-Partial") == "1"
            return PulledPageResponse(bytes, isPartial)
        }
    }

    fun cancelPcJob(rawServerUrl: String, jobId: String): Boolean {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) return false
        val request = Request.Builder()
            .url("$baseUrl/jobs/$jobId/cancel")
            .post(RequestBody.create(JSON_MEDIA_TYPE, "{}"))
            .build()
        return try {
            queueIoClient.newCall(request).execute().use { it.isSuccessful || it.code() == 404 }
        } catch (_: Exception) {
            false
        }
    }

    fun deletePcJob(rawServerUrl: String, jobId: String): Boolean {
        val baseUrl = normalizeServerUrl(rawServerUrl)
        if (baseUrl.isEmpty()) return false
        val request = Request.Builder()
            .url("$baseUrl/jobs/$jobId")
            .delete()
            .build()
        return try {
            queueIoClient.newCall(request).execute().use { it.isSuccessful || it.code() == 404 }
        } catch (_: Exception) {
            false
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
