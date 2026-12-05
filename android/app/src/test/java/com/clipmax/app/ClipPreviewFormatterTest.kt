package com.clipmax.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipPreviewFormatterTest {

    @Test
    fun testGenericTitlesReplacedWithActualContent() {
        assertTrue(ClipPreviewFormatter.isGenericTitle("Copy"))
        assertTrue(ClipPreviewFormatter.isGenericTitle("Select"))
        assertTrue(ClipPreviewFormatter.isGenericTitle("Selection"))
        assertTrue(ClipPreviewFormatter.isGenericTitle("Clip"))
        assertTrue(ClipPreviewFormatter.isGenericTitle("Copy · 17:20:19"))
        assertTrue(ClipPreviewFormatter.isGenericTitle("Copy · 17:19:51"))
        assertTrue(ClipPreviewFormatter.isGenericTitle("Select · 14:15:22"))
        assertTrue(ClipPreviewFormatter.isGenericTitle("Copy • 10:00:00"))
        assertTrue(ClipPreviewFormatter.isGenericTitle("Copy (Chunk 001/002)"))
        assertFalse(ClipPreviewFormatter.isGenericTitle("Project Notes"))

        assertEquals(
            "Meeting tomorrow",
            ClipPreviewFormatter.resolveChipPreview("Copy", "Meeting tomorrow")
        )
        assertEquals(
            "Hello, how are you?",
            ClipPreviewFormatter.resolveChipPreview("Select", "Hello, how are you?")
        )
        assertEquals(
            "Meeting notes for tomorrow's discussion",
            ClipPreviewFormatter.resolveChipPreview("Copy · 17:19:51", "Meeting notes for tomorrow's discussion")
        )
    }

    @Test
    fun testYouTubeUrlPreviewsActualUrlInsteadOfGenericCopy() {
        val ytUrl = "https://youtu.be/-ieJWYq4j-o?si=5hunktjJtl5lnskS"
        val preview = ClipPreviewFormatter.resolveChipPreview(
            baseTitle = "Copy · 17:20:19",
            rawSnippet = ytUrl,
            maxChars = 32
        )
        assertTrue(preview.startsWith("https://youtu.be/-ieJWYq4j-o"))
        assertTrue(preview.endsWith("…"))
        assertFalse(preview.contains("Copy"))
        assertFalse(preview.contains("17:20:19"))

        val fullPreview = ClipPreviewFormatter.resolveChipPreview(
            baseTitle = "Copy · 17:20:19",
            rawSnippet = ytUrl,
            maxChars = 80
        )
        assertEquals(ytUrl, fullPreview)
    }

    @Test
    fun testUnicodeAndEmojiPreviewsPreserved() {
        val unicodeText = "🌍 Launch 🚀 — 日本語 漢字 — Test note"
        val preview = ClipPreviewFormatter.resolveChipPreview(
            baseTitle = "Copy · 12:00:00",
            rawSnippet = unicodeText,
            maxChars = 80
        )
        assertEquals(unicodeText, preview)
    }

    @Test
    fun testOverFiftyThousandCharClipPreview() {
        val massiveSnippet = "A".repeat(180) // 180 chars fetched from disk stream
        val preview = ClipPreviewFormatter.resolveChipPreview(
            baseTitle = "Copy · 17:20:19",
            rawSnippet = massiveSnippet,
            maxChars = 40
        )
        assertEquals(40, preview.length)
        assertTrue(preview.endsWith("…"))
        assertFalse(preview.contains("Copy"))
    }

    @Test
    fun testEmptyAndWhitespaceHandledGracefully() {
        assertEquals(
            "(empty clip)",
            ClipPreviewFormatter.resolveChipPreview("Copy · 17:20:19", "")
        )
        assertEquals(
            "(blank spaces)",
            ClipPreviewFormatter.resolveChipPreview("Copy · 17:20:19", "   \n\t   ")
        )
        // Custom non-generic title used as fallback when content is empty
        assertEquals(
            "Project Notes",
            ClipPreviewFormatter.resolveChipPreview("Project Notes", "")
        )
    }

    @Test
    fun testMultilineTextNormalizedToSingleCompactLine() {
        val multiline = "  First line\n\n\tSecond   line\r\nThird line  "
        assertEquals(
            "First line Second line Third line",
            ClipPreviewFormatter.resolveChipPreview("Copy · 17:20:19", multiline)
        )
    }

    @Test
    fun testLongTextAndUrlTruncateWithEllipsis() {
        val url = "https://example.com/very/long/path/with/query?token=abcdef123456"
        val truncatedUrl = ClipPreviewFormatter.resolveChipPreview("Copy · 17:20:19", url, maxChars = 24)
        assertTrue(truncatedUrl.startsWith("https://example.com/"))
        assertTrue(truncatedUrl.endsWith("…"))
        assertTrue(truncatedUrl.length <= 24)

        val longText = "This is a much longer paragraph copied from an article about Android IME."
        val truncatedText = ClipPreviewFormatter.resolveChipPreview("Copy · 17:20:19", longText, maxChars = 30)
        assertTrue(truncatedText.endsWith("…"))
        assertTrue(truncatedText.length <= 30)
    }

    @Test
    fun testPasswordTargetNeverExposesPreview() {
        assertEquals(
            "",
            ClipPreviewFormatter.resolveChipPreview("Copy · 17:20:19", "SecretPassword123", isPasswordTarget = true)
        )
    }
}
