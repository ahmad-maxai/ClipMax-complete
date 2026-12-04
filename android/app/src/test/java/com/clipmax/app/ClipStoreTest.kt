package com.clipmax.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * JVM Unit tests verifying atomic persistence, full CRUD operations,
 * and zero silent truncation of long text (including surrogate pairs and Unicode).
 */
class ClipStoreTest {

    private lateinit var tempDir: File
    private lateinit var store: ClipStore

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("clipmax_test").toFile()
        store = ClipStore(tempDir)
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun testSaveAndRetrieveLongTextWithoutTruncation() {
        // Construct a long text with multi-byte unicode, newlines, and standard characters
        val baseChunk = "ClipMax test payload: Unicode — 日本語 漢字 — éàü — \nLine break test.\n"
        val repeats = 2_000
        val longText = baseChunk.repeat(repeats) // ~120,000 characters

        val saved = store.save(
            id = null,
            title = "Extremely Long Note",
            content = longText,
            pinned = false
        )

        assertNotNull(saved.id)
        assertEquals("Extremely Long Note", saved.title)
        assertEquals(longText.codePointCount(0, longText.length), saved.characterCount)

        val retrieved = store.getItem(saved.id)
        assertNotNull(retrieved)
        val retrievedContent = store.readContent(retrieved!!)

        // Verify zero truncation: lengths and exact strings must match completely
        assertEquals(longText.length, retrievedContent.length)
        assertEquals(longText, retrievedContent)
    }

    @Test
    fun testSaveAndRetrieveVaryingLargeSizes1kTo1Point5Million() {
        val sizes = listOf(1_000, 50_000, 100_000, 500_000, 1_000_000, 1_500_000)
        for (targetSize in sizes) {
            val unit = "A_日本語é🌍\n"
            val text = unit.repeat((targetSize / unit.length) + 1).take(targetSize)
            val saved = store.save(null, "Size $targetSize", text, false)
            assertEquals(targetSize, text.length)
            assertEquals(text.codePointCount(0, text.length), saved.characterCount)

            // Verify store & restart survival by opening with a new ClipStore instance
            val storeRestart = ClipStore(tempDir)
            val retrievedItem = storeRestart.getItem(saved.id)
            assertNotNull(retrievedItem)
            val retrievedContent = storeRestart.readContent(retrievedItem!!)
            assertEquals(text.length, retrievedContent.length)
            assertEquals(text, retrievedContent)
        }
    }

    @Test
    fun testStreamingImportAndExportLargeContentWithoutTruncation() {
        val targetSize = 1_200_000
        val unit = "StreamingPayload-日本語-🚀-test-\n"
        val originalText = unit.repeat((targetSize / unit.length) + 1).take(targetSize)

        val imported = store.importText(ByteArrayInputStream(originalText.toByteArray(StandardCharsets.UTF_8)), "Imported Large")
        assertEquals(originalText.codePointCount(0, originalText.length), imported.characterCount)

        val out = ByteArrayOutputStream()
        store.writeTextTo(imported.id, out)
        val exportedText = String(out.toByteArray(), StandardCharsets.UTF_8)
        assertEquals(originalText.length, exportedText.length)
        assertEquals(originalText, exportedText)
    }

    @Test
    fun testFullCrudOperations() {
        // 1. Create
        val item1 = store.save(null, "First Clip", "Content of first clip", pinned = false)
        val item2 = store.save(null, "Second Clip", "Content of second clip", pinned = true)

        val allItems = store.listItems()
        assertEquals(2, allItems.size)

        // 2. Read
        val read1 = store.getItem(item1.id)
        assertNotNull(read1)
        assertEquals("First Clip", read1?.title)
        assertEquals("Content of first clip", store.readContent(read1!!))
        assertFalse(read1.pinned)

        val read2 = store.getItem(item2.id)
        assertNotNull(read2)
        assertTrue(read2!!.pinned)

        // 3. Update
        val updated1 = store.save(item1.id, "Updated First Clip", "Brand new content for clip 1", pinned = true)
        assertEquals(item1.id, updated1.id)
        assertEquals("Updated First Clip", updated1.title)
        assertTrue(updated1.pinned)
        assertEquals("Brand new content for clip 1", store.readContent(updated1))

        // 4. Pin toggle
        val unpinned2 = store.setPinned(item2.id, false)
        assertFalse(unpinned2.pinned)

        // 5. Delete
        val deleted = store.delete(item1.id)
        assertTrue(deleted)
        assertNull(store.getItem(item1.id))
        assertEquals(1, store.listItems().size)

        // 6. Delete all
        store.deleteAll()
        assertTrue(store.listItems().isEmpty())
    }

    @Test
    fun testDraftPersistence() {
        store.saveDraft("draft-item-1", "Draft Title", "Unfinished work in progress...")
        val draft = store.loadDraft()
        assertNotNull(draft)
        assertEquals("draft-item-1", draft?.itemId)
        assertEquals("Draft Title", draft?.title)
        assertEquals("Unfinished work in progress...", draft?.content)

        store.clearDraft()
        assertNull(store.loadDraft())
    }

    @Test
    fun testMergeAndSplitOperations() {
        // 1. Merge short items
        val item1 = store.save(null, "Card A", "Hello, how are you?", false)
        val item2 = store.save(null, "Card B", "I am doing well.", true)

        val mergeRes = store.merge(item1.id, item2.id)
        val merged = mergeRes.mergedItem
        assertEquals("Hello, how are you?\nI am doing well.", store.readContent(merged))
        assertTrue(merged.pinned) // Source or Target pinned state preserved
        assertNull(store.getItem(item1.id))
        assertNull(store.getItem(item2.id))

        // 2. Reject self-merge
        try {
            store.merge(merged.id, merged.id)
            org.junit.Assert.fail("Self-merge should throw IllegalArgumentException")
        } catch (_: IllegalArgumentException) {}

        // 3. Merge with multiline & Unicode
        val unicodeItem1 = store.save(null, "Unicode 1", "First line\nSecond line with symbol", false)
        val unicodeItem2 = store.save(null, "Unicode 2", "日本語 漢字 third line\nFourth line", false)
        val mergedUnicode = store.merge(unicodeItem1.id, unicodeItem2.id).mergedItem
        val expectedUnicode = "First line\nSecond line with symbol\n日本語 漢字 third line\nFourth line"
        assertEquals(expectedUnicode, store.readContent(mergedUnicode))

        // 4. Split even-length string "ABCDEFGHIJ"
        val evenItem = store.save(null, "Even Letters", "ABCDEFGHIJ", false)
        val splitResult = store.split(evenItem.id)
        assertNotNull(splitResult)
        val part1 = splitResult!!.part1Item
        val part2 = splitResult.part2Item
        assertEquals("ABCDE", store.readContent(part1))
        assertEquals("FGHIJ", store.readContent(part2))
        assertEquals("ABCDEFGHIJ", store.readContent(part1) + store.readContent(part2))

        // 5. Split odd-length string
        val oddItem = store.save(null, "Odd Letters", "ABCDEFG", false)
        val oddSplit = store.split(oddItem.id)
        assertNotNull(oddSplit)
        val oddP1 = oddSplit!!.part1Item
        val oddP2 = oddSplit.part2Item
        assertEquals("ABCDEFG", store.readContent(oddP1) + store.readContent(oddP2))
        assertTrue(kotlin.math.abs(store.readContent(oddP1).length - store.readContent(oddP2).length) <= 1)

        // 6. Split multiline with Unicode ensuring correctness
        val multiItem = store.save(null, "Multi Unicode", "Line 1 Alpha\nLine 2 Beta\nLine 3 Gamma", false)
        val multiSplit = store.split(multiItem.id)
        assertNotNull(multiSplit)
        val mP1 = multiSplit!!.part1Item
        val mP2 = multiSplit.part2Item
        assertEquals("Line 1 Alpha\nLine 2 Beta\nLine 3 Gamma", store.readContent(mP1) + store.readContent(mP2))

        // 7. Undo and Redo simulation
        // Undo split: delete mP1 and mP2, re-save original with same ID and createdAt
        val origContent = store.readContent(mP1) + store.readContent(mP2)
        store.delete(mP1.id)
        store.delete(mP2.id)
        val restored = store.save(multiItem.id, multiItem.title, origContent, multiItem.pinned, multiItem.createdAt)
        assertEquals(multiItem.id, restored.id)
        assertEquals(origContent, store.readContent(restored))
    }

    @Test
    fun testNewestFirstOrderingAndChunkGrouping() {
        val t0 = 1_000_000L
        // Save three distinct test clips in sequence: A, then B, then C
        store.save(null, "Clip A", "Content A", pinned = false, savedAt = t0)
        store.save(null, "Clip B", "Content B", pinned = false, savedAt = t0 + 1000L)
        store.save(null, "Clip C", "Content C", pinned = false, savedAt = t0 + 2000L)

        val items = store.listItems()
        assertEquals(3, items.size)
        // Verify displayed order is C, B, A (newest first)
        assertEquals("Clip C", items[0].title)
        assertEquals("Clip B", items[1].title)
        assertEquals("Clip A", items[2].title)

        // Verify chunk sequence for multi-chunk captures:
        // Even when chunk 2 happens to be written before chunk 1, Chunk 001 must appear before Chunk 002
        val tChunk = t0 + 3000L
        store.save(null, "Capture · Chunk 002/002 · 12:00:00", "Chunk 2", pinned = false, savedAt = tChunk)
        store.save(null, "Capture · Chunk 001/002 · 12:00:00", "Chunk 1", pinned = false, savedAt = tChunk)

        val updatedItems = store.listItems()
        assertEquals(5, updatedItems.size)
        // Newest capture (at tChunk) is at top, and Chunk 001 comes BEFORE Chunk 002
        assertEquals("Capture · Chunk 001/002 · 12:00:00", updatedItems[0].title)
        assertEquals("Capture · Chunk 002/002 · 12:00:00", updatedItems[1].title)
        assertEquals("Clip C", updatedItems[2].title)
        assertEquals("Clip B", updatedItems[3].title)
        assertEquals("Clip A", updatedItems[4].title)
    }

    @Test
    fun testAtomicHistoryTransactionForMergeAndSplitUndoRedo() {
        val listenerEvents = mutableListOf<Int>()
        val listener: () -> Unit = { listenerEvents.add(store.listItems().size) }
        ClipStore.addChangeListener(listener)
        try {
            val t0 = 2_000_000L
            val card1 = store.save(null, "First Card", "Alpha line", pinned = false, savedAt = t0)
            val card2 = store.save(null, "Second Card", "Beta line", pinned = true, savedAt = t0 + 500L)
            listenerEvents.clear()

            // 1. Merge -> Undo -> Redo
            val mergeRes = store.merge(card1.id, card2.id)
            assertEquals(1, listenerEvents.size)
            assertEquals(1, store.listItems().size)

            // Undo Merge via atomic transaction
            store.applyHistoryTransaction(
                deleteIds = listOf(mergeRes.mergedItem.id),
                restoreRecords = listOf(
                    RestoreRecord(card1.id, card1.title, mergeRes.sourceText, card1.pinned, card1.createdAt),
                    RestoreRecord(card2.id, card2.title, mergeRes.targetText, card2.pinned, card2.createdAt)
                )
            )
            // Single notification fired after transaction completed
            assertEquals(2, listenerEvents.size)
            assertEquals(2, store.listItems().size)
            assertNull(store.getItem(mergeRes.mergedItem.id))
            assertEquals("Alpha line", store.readContent(store.getItem(card1.id)!!))
            assertEquals("Beta line", store.readContent(store.getItem(card2.id)!!))

            // Redo Merge via atomic transaction
            store.applyHistoryTransaction(
                deleteIds = listOf(card1.id, card2.id),
                restoreRecords = listOf(
                    RestoreRecord(
                        mergeRes.mergedItem.id,
                        mergeRes.mergedItem.title,
                        "${mergeRes.sourceText}\n${mergeRes.targetText}",
                        mergeRes.mergedItem.pinned,
                        mergeRes.mergedItem.createdAt
                    )
                )
            )
            assertEquals(3, listenerEvents.size)
            assertEquals(1, store.listItems().size)
            val reMerged = store.getItem(mergeRes.mergedItem.id)!!
            assertEquals("Alpha line\nBeta line", store.readContent(reMerged))
            assertTrue(reMerged.pinned)

            // 2. Split -> Undo -> Redo
            val splitRes = store.split(reMerged.id)!!
            assertEquals(4, listenerEvents.size)
            assertEquals(2, store.listItems().size)

            store.applyHistoryTransaction(
                deleteIds = listOf(splitRes.part1Item.id, splitRes.part2Item.id),
                restoreRecords = listOf(
                    RestoreRecord(
                        splitRes.originalItem.id,
                        splitRes.originalItem.title,
                        splitRes.originalText,
                        splitRes.originalItem.pinned,
                        splitRes.originalItem.createdAt
                    )
                )
            )
            assertEquals(5, listenerEvents.size)
            assertEquals(1, store.listItems().size)
            assertEquals("Alpha line\nBeta line", store.readContent(store.getItem(reMerged.id)!!))

            store.applyHistoryTransaction(
                deleteIds = listOf(splitRes.originalItem.id),
                restoreRecords = listOf(
                    RestoreRecord(splitRes.part1Item.id, splitRes.part1Item.title, splitRes.part1Text, splitRes.part1Item.pinned, splitRes.part1Item.createdAt),
                    RestoreRecord(splitRes.part2Item.id, splitRes.part2Item.title, splitRes.part2Text, splitRes.part2Item.pinned, splitRes.part2Item.createdAt)
                )
            )
            assertEquals(6, listenerEvents.size)
            assertEquals(2, store.listItems().size)
            assertEquals(
                "Alpha line\nBeta line",
                store.readContent(store.getItem(splitRes.part1Item.id)!!) +
                    store.readContent(store.getItem(splitRes.part2Item.id)!!)
            )
        } finally {
            ClipStore.removeChangeListener(listener)
        }
    }

    @Test
    fun testBackupWriteSummaryVerifyAndRestorePreservesMetadataAndExpiries() {
        val longContent = ("ClipMax offline backup — 日本語 — 🚀\n").repeat(3_500)
        val pinnedItem = store.save(null, "Pinned Snippet", "Secret phrase", pinned = true, isExpiryLocked = true)
        val expiringItem = store.save(null, "Temporary Clip", "Expires soon ✅", pinned = false, isExpiryLocked = false)
        val largeItem = store.save(null, "Large Archive Item", longContent, pinned = false)
        val expiryAt = 1_900_000_000_000L

        val zipBytesOut = ByteArrayOutputStream()
        val summary = store.backupWithSummary(zipBytesOut, mapOf(expiringItem.id to expiryAt, pinnedItem.id to expiryAt))
        val archiveBytes = zipBytesOut.toByteArray()

        assertEquals(3, summary.itemCount)
        assertEquals(ClipStore.BACKUP_FORMAT_VERSION, summary.backupVersion)
        assertTrue(summary.totalContentBytes >= longContent.toByteArray(StandardCharsets.UTF_8).size)

        // Verify manifest.json is written inside the archive
        var hasManifestJson = false
        ZipInputStream(ByteArrayInputStream(archiveBytes)).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                if (entry.name == "manifest.json") hasManifestJson = true
                zin.closeEntry()
            }
        }
        assertTrue(hasManifestJson)

        val verification = store.verifyBackupArchive(ByteArrayInputStream(archiveBytes))
        assertTrue(verification.valid)
        assertTrue(verification.hasManifest)
        assertEquals(3, verification.itemCount)
        assertEquals(3, verification.verifiedItems)
        assertEquals(ClipStore.BACKUP_FORMAT_VERSION, verification.formatVersion)

        // Wipe and restore into clean store
        store.deleteAll()
        assertTrue(store.listItems().isEmpty())

        val restoreRes = store.restoreDetailed(ByteArrayInputStream(archiveBytes))
        assertEquals(3, restoreRes.restoredCount)
        assertEquals(0, restoreRes.skippedCount)

        // Non-pinned/non-locked item preserves expiry; pinned/locked does not restore ephemeral expiry
        assertEquals(expiryAt, restoreRes.restoredExpiries[expiringItem.id])
        assertNull(restoreRes.restoredExpiries[pinnedItem.id])

        val restoredPinned = store.getItem(pinnedItem.id)!!
        assertTrue(restoredPinned.pinned)
        assertTrue(restoredPinned.isExpiryLocked)
        assertEquals("Secret phrase", store.readContent(restoredPinned))

        val restoredLarge = store.getItem(largeItem.id)!!
        assertEquals(longContent, store.readContent(restoredLarge))
    }

    @Test
    fun testVerifyBackupArchiveRejectsCorruptEmptyAndMissingEntries() {
        val emptyVerification = store.verifyBackupArchive(ByteArrayInputStream(ByteArray(0)))
        assertFalse(emptyVerification.valid)
        assertNotNull(emptyVerification.errorMessage)

        val item = store.save(null, "Check Integrity", "Expected body text", pinned = false)
        val tamperedOut = ByteArrayOutputStream()
        ZipOutputStream(tamperedOut).use { zip ->
            val binBytes = ByteArrayOutputStream().also { out ->
                // Reuse official backup to grab valid .bin header, then corrupt content payload size
                val srcOut = ByteArrayOutputStream()
                store.backup(srcOut)
                ZipInputStream(ByteArrayInputStream(srcOut.toByteArray())).use { zin ->
                    while (true) {
                        val e = zin.nextEntry ?: break
                        if (e.name.endsWith(".bin")) {
                            zin.copyTo(out)
                        }
                        zin.closeEntry()
                    }
                }
            }.toByteArray()
            zip.putNextEntry(ZipEntry("metadata/${item.id}.bin"))
            zip.write(binBytes)
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("content/${item.contentFile}"))
            zip.write("Short".toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        }

        val mismatchResult = store.verifyBackupArchive(ByteArrayInputStream(tamperedOut.toByteArray()))
        assertFalse(mismatchResult.valid)
        assertTrue(mismatchResult.errorMessage!!.contains("Size mismatch"))
    }

    @Test
    fun testRestoreDetailedHandlesCrossFormatJsonArchiveAndCollision() {
        val existing = store.save(null, "Local Original", "Local text", pinned = false)

        // Build cross-format archive containing web companion JSON metadata (1 colliding pinned, 1 expiring unpinned)
        val crossZipOut = ByteArrayOutputStream()
        ZipOutputStream(crossZipOut).use { zip ->
            val pinnedMeta = """
                {
                  "id": "${existing.id}",
                  "title": "Web Backup Pinned Clip",
                  "createdAt": 1700000001000,
                  "modifiedAt": 1700000002000,
                  "pinned": true,
                  "isExpiryLocked": false,
                  "sizeBytes": 17,
                  "characterCount": 17,
                  "contentFile": "web-clip.txt",
                  "expiresAt": 1950000000000
                }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)

            val expiringMeta = """
                {
                  "id": "web-expiring-id",
                  "title": "Web Backup Expiring Clip",
                  "createdAt": 1700000003000,
                  "modifiedAt": 1700000004000,
                  "pinned": false,
                  "isExpiryLocked": false,
                  "sizeBytes": 18,
                  "characterCount": 18,
                  "contentFile": "web-expiring.txt",
                  "expiresAt": 1950000000000
                }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)

            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("""{"format":"clipmax-backup","backupVersion":2,"itemCount":2}""".toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("metadata/${existing.id}.json"))
            zip.write(pinnedMeta)
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("content/web-clip.txt"))
            zip.write("Cross-format text".toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("metadata/web-expiring-id.json"))
            zip.write(expiringMeta)
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("content/web-expiring.txt"))
            zip.write("Expiring web text!".toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        }

        val verify = store.verifyBackupArchive(ByteArrayInputStream(crossZipOut.toByteArray()))
        assertTrue(verify.valid)
        assertEquals(2, verify.itemCount)

        val restored = store.restoreDetailed(ByteArrayInputStream(crossZipOut.toByteArray()))
        assertEquals(2, restored.restoredCount)
        assertEquals(0, restored.skippedCount)

        val all = store.listItems()
        assertEquals(3, all.size)
        val addedPinned = all.first { it.id != existing.id && it.id != "web-expiring-id" }
        assertTrue(addedPinned.pinned)
        assertEquals("Cross-format text", store.readContent(addedPinned))
        assertNull(restored.restoredExpiries[addedPinned.id])

        val addedExpiring = store.getItem("web-expiring-id")!!
        assertFalse(addedExpiring.pinned)
        assertEquals("Expiring web text!", store.readContent(addedExpiring))
        assertEquals(1950000000000L, restored.restoredExpiries[addedExpiring.id])
    }

    @Test
    fun testRestoreJsonBackupAndWriteTextToStreamingExport() {
        val jsonPayload = """
            {
              "format": "clipmax-backup",
              "items": [
                {
                  "id": "json-id-1",
                  "title": "JSON Clip One",
                  "content": "First offline JSON item — مرحبا",
                  "pinned": true,
                  "isExpiryLocked": true,
                  "createdAt": 1700000100000,
                  "modifiedAt": 1700000100000
                },
                {
                  "id": "json-id-2",
                  "title": "JSON Clip Two",
                  "content": "Second item",
                  "pinned": false,
                  "expiresAt": 1960000000000
                }
              ]
            }
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val result = store.restoreJsonBackup(ByteArrayInputStream(jsonPayload))
        assertEquals(2, result.restoredCount)
        assertEquals(1960000000000L, result.restoredExpiries["json-id-2"])

        val item1 = store.getItem("json-id-1")!!
        assertTrue(item1.pinned)
        assertTrue(item1.isExpiryLocked)

        val exportedBytes = ByteArrayOutputStream()
        val written = store.writeTextTo("json-id-1", exportedBytes)
        val expectedText = "First offline JSON item — مرحبا"
        assertEquals(expectedText.toByteArray(StandardCharsets.UTF_8).size.toLong(), written)
        assertEquals(expectedText, String(exportedBytes.toByteArray(), StandardCharsets.UTF_8))
    }
}
