package com.clipmax.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream

class LauncherIconAndCompatibilityTest {

    private fun appDir(): File {
        val direct = File(".")
        if (File(direct, "src/main/AndroidManifest.xml").isFile) return direct
        val nested = File("android/app")
        if (File(nested, "src/main/AndroidManifest.xml").isFile) return nested
        throw IllegalStateException("Cannot locate android/app directory from ${direct.absolutePath}")
    }

    private fun readPngDimensions(file: File): Pair<Int, Int> {
        DataInputStream(FileInputStream(file)).use { dis ->
            val sig = ByteArray(8)
            dis.readFully(sig)
            assertEquals(0x89.toByte(), sig[0])
            assertEquals('P'.code.toByte(), sig[1])
            assertEquals('N'.code.toByte(), sig[2])
            assertEquals('G'.code.toByte(), sig[3])
            dis.readInt() // IHDR length
            val chunkType = ByteArray(4)
            dis.readFully(chunkType)
            assertEquals("IHDR", String(chunkType, Charsets.US_ASCII))
            val width = dis.readInt()
            val height = dis.readInt()
            return width to height
        }
    }

    @Test
    fun adaptiveAndRoundLauncherIconsAreConsistentAndSafeZoneCompliant() {
        val app = appDir()
        val res = File(app, "src/main/res")

        // Ensure broken non-square opaque raster foreground was removed
        assertFalse(
            "Malformed drawable-nodpi/ic_launcher_foreground.png must not exist",
            File(res, "drawable-nodpi/ic_launcher_foreground.png").exists()
        )

        val fgFile = File(res, "drawable/ic_launcher_foreground.xml")
        val bgFile = File(res, "drawable/ic_launcher_background.xml")
        assertTrue("Missing vector ic_launcher_foreground.xml", fgFile.isFile)
        assertTrue("Missing vector ic_launcher_background.xml", bgFile.isFile)

        val fgXml = fgFile.readText()
        assertTrue(fgXml.contains("android:viewportWidth=\"108\""))
        assertTrue(fgXml.contains("android:viewportHeight=\"108\""))

        for (adaptiveName in listOf("ic_launcher.xml", "ic_launcher_round.xml")) {
            val adaptiveFile = File(res, "mipmap-anydpi-v26/$adaptiveName")
            assertTrue("Missing $adaptiveName", adaptiveFile.isFile)
            val xml = adaptiveFile.readText()
            assertTrue(xml.contains("@drawable/ic_launcher_background"))
            assertTrue(xml.contains("@drawable/ic_launcher_foreground"))
            assertTrue(xml.contains("<monochrome"))
        }

        val expectedSizes = mapOf(
            "mdpi" to 48,
            "hdpi" to 72,
            "xhdpi" to 96,
            "xxhdpi" to 144,
            "xxxhdpi" to 192
        )
        for ((density, px) in expectedSizes) {
            val sq = File(res, "mipmap-$density/ic_launcher.png")
            val rd = File(res, "mipmap-$density/ic_launcher_round.png")
            assertTrue("Missing mipmap-$density/ic_launcher.png", sq.isFile)
            assertTrue("Missing mipmap-$density/ic_launcher_round.png", rd.isFile)
            assertEquals(px to px, readPngDimensions(sq))
            assertEquals(px to px, readPngDimensions(rd))
        }
    }

    @Test
    fun manifestAndGradleSigningMeetCrossDeviceCompatibilityInvariants() {
        val app = appDir()
        val manifest = File(app, "src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:icon=\"@mipmap/ic_launcher\""))
        assertTrue(manifest.contains("android:roundIcon=\"@mipmap/ic_launcher_round\""))
        assertTrue(manifest.contains("android:exported=\"true\""))
        assertFalse(manifest.contains("<uses-feature"))

        assertTrue("Deterministic debug.keystore must exist", File(app, "debug.keystore").isFile)
        val gradle = File(app, "build.gradle.kts").readText()
        assertTrue(gradle.contains("enableV1Signing = true"))
        assertTrue(gradle.contains("enableV2Signing = true"))
        assertTrue(gradle.contains("storeFile = file(\"debug.keystore\")"))
    }
}
