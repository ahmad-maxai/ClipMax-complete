package com.clipmax.app

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Reader
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** A compact metadata record; large text is always kept in a separate UTF-8 file. */
data class ClipItem(
    val id: String,
    val title: String,
    val createdAt: Long,
    val modifiedAt: Long,
    val characterCount: Int,
    val sizeBytes: Long,
    val pinned: Boolean,
    val contentFile: String,
    val isExpiryLocked: Boolean = false
)

data class ClipDraft(val itemId: String?, val title: String, val content: String)

data class MergeResult(
    val mergedItem: ClipItem,
    val sourceItem: ClipItem,
    val sourceText: String,
    val targetItem: ClipItem,
    val targetText: String
)

data class SplitResult(
    val originalItem: ClipItem,
    val originalText: String,
    val part1Item: ClipItem,
    val part1Text: String,
    val part2Item: ClipItem,
    val part2Text: String
)

data class RestoreRecord(
    val id: String,
    val title: String,
    val content: String,
    val pinned: Boolean,
    val createdAt: Long,
    val isExpiryLocked: Boolean = false
)

data class BackupWriteSummary(
    val itemCount: Int,
    val totalContentBytes: Long,
    val createdAt: Long,
    val backupVersion: Int
)

data class BackupVerificationResult(
    val valid: Boolean,
    val itemCount: Int,
    val verifiedItems: Int,
    val formatVersion: Int,
    val hasManifest: Boolean,
    val totalContentBytes: Long,
    val errorMessage: String? = null
)

data class RestoreDetailedResult(
    val restoredCount: Int,
    val skippedCount: Int,
    val restoredExpiries: Map<String, Long>,
    val warnings: List<String>
)

/**
 * Local-only storage. Content versions are written first, then a small metadata record is
 * atomically replaced. A crash before metadata commit leaves an unreferenced file, not a
 * truncated saved item. This class has no Android dependencies and can be JVM unit-tested.
 */
class ClipStore(root: File) {
    companion object {
        const val MAX_ITEM_BYTES = 16L * 1024L * 1024L
        const val MAX_BACKUP_BYTES = 128L * 1024L * 1024L
        const val BACKUP_FORMAT_NAME = "clipmax-backup"
        const val BACKUP_FORMAT_VERSION = 2
        private const val META_MAGIC = 0x434D4158 // "CMAX"
        private const val META_VERSION = 2
        private const val META_VERSION_V1 = 1
        private const val DRAFT_MAGIC = 0x434D4452 // "CMDR"

        private val storeLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
        private val changeListeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()
        private val changeVersionCounter = java.util.concurrent.atomic.AtomicLong(1L)

        fun currentChangeVersion(): Long = changeVersionCounter.get()

        private fun lockFor(base: File): Any {
            val key = runCatching { base.canonicalPath }.getOrElse { base.absolutePath }
            return storeLocks.computeIfAbsent(key) { Any() }
        }

        fun addChangeListener(listener: () -> Unit) {
            changeListeners.add(listener)
        }

        fun removeChangeListener(listener: () -> Unit) {
            changeListeners.remove(listener)
        }

        private fun notifyChanged() {
            changeVersionCounter.incrementAndGet()
            changeListeners.forEach { listener ->
                runCatching { listener() }
            }
        }
    }

    private val base = File(root, "clipmax_store")
    private val storeLock = lockFor(base)
    private val metadataDir = File(base, "metadata")
    private val contentDir = File(base, "content")
    private val draftDir = File(base, "draft")

    init {
        synchronized(storeLock) {
            check(metadataDir.mkdirs() || metadataDir.isDirectory) { "Cannot create ClipMax metadata storage" }
            check(contentDir.mkdirs() || contentDir.isDirectory) { "Cannot create ClipMax content storage" }
            check(draftDir.mkdirs() || draftDir.isDirectory) { "Cannot create ClipMax draft storage" }
        }
    }

    fun listItems(): List<ClipItem> = synchronized(storeLock) {
        metadataDir.listFiles()
            .orEmpty()
            .asSequence()
            .filter { it.isFile && it.name.endsWith(".bin") }
            .mapNotNull { runCatching { readMetadata(it) }.getOrNull() }
            .filter { safeContentName(it.contentFile) }
            .filter { File(contentDir, it.contentFile).isFile }
            .sortedWith(
                compareByDescending<ClipItem> { it.pinned }
                    .thenByDescending { it.createdAt }
                    .thenBy { it.title }
            )
            .toList()
    }

    fun getItem(id: String): ClipItem? = synchronized(storeLock) {
        if (!safeId(id)) return null
        val file = File(metadataDir, "$id.bin")
        runCatching { readMetadata(file) }.getOrNull()
            ?.takeIf { safeContentName(it.contentFile) && File(contentDir, it.contentFile).isFile }
    }

    fun save(
        id: String?,
        title: String,
        content: String,
        pinned: Boolean? = null,
        savedAt: Long? = null,
        isExpiryLocked: Boolean? = null
    ): ClipItem {
        return saveFromReader(id, title, StringReader(content), pinned, savedAt, isExpiryLocked)
    }

    /** Saves a selected text Reader incrementally, without assembling a second full String in ClipMax. */
    fun saveFromReader(
        id: String?,
        title: String,
        reader: Reader,
        pinned: Boolean? = null,
        savedAt: Long? = null,
        isExpiryLocked: Boolean? = null
    ): ClipItem {
        val saved = synchronized(storeLock) {
            saveInternal(id, title, reader, pinned, savedAt, isExpiryLocked)
        }
        notifyChanged()
        return saved
    }

    private fun saveInternal(
        id: String?,
        title: String,
        reader: Reader,
        pinned: Boolean? = null,
        savedAt: Long? = null,
        isExpiryLocked: Boolean? = null
    ): ClipItem {
        val cleanTitle = title.trim().ifEmpty { "Untitled" }
        require(cleanTitle.length <= 200) { "Title must be 200 characters or fewer." }
        val prior = id?.let { getItem(it) }
        val stableId = prior?.id ?: (if (id != null && safeId(id)) id else UUID.randomUUID().toString())
        val now = savedAt ?: System.currentTimeMillis()
        val contentName = "$stableId-$now-${UUID.randomUUID().toString().take(8)}.txt"
        val finalContent = File(contentDir, contentName)
        val tempContent = File(contentDir, ".$contentName.tmp")
        var characterCount = 0
        var byteCount = 0L
        try {
            FileOutputStream(tempContent).use { raw ->
                val limited = LimitedOutputStream(raw, MAX_ITEM_BYTES)
                BufferedWriter(OutputStreamWriter(limited, StandardCharsets.UTF_8), 32 * 1024).use { writer ->
                    characterCount = reader.use { source -> writeReaderContent(source, writer) }
                    writer.flush()
                    byteCount = limited.bytesWritten
                    raw.fd.sync()
                }
            }
            moveReplace(tempContent, finalContent)
        } catch (e: Exception) {
            tempContent.delete()
            throw e
        }
        val item = ClipItem(
            id = stableId,
            title = cleanTitle,
            createdAt = prior?.createdAt ?: now,
            modifiedAt = now,
            characterCount = characterCount,
            sizeBytes = byteCount,
            pinned = pinned ?: prior?.pinned ?: false,
            contentFile = contentName,
            isExpiryLocked = isExpiryLocked ?: prior?.isExpiryLocked ?: false
        )
        writeMetadataAtomic(item)
        prior?.let { old -> if (old.contentFile != contentName) File(contentDir, old.contentFile).delete() }
        return item
    }

    private fun writeReaderContent(reader: Reader, writer: BufferedWriter): Int {
        val buffer = CharArray(16 * 1024)
        var pendingHigh: Char? = null
        var codePoints = 0
        while (true) {
            val count = reader.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            val chunk = StringBuilder(count + 1)
            pendingHigh?.let(chunk::append)
            chunk.append(buffer, 0, count)
            pendingHigh = null
            if (chunk.isNotEmpty() && Character.isHighSurrogate(chunk.last())) {
                pendingHigh = chunk.last()
                chunk.setLength(chunk.length - 1)
            }
            if (chunk.isNotEmpty()) {
                val text = chunk.toString()
                writer.write(text)
                codePoints += text.codePointCount(0, text.length)
            }
        }
        pendingHigh?.let { writer.write(it.code); codePoints++ }
        return codePoints
    }

    private class LimitedOutputStream(private val destination: OutputStream, private val limit: Long) : OutputStream() {
        var bytesWritten: Long = 0
            private set

        override fun write(value: Int) {
            if (bytesWritten >= limit) throw IllegalArgumentException("This item is larger than ClipMax's supported ${limit / (1024 * 1024)} MiB per-item limit. No item was saved.")
            destination.write(value)
            bytesWritten++
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            if (length > limit - bytesWritten) throw IllegalArgumentException("This item is larger than ClipMax's supported ${limit / (1024 * 1024)} MiB per-item limit. No item was saved.")
            destination.write(buffer, offset, length)
            bytesWritten += length
        }

        override fun flush() = destination.flush()
        override fun close() = destination.close()
    }

    fun rename(id: String, title: String): ClipItem {
        val updated = synchronized(storeLock) {
            val old = getItem(id) ?: throw IllegalArgumentException("The item no longer exists.")
            val cleanTitle = title.trim().ifEmpty { "Untitled" }
            require(cleanTitle.length <= 200) { "Title must be 200 characters or fewer." }
            old.copy(title = cleanTitle, modifiedAt = System.currentTimeMillis()).also(::writeMetadataAtomic)
        }
        notifyChanged()
        return updated
    }

    fun setPinned(id: String, pinned: Boolean): ClipItem {
        val updated = synchronized(storeLock) {
            val old = getItem(id) ?: throw IllegalArgumentException("The item no longer exists.")
            old.copy(pinned = pinned, modifiedAt = System.currentTimeMillis()).also(::writeMetadataAtomic)
        }
        notifyChanged()
        return updated
    }

    fun setExpiryLocked(id: String, locked: Boolean): ClipItem {
        val updated = synchronized(storeLock) {
            val old = getItem(id) ?: throw IllegalArgumentException("The item no longer exists.")
            old.copy(isExpiryLocked = locked, modifiedAt = System.currentTimeMillis()).also(::writeMetadataAtomic)
        }
        notifyChanged()
        return updated
    }

    fun updateMetadataOnly(
        id: String,
        title: String,
        pinned: Boolean,
        modifiedAt: Long? = null,
        isExpiryLocked: Boolean? = null
    ): ClipItem? {
        val updated = synchronized(storeLock) {
            val old = getItem(id) ?: return@synchronized null
            val cleanTitle = title.trim().ifEmpty { "Untitled" }
            require(cleanTitle.length <= 200) { "Title must be 200 characters or fewer." }
            val nextLocked = isExpiryLocked ?: old.isExpiryLocked
            if (old.title == cleanTitle &&
                old.pinned == pinned &&
                old.isExpiryLocked == nextLocked &&
                (modifiedAt == null || old.modifiedAt == modifiedAt)
            ) {
                return@synchronized old
            }
            old.copy(
                title = cleanTitle,
                pinned = pinned,
                isExpiryLocked = nextLocked,
                modifiedAt = modifiedAt ?: System.currentTimeMillis()
            ).also(::writeMetadataAtomic)
        }
        if (updated != null) notifyChanged()
        return updated
    }

    fun duplicate(id: String): ClipItem {
        val (title, text) = synchronized(storeLock) {
            val old = getItem(id) ?: throw IllegalArgumentException("The item no longer exists.")
            old.title to readContent(old)
        }
        return save(null, "$title (copy)".take(200), text, false)
    }

    fun delete(id: String): Boolean {
        val removed = synchronized(storeLock) {
            deleteInternal(id)
        }
        if (removed) notifyChanged()
        return removed
    }

    private fun deleteInternal(id: String): Boolean {
        val item = getItem(id) ?: return false
        val metaFile = File(metadataDir, "$id.bin")
        if (!metaFile.delete()) throw IllegalStateException("Could not delete item metadata.")
        File(contentDir, item.contentFile).delete()
        return true
    }

    fun deleteAll() {
        synchronized(storeLock) {
            metadataDir.listFiles().orEmpty().forEach { if (!it.delete()) throw IllegalStateException("Could not clear saved-item metadata.") }
            contentDir.listFiles().orEmpty().forEach { it.delete() }
            clearDraft()
        }
        notifyChanged()
    }

    fun readContent(item: ClipItem): String {
        require(safeContentName(item.contentFile)) { "Invalid content reference." }
        val file = File(contentDir, item.contentFile)
        require(file.isFile) { "The saved text file is missing." }
        require(file.length() <= MAX_ITEM_BYTES) { "The saved text exceeds ClipMax's supported size." }
        return InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8).use { reader ->
            val out = StringBuilder(minOf(file.length().toInt(), 1024 * 1024))
            val buffer = CharArray(16 * 1024)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                out.append(buffer, 0, count)
            }
            out.toString()
        }
    }

    fun merge(sourceId: String, targetId: String): MergeResult {
        val result = synchronized(storeLock) {
            require(sourceId != targetId) { "Cannot merge a card with itself." }
            val source = getItem(sourceId) ?: throw IllegalArgumentException("Source item not found: $sourceId")
            val target = getItem(targetId) ?: throw IllegalArgumentException("Target item not found: $targetId")
            val sourceText = readContent(source)
            val targetText = readContent(target)
            val mergedText = "$sourceText\n$targetText"
            val mergedTitle = source.title.take(180)
            val mergedItem = saveInternal(
                id = null,
                title = mergedTitle,
                reader = StringReader(mergedText),
                pinned = source.pinned || target.pinned,
                isExpiryLocked = source.isExpiryLocked || target.isExpiryLocked
            )
            deleteInternal(sourceId)
            deleteInternal(targetId)
            MergeResult(mergedItem, source, sourceText, target, targetText)
        }
        notifyChanged()
        return result
    }

    fun findSafeMidpoint(text: String): Int {
        if (text.length < 2) return -1
        val targetMid = text.length / 2

        val window = minOf(40, (text.length * 0.15f).toInt()).coerceAtLeast(3)
        val searchStart = (targetMid - window).coerceAtLeast(1)
        val searchEnd = (targetMid + window).coerceAtMost(text.length - 1)

        var bestBoundary = -1
        var bestDistance = Int.MAX_VALUE

        // 1. Prefer newline
        for (i in searchStart..searchEnd) {
            if (text[i] == '\n') {
                val dist = kotlin.math.abs(i - targetMid)
                if (dist < bestDistance) {
                    bestDistance = dist
                    bestBoundary = i + 1
                }
            }
        }

        // 2. If no newline nearby, prefer whitespace
        if (bestBoundary == -1) {
            for (i in searchStart..searchEnd) {
                if (Character.isWhitespace(text[i])) {
                    val dist = kotlin.math.abs(i - targetMid)
                    if (dist < bestDistance) {
                        bestDistance = dist
                        bestBoundary = i + 1
                    }
                }
            }
        }

        var chosen = if (bestBoundary in 1 until text.length) bestBoundary else targetMid

        // Guarantee no surrogate pair is split
        if (chosen in 1 until text.length) {
            if (Character.isHighSurrogate(text[chosen - 1]) && Character.isLowSurrogate(text[chosen])) {
                chosen++
            }
        }

        return chosen.coerceIn(1, text.length - 1)
    }

    fun split(id: String): SplitResult? {
        val result = synchronized(storeLock) {
            val original = getItem(id) ?: return@synchronized null
            val fullText = readContent(original)
            if (fullText.length < 2) return@synchronized null
            val splitIndex = findSafeMidpoint(fullText)
            if (splitIndex <= 0 || splitIndex >= fullText.length) return@synchronized null

            val part1Text = fullText.substring(0, splitIndex)
            val part2Text = fullText.substring(splitIndex)
            if (part1Text.isEmpty() || part2Text.isEmpty()) return@synchronized null

            val baseTitle = original.title.replace(Regex("\\s*\\(Part \\d+\\)$"), "")
            val title1 = "$baseTitle (Part 1)".take(180)
            val title2 = "$baseTitle (Part 2)".take(180)

            val item1 = saveInternal(
                null,
                title1,
                StringReader(part1Text),
                pinned = original.pinned,
                savedAt = original.createdAt,
                isExpiryLocked = original.isExpiryLocked
            )
            val item2 = saveInternal(
                null,
                title2,
                StringReader(part2Text),
                pinned = original.pinned,
                savedAt = original.createdAt + 1L,
                isExpiryLocked = original.isExpiryLocked
            )
            deleteInternal(id)
            SplitResult(original, fullText, item1, part1Text, item2, part2Text)
        }
        if (result != null) notifyChanged()
        return result
    }

    /**
     * Atomically applies an Undo or Redo snapshot transaction under [storeLock]
     * with a single change notification so listeners never observe partial state.
     */
    fun applyHistoryTransaction(deleteIds: List<String>, restoreRecords: List<RestoreRecord>) {
        synchronized(storeLock) {
            for (delId in deleteIds) {
                deleteInternal(delId)
            }
            for (rec in restoreRecords) {
                saveInternal(
                    id = rec.id,
                    title = rec.title,
                    reader = StringReader(rec.content),
                    pinned = rec.pinned,
                    savedAt = rec.createdAt,
                    isExpiryLocked = rec.isExpiryLocked
                )
            }
        }
        notifyChanged()
    }

    fun search(query: String): List<ClipItem> {
        val q = query.trim()
        if (q.isEmpty()) return listItems()
        return synchronized(storeLock) {
            listItems().filter { item ->
                item.title.contains(q, ignoreCase = true) || containsText(File(contentDir, item.contentFile), q)
            }
        }
    }

    private fun containsText(file: File, query: String): Boolean {
        val needle = query.lowercase(Locale.ROOT)
        if (needle.isEmpty()) return true
        var overlap = ""
        val buffer = CharArray(8192)
        BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8), 16 * 1024).use { reader ->
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) return false
                val block = (overlap + String(buffer, 0, n)).lowercase(Locale.ROOT)
                if (block.contains(needle)) return true
                overlap = if (needle.length <= 1) "" else block.takeLast(minOf(needle.length - 1, block.length))
            }
        }
    }

    fun totalBytes(): Long = listItems().sumOf { it.sizeBytes }

    /** Opens a saved item's UTF-8 text for bounded-memory consumers such as the insert keyboard. */
    fun openTextReader(id: String): BufferedReader = synchronized(storeLock) {
        val item = getItem(id) ?: throw IllegalArgumentException("The item no longer exists.")
        val file = File(contentDir, item.contentFile)
        require(file.length() <= MAX_ITEM_BYTES) { "The saved text exceeds ClipMax's supported size." }
        BufferedReader(InputStreamReader(FileInputStream(file), StandardCharsets.UTF_8), 16 * 1024)
    }

    fun writeTextTo(id: String, output: OutputStream): Long {
        return synchronized(storeLock) {
            val item = getItem(id) ?: throw IllegalArgumentException("The item no longer exists.")
            val file = File(contentDir, item.contentFile)
            require(file.isFile) { "The saved text file is missing." }
            FileInputStream(file).use { input ->
                val written = input.copyTo(output, 32 * 1024)
                output.flush()
                written
            }
        }
    }

    fun importText(input: InputStream, title: String): ClipItem {
        val data = readBounded(input, MAX_ITEM_BYTES)
        return save(null, title, String(data, StandardCharsets.UTF_8))
    }

    fun backup(output: OutputStream) {
        backupWithSummary(output, emptyMap())
    }

    fun backupWithSummary(
        output: OutputStream,
        expiries: Map<String, Long> = emptyMap()
    ): BackupWriteSummary {
        return synchronized(storeLock) {
            val items = listItems()
            val createdAt = System.currentTimeMillis()
            val filteredExpiries = linkedMapOf<String, Long>()
            var totalContentBytes = 0L
            for (item in items) {
                val file = File(contentDir, item.contentFile)
                totalContentBytes += if (file.isFile) file.length() else item.sizeBytes
                if (!item.pinned && !item.isExpiryLocked) {
                    val exp = expiries[item.id]
                    if (exp != null && exp > 0L) {
                        filteredExpiries[item.id] = exp
                    }
                }
            }
            val manifestBytes = buildBackupManifestJson(
                createdAt = createdAt,
                itemCount = items.size,
                totalContentBytes = totalContentBytes,
                expiries = filteredExpiries
            ).toByteArray(StandardCharsets.UTF_8)

            ZipOutputStream(BufferedOutputStream(output, 32 * 1024)).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifestBytes)
                zip.closeEntry()

                items.forEach { item ->
                    val metaBytes = ByteArrayOutputStream().also { writeMetadata(item, it) }.toByteArray()
                    zip.putNextEntry(ZipEntry("metadata/${item.id}.bin"))
                    zip.write(metaBytes)
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry("content/${item.contentFile}"))
                    BufferedInputStream(FileInputStream(File(contentDir, item.contentFile))).use { it.copyTo(zip, 32 * 1024) }
                    zip.closeEntry()
                }
                zip.finish()
                zip.flush()
            }
            BackupWriteSummary(
                itemCount = items.size,
                totalContentBytes = totalContentBytes,
                createdAt = createdAt,
                backupVersion = BACKUP_FORMAT_VERSION
            )
        }
    }

    fun verifyBackupArchive(input: InputStream): BackupVerificationResult {
        var sawAnyEntry = false
        var hasManifest = false
        var formatVersion = 1
        var manifestItemCount: Int? = null
        var unpacked = 0L
        var totalContentBytes = 0L
        val binMetaByStem = linkedMapOf<String, Pair<ClipItem, Boolean>>()
        val jsonMetaByStem = linkedMapOf<String, Pair<ClipItem, Boolean>>()
        val contentSizes = linkedMapOf<String, Long>()

        return try {
            ZipInputStream(BufferedInputStream(input, 32 * 1024)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    sawAnyEntry = true
                    if (entry.isDirectory) {
                        zip.closeEntry()
                        continue
                    }
                    val path = entry.name
                    when {
                        path == "manifest.json" -> {
                            val bytes = readBounded(zip, 2L * 1024L * 1024L)
                            unpacked += bytes.size
                            val root = MiniJson.parse(String(bytes, StandardCharsets.UTF_8)) as? Map<*, *>
                                ?: throw IllegalArgumentException("Invalid manifest.json format.")
                            val fmt = root["format"] as? String
                            if (fmt != null && fmt != BACKUP_FORMAT_NAME) {
                                throw IllegalArgumentException("Unexpected backup format: $fmt")
                            }
                            hasManifest = true
                            formatVersion = (root["backupVersion"] as? Number)?.toInt() ?: BACKUP_FORMAT_VERSION
                            manifestItemCount = (root["itemCount"] as? Number)?.toInt()
                        }
                        path == "manifest.txt" -> {
                            val bytes = countStreamBounded(zip, 64L * 1024L)
                            unpacked += bytes
                        }
                        path.matches(Regex("metadata/[A-Za-z0-9._-]{1,64}\\.bin")) -> {
                            val bytes = readBounded(zip, 16L * 1024L)
                            unpacked += bytes.size
                            val stem = path.removePrefix("metadata/").removeSuffix(".bin")
                            val parsed = readMetadataBytes(bytes)
                            binMetaByStem[stem] = parsed to true
                        }
                        path.matches(Regex("metadata/[A-Za-z0-9._-]{1,64}\\.json")) -> {
                            val bytes = readBounded(zip, 16L * 1024L)
                            unpacked += bytes.size
                            val stem = path.removePrefix("metadata/").removeSuffix(".json")
                            val parsed = readJsonMetadataText(String(bytes, StandardCharsets.UTF_8)).first
                            jsonMetaByStem[stem] = parsed to false
                        }
                        path.matches(Regex("content/[A-Za-z0-9._-]{1,180}\\.txt")) -> {
                            val size = countStreamBounded(zip, MAX_ITEM_BYTES)
                            unpacked += size
                            val fileName = path.removePrefix("content/")
                            contentSizes[fileName] = size
                            totalContentBytes += size
                        }
                        else -> throw IllegalArgumentException("Unsupported archive entry: $path")
                    }
                    if (unpacked > MAX_BACKUP_BYTES) {
                        throw IllegalArgumentException("Archive exceeds ClipMax's 128 MiB limit.")
                    }
                    zip.closeEntry()
                }
            }
            if (!sawAnyEntry) {
                return BackupVerificationResult(
                    valid = false,
                    itemCount = 0,
                    verifiedItems = 0,
                    formatVersion = formatVersion,
                    hasManifest = false,
                    totalContentBytes = 0L,
                    errorMessage = "The selected archive is empty or not a valid ZIP file."
                )
            }
            val stems = (binMetaByStem.keys + jsonMetaByStem.keys).toSet()
            var verified = 0
            for (stem in stems) {
                val (meta, strictSize) = binMetaByStem[stem] ?: jsonMetaByStem[stem] ?: continue
                val actualSize = contentSizes[meta.contentFile]
                    ?: contentSizes["${meta.id}.txt"]
                    ?: return BackupVerificationResult(
                        valid = false,
                        itemCount = stems.size,
                        verifiedItems = verified,
                        formatVersion = formatVersion,
                        hasManifest = hasManifest,
                        totalContentBytes = totalContentBytes,
                        errorMessage = "Missing content entry for item '${meta.title}'."
                    )
                if (strictSize && actualSize != meta.sizeBytes) {
                    return BackupVerificationResult(
                        valid = false,
                        itemCount = stems.size,
                        verifiedItems = verified,
                        formatVersion = formatVersion,
                        hasManifest = hasManifest,
                        totalContentBytes = totalContentBytes,
                        errorMessage = "Size mismatch while verifying '${meta.title}'."
                    )
                }
                verified++
            }
            if (manifestItemCount != null && manifestItemCount != verified) {
                return BackupVerificationResult(
                    valid = false,
                    itemCount = manifestItemCount,
                    verifiedItems = verified,
                    formatVersion = formatVersion,
                    hasManifest = true,
                    totalContentBytes = totalContentBytes,
                    errorMessage = "Verified item count ($verified) does not match manifest ($manifestItemCount)."
                )
            }
            if (!hasManifest && stems.isEmpty()) {
                return BackupVerificationResult(
                    valid = false,
                    itemCount = 0,
                    verifiedItems = 0,
                    formatVersion = formatVersion,
                    hasManifest = false,
                    totalContentBytes = totalContentBytes,
                    errorMessage = "No ClipMax backup items or manifest were found in this archive."
                )
            }
            BackupVerificationResult(
                valid = true,
                itemCount = manifestItemCount ?: verified,
                verifiedItems = verified,
                formatVersion = formatVersion,
                hasManifest = hasManifest,
                totalContentBytes = totalContentBytes,
                errorMessage = null
            )
        } catch (e: Exception) {
            BackupVerificationResult(
                valid = false,
                itemCount = 0,
                verifiedItems = 0,
                formatVersion = formatVersion,
                hasManifest = hasManifest,
                totalContentBytes = totalContentBytes,
                errorMessage = e.message ?: "Archive verification failed."
            )
        }
    }

    /** Merge a ClipMax ZIP backup, assigning a new stable ID if one already exists. */
    fun restore(input: InputStream): Int = restoreDetailed(input).restoredCount

    /**
     * Merge a ClipMax ZIP backup (supports native `.bin`, web `.json`, and v2 `manifest.json`),
     * preserving metadata, pins, lock flags, and optional item expiry timestamps.
     */
    fun restoreDetailed(input: InputStream): RestoreDetailedResult {
        val result = synchronized(storeLock) {
            val staging = File(base, "restore-${UUID.randomUUID()}")
            check(staging.mkdirs()) { "Cannot create temporary restore storage." }
            var unpacked = 0L
            var sawAnyEntry = false
            val manifestExpiries = mutableMapOf<String, Long>()
            val warnings = mutableListOf<String>()
            var skippedCount = 0
            val restoredExpiries = linkedMapOf<String, Long>()

            try {
                ZipInputStream(BufferedInputStream(input, 32 * 1024)).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        sawAnyEntry = true
                        if (entry.isDirectory) {
                            zip.closeEntry()
                            continue
                        }
                        val safePath = entry.name
                        val isManifestJson = safePath == "manifest.json"
                        val isManifestTxt = safePath == "manifest.txt"
                        val isMeta = safePath.matches(Regex("metadata/[A-Za-z0-9._-]{1,64}\\.(bin|json)"))
                        val isContent = safePath.matches(Regex("content/[A-Za-z0-9._-]{1,180}\\.txt"))
                        if (!isManifestJson && !isManifestTxt && !isMeta && !isContent) {
                            throw IllegalArgumentException("This backup contains an unsupported file path.")
                        }
                        if (isManifestJson) {
                            val bytes = readBounded(zip, 2L * 1024L * 1024L)
                            unpacked += bytes.size
                            if (unpacked > MAX_BACKUP_BYTES) throw IllegalArgumentException("The backup exceeds ClipMax's 128 MiB restore limit.")
                            parseManifestExpiries(String(bytes, StandardCharsets.UTF_8), manifestExpiries)
                        } else if (isManifestTxt) {
                            val copied = countStreamBounded(zip, 64L * 1024L)
                            unpacked += copied
                            if (unpacked > MAX_BACKUP_BYTES) throw IllegalArgumentException("The backup exceeds ClipMax's 128 MiB restore limit.")
                        } else {
                            val target = File(staging, safePath)
                            target.parentFile?.mkdirs()
                            val limit = if (isMeta) 16L * 1024L else MAX_ITEM_BYTES
                            val copied = FileOutputStream(target).use { output -> copyBounded(zip, output, limit) }
                            unpacked += copied
                            if (unpacked > MAX_BACKUP_BYTES) throw IllegalArgumentException("The backup exceeds ClipMax's 128 MiB restore limit.")
                        }
                        zip.closeEntry()
                    }
                }
                if (!sawAnyEntry) {
                    throw IllegalArgumentException("The selected file is empty or not a valid ClipMax ZIP backup.")
                }

                val stagedMeta = File(staging, "metadata")
                val metaFiles = stagedMeta.listFiles().orEmpty()
                val groupedMeta = linkedMapOf<String, File>()
                // Prefer binary metadata when both .bin and .json share a stem to avoid duplicate imports.
                metaFiles.forEach { file ->
                    if (!file.isFile) return@forEach
                    when {
                        file.name.endsWith(".bin") -> {
                            groupedMeta[file.name.removeSuffix(".bin")] = file
                        }
                        file.name.endsWith(".json") -> {
                            val stem = file.name.removeSuffix(".json")
                            if (!groupedMeta.containsKey(stem)) {
                                groupedMeta[stem] = file
                            }
                        }
                    }
                }

                var count = 0
                groupedMeta.values.forEach { metaFile ->
                    val parsedPair = runCatching {
                        if (metaFile.name.endsWith(".json")) {
                            readJsonMetadataText(metaFile.readText(StandardCharsets.UTF_8))
                        } else {
                            readMetadata(metaFile) to null
                        }
                    }.getOrElse {
                        skippedCount++
                        warnings.add("Skipped invalid metadata entry: ${metaFile.name}")
                        return@forEach
                    }

                    val archived = parsedPair.first
                    val jsonExpiry = parsedPair.second
                    if (!safeContentName(archived.contentFile)) {
                        skippedCount++
                        warnings.add("Skipped item with invalid content filename: ${archived.title}")
                        return@forEach
                    }
                    val primaryContent = File(staging, "content/${archived.contentFile}")
                    val fallbackContent = File(staging, "content/${archived.id}.txt")
                    val archivedContent = when {
                        primaryContent.isFile -> primaryContent
                        fallbackContent.isFile -> fallbackContent
                        else -> null
                    }
                    if (archivedContent == null || archivedContent.length() > MAX_ITEM_BYTES) {
                        skippedCount++
                        warnings.add("Skipped item with missing or oversized content: ${archived.title}")
                        return@forEach
                    }

                    val existing = getItem(archived.id)
                    val id = if (existing == null) archived.id else UUID.randomUUID().toString()
                    val newContentName = "$id-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.txt"
                    val newContent = File(contentDir, newContentName)
                    val tempContent = File(contentDir, ".$newContentName.tmp")
                    FileInputStream(archivedContent).use { src ->
                        FileOutputStream(tempContent).use { dst ->
                            src.copyTo(dst, 32 * 1024)
                            dst.fd.sync()
                        }
                    }
                    moveReplace(tempContent, newContent)
                    val actualSize = newContent.length()
                    val restoredItem = archived.copy(
                        id = id,
                        title = if (existing == null) archived.title else "${archived.title} (restored)".take(200),
                        sizeBytes = actualSize,
                        contentFile = newContentName
                    )
                    writeMetadataAtomic(restoredItem)
                    val resolvedExpiry = jsonExpiry ?: manifestExpiries[archived.id]
                    if (!restoredItem.pinned && !restoredItem.isExpiryLocked && resolvedExpiry != null && resolvedExpiry > 0L) {
                        restoredExpiries[id] = resolvedExpiry
                    }
                    count++
                }

                RestoreDetailedResult(
                    restoredCount = count,
                    skippedCount = skippedCount,
                    restoredExpiries = restoredExpiries,
                    warnings = warnings
                )
            } finally {
                staging.deleteRecursively()
            }
        }
        if (result.restoredCount > 0) notifyChanged()
        return result
    }

    /**
     * Restore a ClipMax JSON backup (either top-level array `[...]` or `{"items":[...]}`)
     * safely without using org.json so all backup paths remain JVM-testable.
     */
    fun restoreJsonBackup(input: InputStream): RestoreDetailedResult {
        val rawBytes = readBounded(input, MAX_BACKUP_BYTES)
        if (rawBytes.isEmpty()) {
            throw IllegalArgumentException("The selected JSON file is empty.")
        }
        val text = String(rawBytes, StandardCharsets.UTF_8).trim()
        if (text.isEmpty()) {
            throw IllegalArgumentException("The selected JSON file is empty.")
        }
        val parsed = MiniJson.parse(text)
        val rawList: List<*> = when (parsed) {
            is List<*> -> parsed
            is Map<*, *> -> (parsed["items"] as? List<*>)
                ?: throw IllegalArgumentException("Unsupported JSON backup structure.")
            else -> throw IllegalArgumentException("Unsupported JSON backup format.")
        }
        val result = synchronized(storeLock) {
            var count = 0
            var skipped = 0
            val warnings = mutableListOf<String>()
            val restoredExpiries = linkedMapOf<String, Long>()
            for (entry in rawList) {
                val map = entry as? Map<*, *>
                if (map == null) {
                    skipped++
                    continue
                }
                val content = map["content"] as? String
                if (content == null) {
                    skipped++
                    continue
                }
                val rawTitle = (map["title"] as? String).orEmpty().trim().ifEmpty { "Untitled" }.take(200)
                val rawId = (map["id"] as? String)?.takeIf { safeId(it) }
                val pinned = map["pinned"] as? Boolean ?: false
                val isExpiryLocked = map["isExpiryLocked"] as? Boolean ?: false
                val createdAt = (map["createdAt"] as? Number)?.toLong()?.takeIf { it > 0L } ?: System.currentTimeMillis()
                val modifiedAt = (map["modifiedAt"] as? Number)?.toLong()?.takeIf { it > 0L } ?: createdAt
                val expiresAt = (map["expiresAt"] as? Number)?.toLong()?.takeIf { it > 0L }
                val existing = rawId?.let { getItem(it) }
                val targetId = if (existing == null && rawId != null) rawId else UUID.randomUUID().toString()
                val finalTitle = if (existing == null) rawTitle else "$rawTitle (restored)".take(200)

                val saved = saveInternal(
                    id = targetId,
                    title = finalTitle,
                    reader = StringReader(content),
                    pinned = pinned,
                    savedAt = createdAt,
                    isExpiryLocked = isExpiryLocked
                )
                val adjusted = if (modifiedAt != saved.modifiedAt) {
                    saved.copy(modifiedAt = modifiedAt).also(::writeMetadataAtomic)
                } else {
                    saved
                }
                if (!adjusted.pinned && !adjusted.isExpiryLocked && expiresAt != null) {
                    restoredExpiries[adjusted.id] = expiresAt
                }
                count++
            }
            RestoreDetailedResult(
                restoredCount = count,
                skippedCount = skipped,
                restoredExpiries = restoredExpiries,
                warnings = warnings
            )
        }
        if (result.restoredCount > 0) notifyChanged()
        return result
    }

    fun saveDraft(itemId: String?, title: String, content: String) {
        synchronized(storeLock) {
            val bytes = utf8Length(content)
            if (bytes > MAX_ITEM_BYTES) return
            val textTmp = File(draftDir, "content.tmp")
            val textFinal = File(draftDir, "content.txt")
            FileOutputStream(textTmp).use { raw ->
                BufferedWriter(OutputStreamWriter(raw, StandardCharsets.UTF_8), 16 * 1024).use { w ->
                    w.write(content); w.flush(); raw.fd.sync()
                }
            }
            moveReplace(textTmp, textFinal)
            val metaTmp = File(draftDir, "draft.tmp")
            DataOutputStream(FileOutputStream(metaTmp)).use { out ->
                out.writeInt(DRAFT_MAGIC)
                out.writeUTF(itemId.orEmpty())
                out.writeUTF(title.take(200))
                out.writeLong(bytes)
                out.flush()
            }
            moveReplace(metaTmp, File(draftDir, "draft.bin"))
        }
    }

    fun loadDraft(): ClipDraft? = synchronized(storeLock) {
        runCatching {
            val meta = File(draftDir, "draft.bin")
            val contentFile = File(draftDir, "content.txt")
            if (!meta.isFile || !contentFile.isFile || contentFile.length() > MAX_ITEM_BYTES) return@synchronized null
            val (id, title) = DataInputStream(FileInputStream(meta)).use { input ->
                require(input.readInt() == DRAFT_MAGIC)
                input.readUTF() to input.readUTF()
            }
            val content = InputStreamReader(FileInputStream(contentFile), StandardCharsets.UTF_8).use { it.readText() }
            ClipDraft(id.ifEmpty { null }, title, content)
        }.getOrNull()
    }

    fun clearDraft() {
        synchronized(storeLock) {
            File(draftDir, "draft.bin").delete()
            File(draftDir, "draft.tmp").delete()
            File(draftDir, "content.txt").delete()
            File(draftDir, "content.tmp").delete()
        }
    }

    private fun writeMetadataAtomic(item: ClipItem) {
        require(safeId(item.id) && safeContentName(item.contentFile)) { "Invalid item metadata." }
        val temp = File(metadataDir, ".${item.id}-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { raw ->
                DataOutputStream(BufferedOutputStream(raw)).use { out ->
                    writeMetadata(item, out)
                    out.flush()
                    raw.fd.sync()
                }
            }
            moveReplace(temp, File(metadataDir, "${item.id}.bin"))
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    private fun writeMetadata(item: ClipItem, output: OutputStream) {
        val out = DataOutputStream(output)
        out.writeInt(META_MAGIC)
        out.writeInt(META_VERSION)
        out.writeUTF(item.id)
        out.writeUTF(item.title)
        out.writeLong(item.createdAt)
        out.writeLong(item.modifiedAt)
        out.writeInt(item.characterCount)
        out.writeLong(item.sizeBytes)
        out.writeBoolean(item.pinned)
        out.writeUTF(item.contentFile)
        out.writeBoolean(item.isExpiryLocked)
        out.flush()
    }

    private fun readMetadata(file: File): ClipItem {
        require(file.isFile && file.length() <= 16L * 1024L) { "Invalid metadata file." }
        return FileInputStream(file).use { raw ->
            readMetadataStream(BufferedInputStream(raw))
        }
    }

    private fun readMetadataBytes(bytes: ByteArray): ClipItem {
        require(bytes.size <= 16 * 1024) { "Invalid metadata size." }
        return ByteArrayInputStream(bytes).use(::readMetadataStream)
    }

    private fun readMetadataStream(stream: InputStream): ClipItem {
        return DataInputStream(stream).use { input ->
            require(input.readInt() == META_MAGIC) { "Unsupported metadata." }
            val version = input.readInt()
            require(version == META_VERSION_V1 || version == META_VERSION) { "Unsupported metadata version." }
            val id = input.readUTF()
            val title = input.readUTF()
            val createdAt = input.readLong()
            val modifiedAt = input.readLong()
            val characterCount = input.readInt()
            val sizeBytes = input.readLong()
            val pinned = input.readBoolean()
            val contentFile = input.readUTF()
            val isExpiryLocked = if (version >= META_VERSION) input.readBoolean() else false
            val item = ClipItem(
                id = id,
                title = title,
                createdAt = createdAt,
                modifiedAt = modifiedAt,
                characterCount = characterCount,
                sizeBytes = sizeBytes,
                pinned = pinned,
                contentFile = contentFile,
                isExpiryLocked = isExpiryLocked
            )
            require(safeId(item.id) && item.title.length <= 200 && item.characterCount >= 0 &&
                item.sizeBytes in 0..MAX_ITEM_BYTES && safeContentName(item.contentFile)) { "Invalid metadata values." }
            item
        }
    }

    private fun readJsonMetadataText(text: String): Pair<ClipItem, Long?> {
        val obj = MiniJson.parse(text) as? Map<*, *>
            ?: throw IllegalArgumentException("Invalid JSON metadata object.")
        val rawId = (obj["id"] as? String)?.trim().orEmpty()
        require(safeId(rawId)) { "Invalid JSON metadata id." }
        val title = ((obj["title"] as? String) ?: "Untitled").trim().ifEmpty { "Untitled" }.take(200)
        val createdAt = (obj["createdAt"] as? Number)?.toLong()?.takeIf { it > 0L } ?: System.currentTimeMillis()
        val modifiedAt = (obj["modifiedAt"] as? Number)?.toLong()?.takeIf { it > 0L } ?: createdAt
        val characterCount = (obj["characterCount"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0
        val sizeBytes = (obj["sizeBytes"] as? Number)?.toLong()?.coerceIn(0L, MAX_ITEM_BYTES) ?: 0L
        val pinned = obj["pinned"] as? Boolean ?: false
        val isExpiryLocked = obj["isExpiryLocked"] as? Boolean ?: false
        val contentFile = (obj["contentFile"] as? String)?.trim()?.takeIf { safeContentName(it) } ?: "$rawId.txt"
        val expiresAt = (obj["expiresAt"] as? Number)?.toLong()?.takeIf { it > 0L }
        val item = ClipItem(
            id = rawId,
            title = title,
            createdAt = createdAt,
            modifiedAt = modifiedAt,
            characterCount = characterCount,
            sizeBytes = sizeBytes,
            pinned = pinned,
            contentFile = contentFile,
            isExpiryLocked = isExpiryLocked
        )
        return item to expiresAt
    }

    private fun buildBackupManifestJson(
        createdAt: Long,
        itemCount: Int,
        totalContentBytes: Long,
        expiries: Map<String, Long>
    ): String {
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"format\":\"").append(MiniJson.escape(BACKUP_FORMAT_NAME)).append("\",")
        sb.append("\"backupVersion\":").append(BACKUP_FORMAT_VERSION).append(',')
        sb.append("\"createdAt\":").append(createdAt).append(',')
        sb.append("\"itemCount\":").append(itemCount).append(',')
        sb.append("\"totalContentBytes\":").append(totalContentBytes).append(',')
        sb.append("\"expiries\":{")
        var first = true
        expiries.forEach { (id, exp) ->
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(MiniJson.escape(id)).append("\":").append(exp)
        }
        sb.append("}}")
        return sb.toString()
    }

    private fun parseManifestExpiries(jsonText: String, target: MutableMap<String, Long>) {
        val root = runCatching { MiniJson.parse(jsonText) as? Map<*, *> }.getOrNull() ?: return
        val expObj = root["expiries"] as? Map<*, *> ?: return
        expObj.forEach { (k, v) ->
            val id = k as? String ?: return@forEach
            val exp = (v as? Number)?.toLong() ?: return@forEach
            if (safeId(id) && exp > 0L) {
                target[id] = exp
            }
        }
    }

    private fun safeId(value: String): Boolean = value.matches(Regex("[A-Za-z0-9._-]{1,64}"))
    private fun safeContentName(value: String): Boolean = value.matches(Regex("[A-Za-z0-9._-]{1,180}\\.txt")) && !value.startsWith(".")

    private fun moveReplace(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun utf8Length(text: String): Long {
        var bytes = 0L
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.code <= 0x7f -> bytes++
                c.code <= 0x7ff -> bytes += 2
                Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> { bytes += 4; i++ }
                Character.isSurrogate(c) -> bytes++ // Java UTF-8 encoder's replacement byte for malformed pairs.
                else -> bytes += 3
            }
            i++
        }
        return bytes
    }

    private fun readBounded(input: InputStream, maxBytes: Long): ByteArray {
        val output = ByteArrayOutputStream()
        copyBounded(input, output, maxBytes)
        return output.toByteArray()
    }

    private fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long): Long {
        var total = 0L
        val buf = ByteArray(32 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IllegalArgumentException("File exceeds ClipMax's supported size limit.")
            output.write(buf, 0, n)
        }
        output.flush()
        return total
    }

    private fun countStreamBounded(input: InputStream, maxBytes: Long): Long {
        var total = 0L
        val buf = ByteArray(32 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IllegalArgumentException("File exceeds ClipMax's supported size limit.")
        }
        return total
    }

    /** Minimal pure-Kotlin RFC-8259 JSON serializer/parser safe under JVM unit tests without org.json. */
    private object MiniJson {
        fun escape(text: String): String {
            val out = StringBuilder(text.length + 8)
            for (ch in text) {
                when (ch) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\b' -> out.append("\\b")
                    '\u000C' -> out.append("\\f")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    else -> if (ch.code < 0x20) {
                        out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(ch)
                    }
                }
            }
            return out.toString()
        }

        fun parse(text: String): Any? {
            val parser = Parser(text)
            val result = parser.readValue()
            parser.skipWhitespace()
            if (!parser.eof()) {
                throw IllegalArgumentException("Unexpected trailing JSON content.")
            }
            return result
        }

        private class Parser(private val src: String) {
            private var pos = 0

            fun eof(): Boolean = pos >= src.length

            fun skipWhitespace() {
                while (pos < src.length && src[pos].isWhitespace()) pos++
            }

            fun readValue(): Any? {
                skipWhitespace()
                if (pos >= src.length) throw IllegalArgumentException("Unexpected end of JSON input.")
                return when (val ch = src[pos]) {
                    '{' -> readObject()
                    '[' -> readArray()
                    '"' -> readString()
                    't' -> expectLiteral("true", true)
                    'f' -> expectLiteral("false", false)
                    'n' -> expectLiteral("null", null)
                    '-', in '0'..'9' -> readNumber()
                    else -> throw IllegalArgumentException("Unexpected JSON character '$ch' at $pos.")
                }
            }

            private fun readObject(): Map<String, Any?> {
                pos++ // '{'
                skipWhitespace()
                val map = linkedMapOf<String, Any?>()
                if (pos < src.length && src[pos] == '}') {
                    pos++
                    return map
                }
                while (true) {
                    skipWhitespace()
                    if (pos >= src.length || src[pos] != '"') {
                        throw IllegalArgumentException("Expected JSON object key at $pos.")
                    }
                    val key = readString()
                    skipWhitespace()
                    if (pos >= src.length || src[pos] != ':') {
                        throw IllegalArgumentException("Expected ':' after JSON key at $pos.")
                    }
                    pos++
                    val value = readValue()
                    map[key] = value
                    skipWhitespace()
                    if (pos >= src.length) throw IllegalArgumentException("Unterminated JSON object.")
                    when (src[pos]) {
                        ',' -> pos++
                        '}' -> {
                            pos++
                            return map
                        }
                        else -> throw IllegalArgumentException("Expected ',' or '}' at $pos.")
                    }
                }
            }

            private fun readArray(): List<Any?> {
                pos++ // '['
                skipWhitespace()
                val list = mutableListOf<Any?>()
                if (pos < src.length && src[pos] == ']') {
                    pos++
                    return list
                }
                while (true) {
                    list.add(readValue())
                    skipWhitespace()
                    if (pos >= src.length) throw IllegalArgumentException("Unterminated JSON array.")
                    when (src[pos]) {
                        ',' -> pos++
                        ']' -> {
                            pos++
                            return list
                        }
                        else -> throw IllegalArgumentException("Expected ',' or ']' at $pos.")
                    }
                }
            }

            private fun readString(): String {
                pos++ // '"'
                val sb = StringBuilder()
                while (pos < src.length) {
                    val ch = src[pos++]
                    when (ch) {
                        '"' -> return sb.toString()
                        '\\' -> {
                            if (pos >= src.length) throw IllegalArgumentException("Unterminated escape sequence.")
                            when (val esc = src[pos++]) {
                                '"', '\\', '/' -> sb.append(esc)
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000C')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    if (pos + 4 > src.length) throw IllegalArgumentException("Invalid unicode escape.")
                                    val hex = src.substring(pos, pos + 4)
                                    pos += 4
                                    sb.append(hex.toInt(16).toChar())
                                }
                                else -> throw IllegalArgumentException("Invalid JSON escape '\\$esc'.")
                            }
                        }
                        else -> sb.append(ch)
                    }
                }
                throw IllegalArgumentException("Unterminated JSON string.")
            }

            private fun expectLiteral(literal: String, value: Any?): Any? {
                if (!src.startsWith(literal, pos)) {
                    throw IllegalArgumentException("Expected '$literal' at $pos.")
                }
                pos += literal.length
                return value
            }

            private fun readNumber(): Number {
                val start = pos
                if (src[pos] == '-') pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
                var isFloat = false
                if (pos < src.length && src[pos] == '.') {
                    isFloat = true
                    pos++
                    while (pos < src.length && src[pos] in '0'..'9') pos++
                }
                if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                    isFloat = true
                    pos++
                    if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                    while (pos < src.length && src[pos] in '0'..'9') pos++
                }
                val token = src.substring(start, pos)
                return if (isFloat) token.toDouble() else token.toLong()
            }
        }
    }
}
