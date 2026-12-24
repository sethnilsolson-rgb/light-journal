package com.setholson.journal.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.setholson.journal.model.JournalSettings
import com.setholson.journal.model.TranscriptionProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.UUID

sealed interface TranscriptionResult {
    data class Success(val text: String) : TranscriptionResult
    data class Error(val message: String, val missingKey: Boolean = false) : TranscriptionResult
}

data class StructuredPhotoTranscription(
    val dateIso: String?,
    val title: String,
    val body: String,
)

sealed interface StructuredPhotoTranscriptionResult {
    data class Success(val payload: StructuredPhotoTranscription) : StructuredPhotoTranscriptionResult
    data class Error(val message: String, val missingKey: Boolean = false) : StructuredPhotoTranscriptionResult
}

/**
 * Transcribes voice memos (audio -> text) and physical journal photos (handwriting/print -> text)
 * directly from the Light Phone using the user's own Gemini or OpenAI API key.
 *
 * Uses streaming SSE (`streamGenerateContent?alt=sse`) and low/minimal thinking levels for
 * Gemini 3.5/3.8/4 models so transcription starts returning tokens immediately without timing out.
 */
object TranscriptionService {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val STREAM_READ_TIMEOUT_MS = 45_000
    private const val TEST_READ_TIMEOUT_MS = 20_000
    private const val OPENAI_READ_TIMEOUT_MS = 90_000
    private const val MAX_AUDIO_BYTES = 18 * 1024 * 1024 // 18 MB safe inline limit
    private const val MAX_IMAGE_EDGE = 1440

    private const val AUDIO_PROMPT =
        "Transcribe this voice memo accurately into clean, readable journal prose with proper punctuation and paragraph breaks. Return only the transcribed text with no preamble or commentary."

    private const val IMAGE_PROMPT =
        "Transcribe all handwritten or printed journal text visible in this image accurately, preserving paragraphs and line breaks where natural. Return only the transcribed text with no preamble or commentary."

    private const val STRUCTURED_IMAGE_PROMPT =
        "You are transcribing a photographed physical journal page. Carefully look for any handwritten or printed date on the page (header, margin, corner, or first line).\n" +
            "Return your response in this exact format with no extra commentary or markdown fences:\n" +
            "DATE: YYYY-MM-DD (or UNKNOWN if no date is visible)\n" +
            "TITLE: Short 2-6 word title for this entry (or BLANK if none fits)\n" +
            "TEXT:\n" +
            "<exact transcription of the journal entry preserving natural paragraphs>"

    // Fast, low-latency model priority lists:
    // - gemini-3.5-transcribe: dedicated speech-to-text (zero thinking overhead)
    // - gemini-3.5-flash-lite: ultra-fast multimodal (supports MINIMAL thinking)
    // - gemini-3.8-flash: latest standard Flash (uses LOW thinking)
    // - gemini-4-hydrogen: latest fast Gemini 4 model (uses LOW thinking)
    private val AUDIO_GEMINI_MODELS = listOf(
        "gemini-3.5-transcribe",
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-4-hydrogen",
    )

    private val IMAGE_GEMINI_MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-4-hydrogen",
    )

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
            TranscriptionResult.Error(friendlyNetworkError(err))
        }
    }

    suspend fun transcribeImage(
        file: File,
        settings: JournalSettings,
        prompt: String = IMAGE_PROMPT,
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
                TranscriptionProvider.GEMINI -> transcribeImageGemini(jpegBytes, key, prompt)
                TranscriptionProvider.OPENAI -> transcribeImageOpenAi(jpegBytes, key, prompt)
            }
        }.getOrElse { err ->
            TranscriptionResult.Error(friendlyNetworkError(err))
        }
    }

    /**
     * Transcribes a physical journal photo and extracts any handwritten/printed date and a
     * concise title alongside the full body text for the side-by-side Review Queue.
     */
    suspend fun transcribeJournalPhotoWithDate(
        file: File,
        originalFileName: String,
        settings: JournalSettings,
    ): StructuredPhotoTranscriptionResult {
        return when (val res = transcribeImage(file, settings, prompt = STRUCTURED_IMAGE_PROMPT)) {
            is TranscriptionResult.Success -> {
                val parsed = parseStructuredPhotoResponse(res.text, originalFileName)
                StructuredPhotoTranscriptionResult.Success(parsed)
            }
            is TranscriptionResult.Error -> {
                StructuredPhotoTranscriptionResult.Error(res.message, res.missingKey)
            }
        }
    }

    internal fun parseStructuredPhotoResponse(
        rawResponse: String,
        originalFileName: String = "",
    ): StructuredPhotoTranscription {
        val cleaned = rawResponse
            .trim()
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        var dateIso: String? = null
        var title = ""
        val bodyLines = mutableListOf<String>()
        var inTextSection = false
        var sawStructuredHeader = false

        for (line in cleaned.lines()) {
            val trimmed = line.trim()
            if (!inTextSection) {
                when {
                    trimmed.startsWith("DATE:", ignoreCase = true) -> {
                        sawStructuredHeader = true
                        val valPart = trimmed.substringAfter(':').trim()
                        if (!valPart.equals("UNKNOWN", ignoreCase = true) && !valPart.equals("NONE", ignoreCase = true)) {
                            dateIso = extractDateIsoFromText(valPart)
                        }
                    }
                    trimmed.startsWith("TITLE:", ignoreCase = true) -> {
                        sawStructuredHeader = true
                        val valPart = trimmed.substringAfter(':').trim()
                        if (!valPart.equals("BLANK", ignoreCase = true) && !valPart.equals("NONE", ignoreCase = true)) {
                            title = valPart.trim('"', '\'', ' ')
                        }
                    }
                    trimmed.startsWith("TEXT:", ignoreCase = true) -> {
                        sawStructuredHeader = true
                        inTextSection = true
                        val inline = trimmed.substringAfter(':').trim()
                        if (inline.isNotEmpty()) bodyLines += inline
                    }
                    sawStructuredHeader && trimmed.isEmpty() -> {
                        // Skip blank separator lines between headers and TEXT:
                    }
                    else -> {
                        inTextSection = true
                        bodyLines += line
                    }
                }
            } else {
                bodyLines += line
            }
        }

        val body = bodyLines.joinToString("\n").trim()
        val finalDate = dateIso
            ?: extractDateIsoFromText(body.lines().take(3).joinToString(" "))
            ?: extractDateIsoFromText(originalFileName)

        return StructuredPhotoTranscription(
            dateIso = finalDate,
            title = title,
            body = body.ifBlank { cleaned },
        )
    }

    /**
     * Parses common handwritten / filename date formats into normalized `YYYY-MM-DD`:
     * - `2024-10-14` / `2024/10/14`
     * - `October 14, 2024` / `Oct 14 2024` / `Oct. 14, 24` / `14 Oct 2024`
     * - `10/14/2024` / `10-14-24`
     */
    internal fun extractDateIsoFromText(raw: String): String? {
        if (raw.isBlank()) return null

        // 1. ISO YYYY-MM-DD or YYYY/MM/DD (also matches filenames like 2025-02-19_notebook.jpg)
        Regex("""(?<!\d)((?:19|20)\d{2})[-/.](\d{1,2})[-/.](\d{1,2})(?!\d)""").find(raw)?.let { m ->
            val y = m.groupValues[1].toIntOrNull() ?: return@let
            val mo = m.groupValues[2].toIntOrNull() ?: return@let
            val d = m.groupValues[3].toIntOrNull() ?: return@let
            formatValidIso(y, mo, d)?.let { return it }
        }

        val monthMap = mapOf(
            "jan" to 1, "january" to 1,
            "feb" to 2, "february" to 2,
            "mar" to 3, "march" to 3,
            "apr" to 4, "april" to 4,
            "may" to 5,
            "jun" to 6, "june" to 6,
            "jul" to 7, "july" to 7,
            "aug" to 8, "august" to 8,
            "sep" to 9, "sept" to 9, "september" to 9,
            "oct" to 10, "october" to 10,
            "nov" to 11, "november" to 11,
            "dec" to 12, "december" to 12,
        )
        val monthPattern = monthMap.keys.sortedByDescending { it.length }.joinToString("|")

        // 2. Month D, YYYY (or Month D, YY)
        Regex("""(?<![A-Za-z])($monthPattern)\.?\s+(\d{1,2})(?:st|nd|rd|th)?,?\s+((?:19|20)?\d{2})(?!\d)""", RegexOption.IGNORE_CASE)
            .find(raw)?.let { m ->
                val mo = monthMap[m.groupValues[1].lowercase(Locale.US)] ?: return@let
                val d = m.groupValues[2].toIntOrNull() ?: return@let
                val y = normalizeYear(m.groupValues[3].toIntOrNull() ?: return@let)
                formatValidIso(y, mo, d)?.let { return it }
            }

        // 3. D Month YYYY
        Regex("""(?<!\d)(\d{1,2})(?:st|nd|rd|th)?\s+($monthPattern)\.?,?\s+((?:19|20)?\d{2})(?!\d)""", RegexOption.IGNORE_CASE)
            .find(raw)?.let { m ->
                val d = m.groupValues[1].toIntOrNull() ?: return@let
                val mo = monthMap[m.groupValues[2].lowercase(Locale.US)] ?: return@let
                val y = normalizeYear(m.groupValues[3].toIntOrNull() ?: return@let)
                formatValidIso(y, mo, d)?.let { return it }
            }

        // 4. US M/D/YYYY or M/D/YY
        Regex("""(?<!\d)(\d{1,2})[-/.](\d{1,2})[-/.]((?:19|20)?\d{2})(?!\d)""").find(raw)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull() ?: return@let
            val d = m.groupValues[2].toIntOrNull() ?: return@let
            val y = normalizeYear(m.groupValues[3].toIntOrNull() ?: return@let)
            formatValidIso(y, mo, d)?.let { return it }
        }

        return null
    }

    private fun normalizeYear(rawYear: Int): Int = when {
        rawYear in 1900..2099 -> rawYear
        rawYear in 0..49 -> 2000 + rawYear
        rawYear in 50..99 -> 1900 + rawYear
        else -> rawYear
    }

    private fun formatValidIso(year: Int, month: Int, day: Int): String? {
        if (year !in 1900..2099 || month !in 1..12 || day !in 1..31) return null
        return String.format(Locale.US, "%04d-%02d-%02d", year, month, day)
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
                    val contents = JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", "Reply with OK.")),
                        ),
                    )
                    callGeminiStreamingWithFallback(
                        contents = contents,
                        apiKey = key,
                        primaryModels = IMAGE_GEMINI_MODELS,
                        readTimeoutMs = TEST_READ_TIMEOUT_MS,
                        maxOutputTokens = 16,
                    )
                }
                TranscriptionProvider.OPENAI -> {
                    val conn = (URL("https://api.openai.com/v1/models").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = TEST_READ_TIMEOUT_MS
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
            TranscriptionResult.Error(friendlyNetworkError(err))
        }
    }

    /**
     * Generates a calm, personal weekly reflection from a pre-formatted journal prompt using the
     * user's configured Gemini or OpenAI API key. Only invoked when the user explicitly opts in
     * to AI Weekly Reflection in Settings.
     */
    suspend fun generateWeeklyReflection(
        prompt: String,
        settings: JournalSettings,
    ): TranscriptionResult = withContext(Dispatchers.IO) {
        val key = settings.transcriptionApiKey.trim()
        if (key.isEmpty()) {
            return@withContext TranscriptionResult.Error("No API key set.", missingKey = true)
        }
        val provider = TranscriptionProvider.fromId(settings.transcriptionProvider)
        runCatching {
            when (provider) {
                TranscriptionProvider.GEMINI -> {
                    val contents = JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", prompt)),
                        ),
                    )
                    callGeminiStreamingWithFallback(
                        contents = contents,
                        apiKey = key,
                        primaryModels = IMAGE_GEMINI_MODELS,
                        readTimeoutMs = STREAM_READ_TIMEOUT_MS,
                        maxOutputTokens = 700,
                    )
                }
                TranscriptionProvider.OPENAI -> {
                    generateTextOpenAi(prompt, key)
                }
            }
        }.getOrElse { err ->
            TranscriptionResult.Error(friendlyNetworkError(err))
        }
    }

    private fun generateTextOpenAi(prompt: String, apiKey: String): TranscriptionResult {
        val payload = JSONObject()
            .put("model", "gpt-4o-mini")
            .put("max_tokens", 700)
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", prompt),
                ),
            )
        val url = URL("https://api.openai.com/v1/chat/completions")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = OPENAI_READ_TIMEOUT_MS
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
                    TranscriptionResult.Error("Empty response.")
                }
            }
            return TranscriptionResult.Error(extractApiError(raw, code))
        } finally {
            conn.disconnect()
        }
    }

    // -------------------------------------------------------------------------
    // Gemini REST API (Streaming SSE + Low/Minimal Thinking + Auto-Fallback)
    // -------------------------------------------------------------------------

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
        val contents = JSONArray().put(JSONObject().put("parts", parts))
        return callGeminiStreamingWithFallback(
            contents = contents,
            apiKey = apiKey,
            primaryModels = AUDIO_GEMINI_MODELS,
            readTimeoutMs = STREAM_READ_TIMEOUT_MS,
        )
    }

    private fun transcribeImageGemini(
        jpegBytes: ByteArray,
        apiKey: String,
        prompt: String = IMAGE_PROMPT,
    ): TranscriptionResult {
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", b64),
                ),
            )
        val contents = JSONArray().put(JSONObject().put("parts", parts))
        return callGeminiStreamingWithFallback(
            contents = contents,
            apiKey = apiKey,
            primaryModels = IMAGE_GEMINI_MODELS,
            readTimeoutMs = STREAM_READ_TIMEOUT_MS,
        )
    }

    /**
     * Determines the fastest safe thinking setting for [modelId]:
     * - `transcribe` models: no thinking config needed
     * - `gemini-3.5-flash-lite` / `gemini-3.6-flash`: `thinkingLevel = MINIMAL`
     * - `gemini-3.8-*` / `gemini-4-*`: `thinkingLevel = LOW` (MINIMAL is unsupported on 3.8 Flash)
     * - `gemini-2.5-*`: `thinkingBudget = 0`
     */
    internal fun thinkingSettingForModel(modelId: String): Pair<String, Any>? {
        val lower = modelId.lowercase(Locale.US)
        return when {
            lower.contains("transcribe") -> null
            lower.startsWith("gemini-2.5") -> "thinkingBudget" to 0
            lower.contains("3.5-flash-lite") || lower.contains("3.6-flash") -> "thinkingLevel" to "MINIMAL"
            lower.startsWith("gemini-3") || lower.startsWith("gemini-4") -> "thinkingLevel" to "LOW"
            else -> null
        }
    }

    private fun buildGeminiPayload(
        contents: JSONArray,
        modelId: String,
        maxOutputTokens: Int? = null,
    ): String {
        val root = JSONObject().put("contents", contents)
        val genConfig = JSONObject()
        thinkingSettingForModel(modelId)?.let { (key, value) ->
            genConfig.put("thinkingConfig", JSONObject().put(key, value))
        }
        if (maxOutputTokens != null) {
            genConfig.put("maxOutputTokens", maxOutputTokens)
        }
        if (genConfig.length() > 0) {
            root.put("generationConfig", genConfig)
        }
        return root.toString()
    }

    private fun callGeminiStreamingWithFallback(
        contents: JSONArray,
        apiKey: String,
        primaryModels: List<String>,
        readTimeoutMs: Int,
        maxOutputTokens: Int? = null,
    ): TranscriptionResult {
        val tried = mutableSetOf<String>()
        var lastError = "Gemini request failed."

        fun tryModel(model: String): TranscriptionResult? {
            if (!tried.add(model)) return null
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:streamGenerateContent?alt=sse")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = readTimeoutMs
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            return try {
                val payloadBytes = buildGeminiPayload(contents, model, maxOutputTokens)
                    .toByteArray(Charsets.UTF_8)
                conn.outputStream.use { out -> out.write(payloadBytes) }

                val code = conn.responseCode
                if (code in 200..299) {
                    val sseText = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val transcript = parseGeminiSseStream(sseText)
                    if (transcript.isNotBlank()) {
                        TranscriptionResult.Success(transcript)
                    } else {
                        lastError = "No text detected."
                        null
                    }
                } else {
                    val raw = readBody(conn)
                    lastError = extractApiError(raw, code)
                    // Invalid key -> fail immediately instead of trying more models
                    if (code == 401 || code == 403) {
                        TranscriptionResult.Error(lastError)
                    } else {
                        null
                    }
                }
            } catch (e: SocketTimeoutException) {
                lastError = "Timed out on $model — trying next model…"
                null
            } catch (e: Exception) {
                lastError = friendlyNetworkError(e)
                null
            } finally {
                conn.disconnect()
            }
        }

        // 1. Try fast prioritized models first
        for (model in primaryModels) {
            tryModel(model)?.let { return it }
        }

        // 2. Dynamically discover newest available Gemini models for this API key
        val discovered = discoverGeminiModels(apiKey)
        for (model in discovered.take(3)) {
            tryModel(model)?.let { return it }
        }

        return TranscriptionResult.Error(
            if (lastError.contains("trying next model")) {
                "Request timed out. Check Wi-Fi or try a shorter clip."
            } else {
                lastError
            },
        )
    }

    private fun discoverGeminiModels(apiKey: String): List<String> = runCatching {
        val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = 15_000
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
            if (lower.contains("embedding") || lower.contains("tts") || lower.contains("imagen") ||
                lower.contains("image") || lower.contains("robotics") || lower.contains("computer-use") ||
                lower.contains("live") || lower.contains("omni")
            ) {
                continue
            }

            val match = versionRegex.find(lower)
            val major = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val minor = match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
            val tierScore = when {
                lower.contains("hydrogen") -> 4
                lower.contains("flash-lite") -> 3
                lower.contains("flash") -> 3
                lower.contains("transcribe") -> 2
                lower.contains("pro") || lower.contains("neon") || lower.contains("carbon") -> 1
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

    /**
     * Parses a Server-Sent Events (`alt=sse`) stream from `streamGenerateContent` (or falls back
     * to plain JSON if the server returned a single JSON object), skipping any internal `"thought": true` parts.
     */
    internal fun parseGeminiSseStream(rawStream: String): String {
        val sb = StringBuilder()
        var foundSseData = false
        for (line in rawStream.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("data:")) {
                foundSseData = true
                val jsonChunk = trimmed.removePrefix("data:").trim()
                if (jsonChunk.isEmpty() || jsonChunk == "[DONE]") continue
                val chunkText = parseGeminiText(jsonChunk)
                if (chunkText.isNotEmpty()) {
                    sb.append(chunkText)
                }
            }
        }
        val result = if (foundSseData) sb.toString() else parseGeminiText(rawStream)
        return result.trim()
    }

    internal fun parseGeminiText(rawJson: String): String {
        val root = runCatching { Json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return ""
        val candidates = runCatching { root["candidates"]?.jsonArray }.getOrNull() ?: return ""
        if (candidates.isEmpty()) return ""
        val parts = runCatching {
            candidates[0].jsonObject["content"]?.jsonObject?.get("parts")?.jsonArray
        }.getOrNull() ?: return ""

        val sb = StringBuilder()
        for (elem in parts) {
            val part = runCatching { elem.jsonObject }.getOrNull() ?: continue
            // Never leak internal Gemini reasoning tokens into the journal entry
            val isThought = runCatching { part["thought"]?.jsonPrimitive?.booleanOrNull }.getOrNull() == true
            if (isThought) continue
            val t = runCatching { part["text"]?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()
            if (t.isNotEmpty()) {
                sb.append(t)
            }
        }
        return sb.toString()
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
            readTimeout = OPENAI_READ_TIMEOUT_MS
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

    private fun transcribeImageOpenAi(
        jpegBytes: ByteArray,
        apiKey: String,
        prompt: String = IMAGE_PROMPT,
    ): TranscriptionResult {
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val contentArr = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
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
            readTimeout = OPENAI_READ_TIMEOUT_MS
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
        val root = runCatching { Json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return ""
        val choices = runCatching { root["choices"]?.jsonArray }.getOrNull() ?: return ""
        if (choices.isEmpty()) return ""
        return runCatching {
            choices[0].jsonObject["message"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.trim().orEmpty()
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
            bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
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

    private fun friendlyNetworkError(err: Throwable): String = when (err) {
        is SocketTimeoutException -> "Request timed out. Check Wi-Fi or try again."
        else -> err.message?.take(120) ?: "Transcription failed."
    }

    private fun extractApiError(rawBody: String, statusCode: Int): String {
        val parsed = runCatching {
            val root = Json.parseToJsonElement(rawBody).jsonObject
            root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty()
        }.getOrDefault("")
        return when {
            statusCode == 401 || statusCode == 403 -> "Invalid API key."
            statusCode == 429 -> "Rate limit reached — try again shortly."
            parsed.isNotBlank() -> parsed.take(120)
            else -> "HTTP $statusCode"
        }
    }
}
