package com.setholson.journal.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.setholson.journal.model.JournalSettings
import com.setholson.journal.model.TranscriptionProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID

sealed interface TranscriptionResult {
    data class Success(val text: String) : TranscriptionResult
    data class Error(val message: String, val missingKey: Boolean = false) : TranscriptionResult
}

/**
 * Transcribes voice memos (audio -> text) and physical journal photos (handwriting/print -> text)
 * directly from the Light Phone using the user's own Gemini or OpenAI API key.
 * Zero extra dependencies (pure HttpURLConnection + Android JSONObject).
 */
object TranscriptionService {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 90_000
    private const val MAX_AUDIO_BYTES = 18 * 1024 * 1024 // 18 MB safe inline limit
    private const val MAX_IMAGE_EDGE = 1600

    private const val AUDIO_PROMPT =
        "Transcribe this voice memo accurately into clean, readable journal prose with proper punctuation and paragraph breaks. Return only the transcribed text with no preamble or commentary."

    private const val IMAGE_PROMPT =
        "Transcribe all handwritten or printed journal text visible in this image accurately, preserving paragraphs and line breaks where natural. Return only the transcribed text with no preamble or commentary."

    fun isConfigured(settings: JournalSettings): Boolean =
        settings.transcriptionApiKey.trim().isNotEmpty()

    fun maskApiKey(apiKey: String): String {
        val k = apiKey.trim()
        if (k.isEmpty()) return "Not set"
        if (k.length <= 8) return "••••"
        return "${k.take(4)}…${k.takeLast(4)}"
    }

    fun mergeTranscriptIntoBody(existingBody: String, transcript: String): String {
        val clean = transcript.trim()
        if (clean.isEmpty()) return existingBody
        val current = existingBody.trimEnd()
        return if (current.isEmpty()) clean else "$current\n\n$clean"
    }

    suspend fun transcribeAudio(
        file: File,
        settings: JournalSettings,
    ): TranscriptionResult = withContext(Dispatchers.IO) {
        val key = settings.transcriptionApiKey.trim()
        if (key.isEmpty()) {
            return@withContext TranscriptionResult.Error(
                message = "Add a Gemini or OpenAI key via Import (Wi-Fi) or Settings.",
                missingKey = true,
            )
        }
        if (!file.exists() || file.length() <= 0L) {
            return@withContext TranscriptionResult.Error("Audio file not found.")
        }
        if (file.length() > MAX_AUDIO_BYTES) {
            return@withContext TranscriptionResult.Error("Audio file too large (max 18 MB).")
        }

        val provider = TranscriptionProvider.fromId(settings.transcriptionProvider)
        runCatching {
            when (provider) {
                TranscriptionProvider.GEMINI -> transcribeAudioGemini(file, key)
                TranscriptionProvider.OPENAI -> transcribeAudioOpenAi(file, key)
            }
        }.getOrElse { err ->
            TranscriptionResult.Error(err.message ?: "Transcription failed.")
        }
    }

    suspend fun transcribeImage(
        file: File,
        settings: JournalSettings,
    ): TranscriptionResult = withContext(Dispatchers.IO) {
        val key = settings.transcriptionApiKey.trim()
        if (key.isEmpty()) {
            return@withContext TranscriptionResult.Error(
                message = "Add a Gemini or OpenAI key via Import (Wi-Fi) or Settings.",
                missingKey = true,
            )
        }
        if (!file.exists() || file.length() <= 0L) {
            return@withContext TranscriptionResult.Error("Image file not found.")
        }

        val jpegBytes = prepareImageJpegBytes(file)
            ?: return@withContext TranscriptionResult.Error("Could not read image.")

        val provider = TranscriptionProvider.fromId(settings.transcriptionProvider)
        runCatching {
            when (provider) {
                TranscriptionProvider.GEMINI -> transcribeImageGemini(jpegBytes, key)
                TranscriptionProvider.OPENAI -> transcribeImageOpenAi(jpegBytes, key)
            }
        }.getOrElse { err ->
            TranscriptionResult.Error(err.message ?: "Transcription failed.")
        }
    }

    suspend fun testConnection(
        provider: TranscriptionProvider,
        apiKey: String,
    ): TranscriptionResult = withContext(Dispatchers.IO) {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            return@withContext TranscriptionResult.Error("No API key set.", missingKey = true)
        }
        runCatching {
            when (provider) {
                TranscriptionProvider.GEMINI -> {
                    val body = JSONObject().put(
                        "contents",
                        JSONArray().put(
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", "Reply with OK.")),
                            ),
                        ),
                    )
                    callGeminiWithFallback(body, key)
                }
                TranscriptionProvider.OPENAI -> {
                    val conn = (URL("https://api.openai.com/v1/models").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = 20_000
                        setRequestProperty("Authorization", "Bearer $key")
                    }
                    try {
                        val code = conn.responseCode
                        if (code in 200..299) {
                            TranscriptionResult.Success("OpenAI connected")
                        } else {
                            TranscriptionResult.Error(extractApiError(readBody(conn), code))
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
            }
        }.getOrElse { err ->
            TranscriptionResult.Error(err.message ?: "Connection failed.")
        }
    }

    // -------------------------------------------------------------------------
    // Gemini REST API (gemini-3.8-flash primary + live model discovery fallback)
    // -------------------------------------------------------------------------

    private val PRIMARY_GEMINI_MODELS = listOf(
        "gemini-3.8-flash",
        "gemini-3.8-flash-lite",
    )

    private fun transcribeAudioGemini(file: File, apiKey: String): TranscriptionResult {
        val mime = audioMimeType(file.name)
        val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        val parts = JSONArray()
            .put(JSONObject().put("text", AUDIO_PROMPT))
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", mime)
                        .put("data", b64),
                ),
            )
        val body = JSONObject().put(
            "contents",
            JSONArray().put(JSONObject().put("parts", parts)),
        )
        return callGeminiWithFallback(body, apiKey)
    }

    private fun transcribeImageGemini(jpegBytes: ByteArray, apiKey: String): TranscriptionResult {
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val parts = JSONArray()
            .put(JSONObject().put("text", IMAGE_PROMPT))
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", b64),
                ),
            )
        val body = JSONObject().put(
            "contents",
            JSONArray().put(JSONObject().put("parts", parts)),
        )
        return callGeminiWithFallback(body, apiKey)
    }

    private fun callGeminiWithFallback(payload: JSONObject, apiKey: String): TranscriptionResult {
        val tried = mutableSetOf<String>()
        var lastError = "Gemini request failed."

        fun tryModel(model: String): TranscriptionResult? {
            if (!tried.add(model)) return null
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            try {
                conn.outputStream.use { out ->
                    out.write(payload.toString().toByteArray(Charsets.UTF_8))
                }
                val code = conn.responseCode
                val raw = readBody(conn)
                if (code in 200..299) {
                    val text = parseGeminiText(raw)
                    return if (text.isNotBlank()) {
                        TranscriptionResult.Success(text)
                    } else {
                        TranscriptionResult.Error("No text detected.")
                    }
                }
                lastError = extractApiError(raw, code)
                if (code == 401 || code == 403) {
                    return TranscriptionResult.Error(lastError)
                }
                return null
            } finally {
                conn.disconnect()
            }
        }

        // 1. Try current Gemini 3.8 Flash models first
        for (model in PRIMARY_GEMINI_MODELS) {
            tryModel(model)?.let { return it }
        }

        // 2. Dynamically discover newest available Gemini Flash models for this API key
        val discovered = discoverGeminiModels(apiKey)
        for (model in discovered.take(4)) {
            tryModel(model)?.let { return it }
        }

        return TranscriptionResult.Error(lastError)
    }

    private fun discoverGeminiModels(apiKey: String): List<String> = runCatching {
        val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = 20_000
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching emptyList()
            selectBestGeminiModels(readBody(conn))
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(emptyList())

    internal fun selectBestGeminiModels(modelsJson: String): List<String> {
        val root = runCatching { Json.parseToJsonElement(modelsJson).jsonObject }.getOrNull() ?: return emptyList()
        val arr = runCatching { root["models"]?.jsonArray }.getOrNull() ?: return emptyList()
        val versionRegex = Regex("""gemini-(\d+)(?:\.(\d+))?""")

        data class Candidate(
            val id: String,
            val major: Int,
            val minor: Int,
            val tierScore: Int,
            val stabilityScore: Int,
        )

        val candidates = mutableListOf<Candidate>()
        for (elem in arr) {
            val obj = runCatching { elem.jsonObject }.getOrNull() ?: continue
            val fullName = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val id = fullName.removePrefix("models/").trim()
            if (id.isEmpty() || !id.startsWith("gemini-")) continue

            val methods = runCatching { obj["supportedGenerationMethods"]?.jsonArray }.getOrNull()
            val supportsGenerate = methods?.any { m ->
                runCatching { m.jsonPrimitive.contentOrNull }.getOrNull() == "generateContent"
            } == true
            if (!supportsGenerate) continue

            val lower = id.lowercase(Locale.US)
            // Skip specialized non-transcription variants
            if (lower.contains("embedding") || lower.contains("tts") || lower.contains("imagen") ||
                lower.contains("image") || lower.contains("robotics") || lower.contains("computer-use")
            ) {
                continue
            }

            val match = versionRegex.find(lower)
            val major = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val minor = match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
            val tierScore = when {
                lower.contains("flash") && !lower.contains("lite") -> 3
                lower.contains("flash-lite") -> 2
                lower.contains("pro") -> 1
                else -> 0
            }
            val stabilityScore = when {
                lower.contains("exp") -> 0
                lower.contains("preview") -> 1
                else -> 2
            }
            candidates += Candidate(id, major, minor, tierScore, stabilityScore)
        }

        return candidates
            .sortedWith(
                compareByDescending<Candidate> { it.major }
                    .thenByDescending { it.minor }
                    .thenByDescending { it.tierScore }
                    .thenByDescending { it.stabilityScore }
                    .thenBy { it.id.length },
            )
            .map { it.id }
    }

    internal fun parseGeminiText(rawJson: String): String {
        val root = JSONObject(rawJson)
        val candidates = root.optJSONArray("candidates") ?: return ""
        if (candidates.length() == 0) return ""
        val parts = candidates.getJSONObject(0)
            .optJSONObject("content")
            ?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val t = part.optString("text", "")
            if (t.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(t)
            }
        }
        return sb.toString().trim()
    }

    // -------------------------------------------------------------------------
    // OpenAI REST API (whisper-1 for audio, gpt-4o-mini for handwriting OCR)
    // -------------------------------------------------------------------------

    private fun transcribeAudioOpenAi(file: File, apiKey: String): TranscriptionResult {
        val boundary = "----LightJournalBoundary${UUID.randomUUID().toString().replace("-", "")}"
        val mime = audioMimeType(file.name)
        val url = URL("https://api.openai.com/v1/audio/transcriptions")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        try {
            conn.outputStream.use { out ->
                fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.UTF_8))
                writeAscii("--$boundary\r\n")
                writeAscii("Content-Disposition: form-data; name=\"model\"\r\n\r\n")
                writeAscii("whisper-1\r\n")

                writeAscii("--$boundary\r\n")
                writeAscii("Content-Disposition: form-data; name=\"file\"; filename=\"${file.name}\"\r\n")
                writeAscii("Content-Type: $mime\r\n\r\n")
                out.write(file.readBytes())
                writeAscii("\r\n--$boundary--\r\n")
            }
            val code = conn.responseCode
            val raw = readBody(conn)
            if (code in 200..299) {
                val text = JSONObject(raw).optString("text", "").trim()
                return if (text.isNotBlank()) {
                    TranscriptionResult.Success(text)
                } else {
                    TranscriptionResult.Error("No speech detected.")
                }
            }
            return TranscriptionResult.Error(extractApiError(raw, code))
        } finally {
            conn.disconnect()
        }
    }

    private fun transcribeImageOpenAi(jpegBytes: ByteArray, apiKey: String): TranscriptionResult {
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val contentArr = JSONArray()
            .put(JSONObject().put("type", "text").put("text", IMAGE_PROMPT))
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64")),
            )
        val payload = JSONObject()
            .put("model", "gpt-4o-mini")
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", contentArr),
                ),
            )

        val url = URL("https://api.openai.com/v1/chat/completions")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            conn.outputStream.use { out ->
                out.write(payload.toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            val raw = readBody(conn)
            if (code in 200..299) {
                val text = parseOpenAiText(raw)
                return if (text.isNotBlank()) {
                    TranscriptionResult.Success(text)
                } else {
                    TranscriptionResult.Error("No text detected.")
                }
            }
            return TranscriptionResult.Error(extractApiError(raw, code))
        } finally {
            conn.disconnect()
        }
    }

    internal fun parseOpenAiText(rawJson: String): String {
        val root = JSONObject(rawJson)
        val choices = root.optJSONArray("choices") ?: return ""
        if (choices.length() == 0) return ""
        return choices.getJSONObject(0)
            .optJSONObject("message")
            ?.optString("content", "")
            ?.trim()
            .orEmpty()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun prepareImageJpegBytes(file: File): ByteArray? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching file.readBytes()

        var sample = 1
        while (bounds.outWidth / sample > MAX_IMAGE_EDGE || bounds.outHeight / sample > MAX_IMAGE_EDGE) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return@runCatching file.readBytes()
        try {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
            out.toByteArray()
        } finally {
            bmp.recycle()
        }
    }.getOrNull()

    internal fun audioMimeType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
        "m4a", "mp4" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        "ogg", "opus" -> "audio/ogg"
        "flac" -> "audio/flac"
        "3gp" -> "audio/3gpp"
        "webm" -> "audio/webm"
        else -> "audio/mp4"
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = runCatching {
            if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        }.getOrNull() ?: return ""
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun extractApiError(rawBody: String, statusCode: Int): String {
        val parsed = runCatching {
            JSONObject(rawBody).optJSONObject("error")?.optString("message", "").orEmpty()
        }.getOrDefault("")
        return when {
            statusCode == 401 || statusCode == 403 -> "Invalid API key."
            statusCode == 429 -> "Rate limit reached — try again shortly."
            parsed.isNotBlank() -> parsed.take(120)
            else -> "HTTP $statusCode"
        }
    }
}
