package com.setholson.journal.data

import android.util.Base64
import com.setholson.journal.model.JournalEntry
import com.setholson.journal.model.JournalMood
import com.setholson.journal.model.JournalSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Calendar
import java.util.Locale
import java.util.UUID

@Serializable
data class JournalGitHubSyncSummary(
    val pulled: Int = 0,
    val pushed: Int = 0,
    val deletedRemote: Int = 0,
    val deletedLocal: Int = 0,
    val conflicts: Int = 0,
) {
    fun toShortLine(): String {
        val parts = buildList {
            if (pulled > 0) add("↓$pulled")
            if (pushed > 0) add("↑$pushed")
            if (deletedLocal > 0 || deletedRemote > 0) add("×${deletedLocal + deletedRemote}")
            if (conflicts > 0) add("${conflicts} conflict${if (conflicts == 1) "" else "s"}")
        }
        return if (parts.isEmpty()) "Up to date" else "Synced (${parts.joinToString(" · ")})"
    }
}

@Serializable
private data class TrackedJournalFile(
    val blobSha: String = "",
    val externalId: String = "",
    val localBlobSha: String = "",
)

@Serializable
private data class JournalSyncManifest(
    val files: Map<String, TrackedJournalFile> = emptyMap(),
)

@Serializable
private data class GitTreeResponse(
    val tree: List<GitTreeEntry> = emptyList(),
)

@Serializable
private data class GitTreeEntry(
    val path: String = "",
    val type: String = "",
    val sha: String = "",
)

@Serializable
private data class GitHubContentResponse(
    val content: String = "",
    val sha: String = "",
    val encoding: String = "",
)

@Serializable
private data class GitHubPutRequest(
    val message: String,
    val content: String,
    val branch: String,
    val sha: String? = null,
)

@Serializable
private data class GitHubDeleteRequest(
    val message: String,
    val sha: String,
    val branch: String,
)

@Serializable
private data class GitHubPutResponse(
    val content: GitHubPutContent? = null,
)

@Serializable
private data class GitHubPutContent(
    val sha: String = "",
)

/**
 * Two-way Journal sync against a user-owned private GitHub repository over cellular or Wi-Fi.
 *
 * Every journal entry is stored as a human-readable Markdown file with YAML frontmatter under
 * `<folder>/YYYY-MM-DD_<id>.md` (default folder: `entries/`), compatible with both Obsidian and
 * the Light Web Editor (`light-web-editor`).
 *
 * Uses Git's exact blob SHA-1 so unchanged entries transfer zero bytes. If both sides edit the
 * same entry independently, the remote copy is preserved as a separate `(Conflict)` entry so no
 * words are ever lost.
 */
object JournalGitHubSync {

    private const val MANIFEST_FILE = "github_sync_manifest.json"
    private const val AUTO_SYNC_MIN_INTERVAL_MS = 2L * 60L * 1000L

    private val syncMutex = Mutex()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        prettyPrint = false
    }

    fun sanitizeToken(raw: String): String {
        var cleaned = raw.trim()
        // Strip surrounding quotes if pasted from JSON/notes
        if (cleaned.length >= 2 &&
            ((cleaned.startsWith('"') && cleaned.endsWith('"')) ||
                (cleaned.startsWith('\'') && cleaned.endsWith('\'')))
        ) {
            cleaned = cleaned.substring(1, cleaned.length - 1).trim()
        }
        // Strip accidental "Bearer " or "token " prefix
        cleaned = cleaned.replace(Regex("^(?i)(bearer|token)\\s+"), "")
        // Remove any whitespace, line breaks, or invisible zero-width characters
        return cleaned.replace(Regex("[\\s\\u200B-\\u200D\\uFEFF]+"), "")
    }

    fun isConfigured(settings: JournalSettings): Boolean {
        val slug = normalizeRepoSlug(settings.githubRepo)
        return slug.count { it == '/' } == 1 &&
            slug.substringBefore('/').isNotBlank() &&
            slug.substringAfter('/').isNotBlank() &&
            sanitizeToken(settings.githubToken).isNotEmpty()
    }

    fun shouldAutoSync(settings: JournalSettings, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!settings.githubAutoSync || !isConfigured(settings)) return false
        return (nowMs - settings.githubLastSyncEpochMs) >= AUTO_SYNC_MIN_INTERVAL_MS
    }

    /**
     * Triggers a quiet background 2-way sync after a local save/edit/star/delete when auto-sync
     * is enabled, serialized via [syncMutex] so concurrent edits never collide on GitHub.
     */
    fun triggerBackgroundSync(repository: JournalRepository) {
        backgroundScope.launch {
            runCatching {
                val settings = repository.getSettings()
                if (settings.githubAutoSync && isConfigured(settings)) {
                    sync(repository, settings)
                }
            }
        }
    }

    fun normalizeRepoSlug(raw: String): String =
        raw.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removeSuffix(".git")
            .trim('/')

    fun maskToken(token: String): String {
        val t = sanitizeToken(token)
        if (t.length <= 8) return if (t.isEmpty()) "" else "••••"
        return "${t.take(4)}…${t.takeLast(4)}"
    }

    fun gitBlobSha(bytes: ByteArray): String {
        val header = "blob ${bytes.size}\u0000".toByteArray(Charsets.UTF_8)
        val md = MessageDigest.getInstance("SHA-1")
        md.update(header)
        md.update(bytes)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun stableExternalId(existing: String): String =
        existing.trim().ifBlank { "lj-${UUID.randomUUID().toString().take(8)}" }

    fun relativePathForEntry(entry: JournalEntry, externalId: String): String {
        val dateStr = String.format(Locale.US, "%04d-%02d-%02d", entry.year, entry.month, entry.dayOfMonth)
        val safeId = externalId
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9_-]"), "-")
            .trim('-')
            .take(36)
            .ifBlank { "entry-${entry.id}" }
        return "${dateStr}_${safeId}.md"
    }

    fun uniqueRelativePathForEntry(
        entry: JournalEntry,
        externalId: String,
        usedPaths: Set<String>,
    ): String {
        val base = relativePathForEntry(entry, externalId)
        if (base !in usedPaths) return base
        val stem = base.removeSuffix(".md")
        val idCandidate = "${stem}-e${entry.id}.md"
        if (idCandidate !in usedPaths) return idCandidate
        var idx = 2
        while ("${stem}-${idx}.md" in usedPaths) idx++
        return "${stem}-${idx}.md"
    }

    /**
     * Deterministic Markdown + YAML frontmatter serializer shared identically with
     * `light-web-editor/index.html`.
     */
    fun formatEntryMarkdown(entry: JournalEntry, externalId: String = entry.externalId): String {
        val dateIso = String.format(Locale.US, "%04d-%02d-%02d", entry.year, entry.month, entry.dayOfMonth)
        val cleanId = stableExternalId(externalId)
        val cleanTags = entry.tags
            .map { it.trim().replace(",", "").replace("[", "").replace("]", "") }
            .filter { it.isNotBlank() }

        return buildString {
            append("---\n")
            append("id: ").append(yamlScalar(cleanId)).append('\n')
            if (entry.title.isNotBlank()) {
                append("title: ").append(yamlScalar(entry.title.trim())).append('\n')
            }
            append("date: ").append(dateIso).append('\n')
            append("created_at: ").append(entry.createdAtEpochMs).append('\n')
            append("updated_at: ").append(entry.updatedAtEpochMs).append('\n')
            if (entry.mood != JournalMood.NONE) {
                append("mood: ").append(entry.mood.name).append('\n')
            }
            if (cleanTags.isNotEmpty()) {
                append("tags: [").append(cleanTags.joinToString(", ")).append("]\n")
            }
            if (entry.locationName.isNotBlank()) {
                append("location: ").append(yamlScalar(entry.locationName.trim())).append('\n')
            }
            if (entry.weatherSummary.isNotBlank()) {
                append("weather: ").append(yamlScalar(entry.weatherSummary.trim())).append('\n')
            }
            if (entry.circumstances.isNotBlank()) {
                append("circumstances: ").append(yamlScalar(entry.circumstances.trim())).append('\n')
            }
            if (entry.promptUsed.isNotBlank()) {
                append("prompt: ").append(yamlScalar(entry.promptUsed.trim())).append('\n')
            }
            if (entry.starred) {
                append("starred: true\n")
            }
            if (entry.sourceApp.isNotBlank() && entry.sourceApp != "Light Journal") {
                append("source: ").append(yamlScalar(entry.sourceApp.trim())).append('\n')
            }
            append("---\n\n")
            append(entry.body.replace("\r\n", "\n").trimEnd())
            append('\n')
        }
    }

    /**
     * Parses a YAML-frontmatter Markdown journal file (or a plain `.md` file created outside
     * Light Journal) into a [JournalEntry], preserving local photo/audio attachments when updating
     * an [existingEntry].
     */
    fun parseEntryMarkdown(
        relPath: String,
        rawContent: String,
        existingEntry: JournalEntry? = null,
    ): JournalEntry {
        val normalized = rawContent.replace("\r\n", "\n")
        val meta = LinkedHashMap<String, String>()
        var body = normalized

        if (normalized.startsWith("---\n")) {
            val endIdx = normalized.indexOf("\n---", startIndex = 4)
            if (endIdx > 0) {
                val fmBlock = normalized.substring(4, endIdx)
                for (line in fmBlock.lines()) {
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val key = line.substring(0, colon).trim().lowercase(Locale.US)
                    val value = unquoteYaml(line.substring(colon + 1).trim())
                    meta[key] = value
                }
                body = normalized.substring(endIdx + 4).trimStart('\n')
            }
        }

        val fileStem = relPath.substringAfterLast('/').substringBeforeLast('.')
        val extId = meta["id"].orEmpty().ifBlank {
            existingEntry?.externalId?.ifBlank { null } ?: "gh:$fileStem"
        }

        var title = meta["title"].orEmpty()
        var cleanBody = body.trimEnd()
        if (title.isBlank() && cleanBody.startsWith("# ")) {
            val firstLine = cleanBody.lineSequence().first().removePrefix("# ").trim()
            if (firstLine.isNotBlank()) {
                title = firstLine
                cleanBody = cleanBody.substringAfter('\n', "").trimStart('\n')
            }
        }
        if (title.isBlank()) {
            val stemNoDate = fileStem.replace(Regex("^\\d{4}[-_]\\d{2}[-_]\\d{2}[_-]?"), "")
            title = if (stemNoDate.isNotBlank() && !stemNoDate.startsWith("lj-")) {
                stemNoDate.replace('-', ' ').replace('_', ' ').trim()
            } else {
                ""
            }
        }

        val dateIso = meta["date"].orEmpty().ifBlank {
            Regex("(\\d{4}-\\d{2}-\\d{2})").find(fileStem)?.groupValues?.get(1).orEmpty()
        }
        val parsedYmd = Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})$""").matchEntire(dateIso.trim())?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            if (y != null && mo != null && d != null && mo in 1..12 && d in 1..31) Triple(y, mo, d) else null
        }
        val createdFromMeta = meta["created_at"]?.toLongOrNull()?.takeIf { it > 0L }
        val createdEpoch = when {
            parsedYmd != null -> {
                val (y, mo, d) = parsedYmd
                val metaMatchesYmd = createdFromMeta != null && Calendar.getInstance().run {
                    timeInMillis = createdFromMeta
                    get(Calendar.YEAR) == y && get(Calendar.MONTH) + 1 == mo && get(Calendar.DAY_OF_MONTH) == d
                }
                if (metaMatchesYmd) {
                    createdFromMeta!!
                } else {
                    // Preserve time-of-day from created_at if present, but honor explicit YAML `date:`
                    val baseTime = createdFromMeta ?: existingEntry?.createdAtEpochMs
                    Calendar.getInstance().apply {
                        if (baseTime != null && baseTime > 0L) {
                            timeInMillis = baseTime
                        } else {
                            set(Calendar.HOUR_OF_DAY, 12)
                            set(Calendar.MINUTE, 0)
                            set(Calendar.SECOND, 0)
                            set(Calendar.MILLISECOND, 0)
                        }
                        set(Calendar.YEAR, y)
                        set(Calendar.MONTH, mo - 1)
                        set(Calendar.DAY_OF_MONTH, d)
                    }.timeInMillis
                }
            }
            createdFromMeta != null -> createdFromMeta
            dateIso.isNotBlank() -> JournalImportParser.parseDateIsoToEpoch(dateIso) ?: System.currentTimeMillis()
            existingEntry != null -> existingEntry.createdAtEpochMs
            else -> System.currentTimeMillis()
        }
        val updatedEpoch = meta["updated_at"]?.toLongOrNull()?.takeIf { it > 0L }
            ?: System.currentTimeMillis()

        val cal = Calendar.getInstance().apply { timeInMillis = createdEpoch }
        val finalYear = parsedYmd?.first ?: cal.get(Calendar.YEAR)
        val finalMonth = parsedYmd?.second ?: (cal.get(Calendar.MONTH) + 1)
        val finalDay = parsedYmd?.third ?: cal.get(Calendar.DAY_OF_MONTH)

        val mood = meta["mood"]?.let { raw ->
            JournalMood.entries.firstOrNull {
                it.name.equals(raw, ignoreCase = true) || it.label.equals(raw, ignoreCase = true)
            }
        } ?: JournalMood.NONE

        val tags = parseYamlTags(meta["tags"].orEmpty())
        val starred = meta["starred"]?.equals("true", ignoreCase = true) == true
        val location = meta["location"].orEmpty()
        val weather = meta["weather"].orEmpty()
        val circumstances = meta["circumstances"].orEmpty()
        val promptUsed = meta["prompt"].orEmpty().ifBlank { existingEntry?.promptUsed.orEmpty() }
        val sourceApp = meta["source"].orEmpty().ifBlank { existingEntry?.sourceApp ?: "Light Journal" }

        return JournalEntry(
            id = existingEntry?.id ?: 0L,
            externalId = extId,
            createdAtEpochMs = createdEpoch,
            updatedAtEpochMs = updatedEpoch,
            year = finalYear,
            month = finalMonth,
            dayOfMonth = finalDay,
            title = title,
            body = cleanBody,
            promptUsed = promptUsed,
            mood = mood,
            tags = tags,
            locationName = location,
            weatherSummary = weather,
            circumstances = circumstances,
            photoFiles = existingEntry?.photoFiles.orEmpty(),
            audioFiles = existingEntry?.audioFiles.orEmpty(),
            starred = starred,
            sourceApp = sourceApp,
        )
    }

    suspend fun sync(
        repository: JournalRepository,
        settings: JournalSettings,
    ): Result<JournalGitHubSyncSummary> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val result = runCatching {
                val repoSlug = normalizeRepoSlug(settings.githubRepo)
                require(repoSlug.count { it == '/' } == 1) { "Use owner/repo format (e.g. seth/my-journal)" }
                val token = sanitizeToken(settings.githubToken)
                require(token.isNotEmpty()) { "Missing GitHub Personal Access Token" }
                val branch = settings.githubBranch.trim().ifEmpty { "main" }
                val prefix = settings.githubFolder.trim().trim('/')
                    .let { if (it.isEmpty()) "" else "$it/" }

                val manifestFile = File(repository.rootFilesDir, MANIFEST_FILE)
                val tracked = loadManifest(manifestFile).files.toMutableMap()

                // Map externalId -> previously tracked relPath so edits keep the same filename on GitHub
                val extIdToTrackedPath = mutableMapOf<String, String>()
                tracked.forEach { (rel, meta) ->
                    if (meta.externalId.isNotBlank()) extIdToTrackedPath[meta.externalId] = rel
                }

                // Ensure every local entry has a stable externalId WITHOUT running N backup-mirror rewrites
                val rawLocalEntries = repository.getAllEntries()
                val localByPath = LinkedHashMap<String, Pair<JournalEntry, ByteArray>>()
                var localModified = false
                for (entry in rawLocalEntries) {
                    val assigned = if (entry.externalId.isBlank()) {
                        val withId = entry.copy(externalId = stableExternalId(""))
                        repository.upsertSyncedEntry(withId, syncMirror = false)
                        localModified = true
                        withId
                    } else {
                        entry
                    }
                    val preferredPath = extIdToTrackedPath[assigned.externalId]
                    val relPath = if (preferredPath != null && preferredPath !in localByPath) {
                        preferredPath
                    } else {
                        uniqueRelativePathForEntry(assigned, assigned.externalId, localByPath.keys)
                    }
                    val mdBytes = formatEntryMarkdown(assigned, assigned.externalId).toByteArray(Charsets.UTF_8)
                    localByPath[relPath] = assigned to mdBytes
                }

                // 1. Fetch remote tree in one fast request
                val remoteTree = fetchRemoteMarkdownTree(repoSlug, branch, prefix, token)
                val localShas = localByPath.mapValues { (_, pair) -> gitBlobSha(pair.second) }

                val allPaths = LinkedHashSet<String>().apply {
                    addAll(remoteTree.keys)
                    addAll(localByPath.keys)
                    addAll(tracked.keys)
                }

                var pulled = 0
                var pushed = 0
                var deletedRemote = 0
                var deletedLocal = 0
                var conflicts = 0
                var manifestDirty = false

                try {
                    for (relPath in allPaths) {
                        val remoteSha = remoteTree[relPath]
                        val localPair = localByPath[relPath]
                        val localSha = localShas[relPath]
                        val prev = tracked[relPath]
                        val lastRemoteSha = prev?.blobSha
                        val lastLocalSha = prev?.localBlobSha?.ifBlank { prev.blobSha }
                        val remoteFullPath = "$prefix$relPath"

                        when {
                            // Identical on both sides
                            remoteSha != null && localPair != null && localSha == remoteSha -> {
                                tracked[relPath] = TrackedJournalFile(
                                    blobSha = remoteSha,
                                    externalId = localPair.first.externalId,
                                    localBlobSha = localSha,
                                )
                                manifestDirty = true
                            }

                            // Only on remote
                            remoteSha != null && localPair == null -> {
                                if (lastRemoteSha != null && lastRemoteSha == remoteSha) {
                                    // User deleted locally since last sync -> delete remotely
                                    deleteRemoteFile(repoSlug, remoteFullPath, remoteSha, branch, token)
                                    tracked.remove(relPath)
                                    manifestDirty = true
                                    deletedRemote++
                                } else {
                                    // New remote entry (or modified remotely after local delete) -> pull
                                    val bytes = downloadRemoteFile(repoSlug, remoteFullPath, branch, token)
                                    val text = bytes.toString(Charsets.UTF_8)
                                    val parsed = parseEntryMarkdown(relPath, text, existingEntry = null)
                                    val existingByExt = repository.getEntryByExternalId(parsed.externalId)
                                    val toSave = if (existingByExt != null) {
                                        parseEntryMarkdown(relPath, text, existingEntry = existingByExt)
                                    } else {
                                        parsed
                                    }
                                    repository.upsertSyncedEntry(toSave, syncMirror = false)
                                    localModified = true
                                    val canonicalSha = gitBlobSha(
                                        formatEntryMarkdown(toSave, toSave.externalId).toByteArray(Charsets.UTF_8),
                                    )
                                    tracked[relPath] = TrackedJournalFile(
                                        blobSha = remoteSha,
                                        externalId = toSave.externalId,
                                        localBlobSha = canonicalSha,
                                    )
                                    manifestDirty = true
                                    pulled++
                                }
                            }

                            // Only on local
                            remoteSha == null && localPair != null -> {
                                if (lastLocalSha != null && lastLocalSha == localSha) {
                                    // Deleted remotely since last sync -> delete locally
                                    repository.deleteEntry(
                                        entryId = localPair.first.id,
                                        triggerCloudSync = false,
                                        syncMirror = false,
                                    )
                                    localModified = true
                                    tracked.remove(relPath)
                                    manifestDirty = true
                                    deletedLocal++
                                } else {
                                    // New local entry (or edited locally) -> push
                                    val newSha = uploadRemoteFileWithRetry(
                                        repoSlug = repoSlug,
                                        remotePath = remoteFullPath,
                                        bytes = localPair.second,
                                        existingSha = null,
                                        branch = branch,
                                        token = token,
                                    )
                                    val resolvedSha = newSha.ifEmpty { localSha!! }
                                    tracked[relPath] = TrackedJournalFile(
                                        blobSha = resolvedSha,
                                        externalId = localPair.first.externalId,
                                        localBlobSha = localSha!!,
                                    )
                                    manifestDirty = true
                                    pushed++
                                }
                            }

                            // Both exist and differ
                            remoteSha != null && localPair != null -> {
                                val localUnchanged = lastLocalSha != null && lastLocalSha == localSha
                                val remoteUnchanged = lastRemoteSha != null && lastRemoteSha == remoteSha
                                when {
                                    localUnchanged && remoteUnchanged -> {
                                        // Neither side changed since last sync (only formatting differed)
                                    }
                                    localUnchanged -> {
                                        // Only remote changed -> pull & update local entry
                                        val bytes = downloadRemoteFile(repoSlug, remoteFullPath, branch, token)
                                        val updated = parseEntryMarkdown(
                                            relPath = relPath,
                                            rawContent = bytes.toString(Charsets.UTF_8),
                                            existingEntry = localPair.first,
                                        )
                                        repository.upsertSyncedEntry(updated, syncMirror = false)
                                        localModified = true
                                        val canonicalSha = gitBlobSha(
                                            formatEntryMarkdown(updated, updated.externalId).toByteArray(Charsets.UTF_8),
                                        )
                                        tracked[relPath] = TrackedJournalFile(
                                            blobSha = remoteSha,
                                            externalId = updated.externalId,
                                            localBlobSha = canonicalSha,
                                        )
                                        manifestDirty = true
                                        pulled++
                                    }
                                    remoteUnchanged -> {
                                        // Only local changed -> push to GitHub
                                        val newSha = uploadRemoteFileWithRetry(
                                            repoSlug = repoSlug,
                                            remotePath = remoteFullPath,
                                            bytes = localPair.second,
                                            existingSha = remoteSha,
                                            branch = branch,
                                            token = token,
                                        )
                                        tracked[relPath] = TrackedJournalFile(
                                            blobSha = newSha.ifEmpty { localSha!! },
                                            externalId = localPair.first.externalId,
                                            localBlobSha = localSha!!,
                                        )
                                        manifestDirty = true
                                        pushed++
                                    }
                                    else -> {
                                        // Both edited since last sync -> preserve remote as Conflict copy & push local
                                        val remoteBytes = downloadRemoteFile(repoSlug, remoteFullPath, branch, token)
                                        val remoteParsed = parseEntryMarkdown(relPath, remoteBytes.toString(Charsets.UTF_8), null)
                                        val conflictEntry = remoteParsed.copy(
                                            id = 0L,
                                            externalId = stableExternalId(""),
                                            title = (remoteParsed.title.ifBlank { "Entry" }) + " (Conflict)",
                                        )
                                        repository.upsertSyncedEntry(conflictEntry, syncMirror = false)
                                        localModified = true
                                        val newSha = uploadRemoteFileWithRetry(
                                            repoSlug = repoSlug,
                                            remotePath = remoteFullPath,
                                            bytes = localPair.second,
                                            existingSha = remoteSha,
                                            branch = branch,
                                            token = token,
                                        )
                                        tracked[relPath] = TrackedJournalFile(
                                            blobSha = newSha.ifEmpty { localSha!! },
                                            externalId = localPair.first.externalId,
                                            localBlobSha = localSha!!,
                                        )
                                        manifestDirty = true
                                        conflicts++
                                    }
                                }
                            }

                            // Deleted on both sides
                            else -> {
                                tracked.remove(relPath)
                                manifestDirty = true
                            }
                        }
                    }
                } finally {
                    if (manifestDirty) {
                        runCatching { saveManifest(manifestFile, JournalSyncManifest(files = tracked)) }
                    }
                    if (localModified) {
                        runCatching { JournalUsbSync.syncSharedBackupMirror(repository) }
                    }
                }

                JournalGitHubSyncSummary(
                    pulled = pulled,
                    pushed = pushed,
                    deletedRemote = deletedRemote,
                    deletedLocal = deletedLocal,
                    conflicts = conflicts,
                )
            }

            runCatching {
                val latestSettings = repository.getSettings()
                val statusText = result.fold(
                    onSuccess = { it.toShortLine() },
                    onFailure = { err -> "Failed: ${err.message ?: "Check connection"}" },
                )
                repository.saveSettings(
                    latestSettings.copy(
                        githubLastSyncEpochMs = if (result.isSuccess) System.currentTimeMillis() else latestSettings.githubLastSyncEpochMs,
                        githubLastSyncStatus = statusText,
                    ),
                )
            }

            result
        }
    }

    private fun loadManifest(file: File): JournalSyncManifest {
        if (!file.exists()) return JournalSyncManifest()
        return runCatching {
            json.decodeFromString<JournalSyncManifest>(file.readText(Charsets.UTF_8))
        }.getOrDefault(JournalSyncManifest())
    }

    private fun saveManifest(file: File, manifest: JournalSyncManifest) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        try {
            tmp.writeText(json.encodeToString(manifest), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun fetchRemoteMarkdownTree(
        repoSlug: String,
        branch: String,
        prefix: String,
        token: String,
    ): Map<String, String> {
        val url = "https://api.github.com/repos/$repoSlug/git/trees/${encodeSegment(branch)}?recursive=1"
        val respText = apiRequest("GET", url, token, null, allowNotFoundEmptyTree = true)
        if (respText.isBlank()) return emptyMap()
        val parsed = json.decodeFromString<GitTreeResponse>(respText)
        val out = LinkedHashMap<String, String>()
        for (item in parsed.tree) {
            if (item.type != "blob") continue
            if (!item.path.endsWith(".md", ignoreCase = true)) continue
            if (prefix.isNotEmpty() && !item.path.startsWith(prefix)) continue
            val rel = if (prefix.isEmpty()) item.path else item.path.removePrefix(prefix)
            if (rel.contains('/') || rel.startsWith(".")) continue
            if (rel.equals("README.md", ignoreCase = true)) continue
            out[rel] = item.sha
        }
        return out
    }

    private fun downloadRemoteFile(
        repoSlug: String,
        remotePath: String,
        branch: String,
        token: String,
    ): ByteArray {
        val encodedPath = remotePath.split('/').joinToString("/") { encodeSegment(it) }
        val url = "https://api.github.com/repos/$repoSlug/contents/$encodedPath?ref=${encodeSegment(branch)}"
        val respText = apiRequest("GET", url, token, null)
        val parsed = json.decodeFromString<GitHubContentResponse>(respText)
        val cleaned = parsed.content.replace("\n", "").replace("\r", "")
        return Base64.decode(cleaned, Base64.DEFAULT)
    }

    private fun fetchRemoteFileSha(
        repoSlug: String,
        remotePath: String,
        branch: String,
        token: String,
    ): String? {
        val encodedPath = remotePath.split('/').joinToString("/") { encodeSegment(it) }
        val url = "https://api.github.com/repos/$repoSlug/contents/$encodedPath?ref=${encodeSegment(branch)}"
        return runCatching {
            val respText = apiRequest("GET", url, token, null)
            json.decodeFromString<GitHubContentResponse>(respText).sha.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun uploadRemoteFileWithRetry(
        repoSlug: String,
        remotePath: String,
        bytes: ByteArray,
        existingSha: String?,
        branch: String,
        token: String,
    ): String {
        return try {
            uploadRemoteFile(repoSlug, remotePath, bytes, existingSha, branch, token)
        } catch (err: GitHubHttpException) {
            if (err.statusCode == 409 || err.statusCode == 422) {
                // File may already exist remotely or have a newer SHA — fetch live SHA and retry once
                val freshSha = fetchRemoteFileSha(repoSlug, remotePath, branch, token)
                uploadRemoteFile(repoSlug, remotePath, bytes, freshSha ?: existingSha, branch, token)
            } else {
                throw err
            }
        }
    }

    private fun uploadRemoteFile(
        repoSlug: String,
        remotePath: String,
        bytes: ByteArray,
        existingSha: String?,
        branch: String,
        token: String,
    ): String {
        val encodedPath = remotePath.split('/').joinToString("/") { encodeSegment(it) }
        val url = "https://api.github.com/repos/$repoSlug/contents/$encodedPath"
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val payload = json.encodeToString(
            GitHubPutRequest(
                message = "Light Journal sync: $remotePath",
                content = b64,
                branch = branch,
                sha = existingSha,
            ),
        )
        val respText = apiRequest("PUT", url, token, payload)
        return runCatching { json.decodeFromString<GitHubPutResponse>(respText).content?.sha.orEmpty() }
            .getOrDefault("")
    }

    private fun deleteRemoteFile(
        repoSlug: String,
        remotePath: String,
        existingSha: String,
        branch: String,
        token: String,
    ) {
        val encodedPath = remotePath.split('/').joinToString("/") { encodeSegment(it) }
        val url = "https://api.github.com/repos/$repoSlug/contents/$encodedPath"
        val payload = json.encodeToString(
            GitHubDeleteRequest(
                message = "Light Journal delete: $remotePath",
                sha = existingSha,
                branch = branch,
            ),
        )
        apiRequest("DELETE", url, token, payload)
    }

    private class GitHubHttpException(val statusCode: Int, message: String) : IllegalStateException(message)

    private fun apiRequest(
        method: String,
        urlString: String,
        token: String,
        bodyJson: String?,
        allowNotFoundEmptyTree: Boolean = false,
    ): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "LightPhone-Journal/1.9")
            if (bodyJson != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (bodyJson != null) {
                conn.outputStream.use { it.write(bodyJson.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == 409 && allowNotFoundEmptyTree && text.contains("empty", ignoreCase = true)) {
                return ""
            }
            if (code !in 200..299) {
                val ghMsg = runCatching {
                    json.parseToJsonElement(text).jsonObject["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                }.getOrDefault("")
                val tokenPreview = "${maskToken(token)} (${token.length} chars)"
                val hint = when (code) {
                    401 -> "Invalid/expired token ($tokenPreview) — re-paste your github_pat_… token in Wi-Fi Browser or Edit Token."
                    403 -> "Permission denied (403) — set Repository permissions → Contents → Read and write on token $tokenPreview."
                    404 -> "Repo or branch not found (404) — check owner/repo spelling and include this repo on token $tokenPreview."
                    409 -> "Sync conflict on GitHub — try syncing again."
                    else -> if (ghMsg.isNotBlank()) "GitHub HTTP $code: $ghMsg" else "GitHub HTTP $code"
                }
                throw GitHubHttpException(code, hint)
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun yamlScalar(raw: String): String {
        val cleaned = raw.replace("\n", " ").replace("\r", " ").trim()
        val needsQuotes = cleaned.isEmpty() ||
            cleaned.contains(':') ||
            cleaned.contains('#') ||
            cleaned.contains('"') ||
            cleaned.startsWith('[') ||
            cleaned.startsWith('{') ||
            cleaned.startsWith('-') ||
            cleaned.startsWith('!') ||
            cleaned.startsWith('*')
        return if (needsQuotes) {
            "\"${cleaned.replace("\\", "\\\\").replace("\"", "\\\"")}\""
        } else {
            cleaned
        }
    }

    private fun unquoteYaml(raw: String): String {
        if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) {
            return raw.substring(1, raw.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }
        if (raw.length >= 2 && raw.startsWith('\'') && raw.endsWith('\'')) {
            return raw.substring(1, raw.length - 1)
        }
        return raw
    }

    private fun parseYamlTags(raw: String): List<String> {
        val inner = raw.trim().removePrefix("[").removeSuffix("]")
        if (inner.isBlank()) return emptyList()
        return inner.split(',')
            .map { unquoteYaml(it.trim()) }
            .filter { it.isNotBlank() }
    }

    private fun encodeSegment(seg: String): String =
        URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
}
