package com.clipmax.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StartupCompatibilityTest {

    private fun repoRoot(): File {
        val direct = File(".")
        if (File(direct, "android/app/src/main/AndroidManifest.xml").isFile) return direct
        val parent = File("../..")
        if (File(parent, "android/app/src/main/AndroidManifest.xml").isFile) return parent
        throw IllegalStateException("Cannot locate repo root from ${direct.absolutePath}")
    }

    private fun appDir(): File = File(repoRoot(), "android/app")

    @Test
    fun mainActivityGuardsWebViewAndRendererAndOutlinesPlatformApis() {
        val mainActivity = File(
            appDir(),
            "src/main/java/com/clipmax/app/MainActivity.kt"
        ).readText()

        assertTrue(mainActivity.contains("private var webView: WebView? = null"))
        assertFalse(mainActivity.contains("private lateinit var webView: WebView"))
        assertTrue(mainActivity.contains("private fun createConfiguredWebView(): WebView"))
        assertTrue(mainActivity.contains("override fun onRenderProcessGone("))
        assertTrue(mainActivity.contains("private fun showNativeWebViewFallback("))
        assertTrue(mainActivity.contains("private fun evaluateWebJs(script: String)"))

        val setContentIdx = mainActivity.indexOf("setContentView(container)")
        val applyThemeIdx = mainActivity.indexOf("applySystemBarTheme()")
        assertTrue("setContentView(container) must appear in onCreate", setContentIdx >= 0)
        assertTrue("applySystemBarTheme() must be called after setContentView", applyThemeIdx > setContentIdx)

        assertTrue(mainActivity.contains("@TargetApi(Build.VERSION_CODES.P)"))
        assertTrue(mainActivity.contains("private object Api28InsetsHelper"))
        assertTrue(mainActivity.contains("@TargetApi(Build.VERSION_CODES.R)"))
        assertTrue(mainActivity.contains("private object Api30SystemWindowHelper"))
    }

    @Test
    fun imeServiceAndClipboardCaptureGuardPlatformAndIpcCalls() {
        val imeService = File(
            appDir(),
            "src/main/java/com/clipmax/app/ClipMaxImeService.kt"
        ).readText()

        assertFalse(imeService.contains("getSystemService(CLIPBOARD_SERVICE) as ClipboardManager"))
        assertTrue(imeService.contains("getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager"))
        assertTrue(imeService.contains("private object Api29ImeWindowCompat"))
        assertTrue(imeService.contains("private object Api30ImeWindowCompat"))
        assertTrue(imeService.contains("private object Api30ImeInputCompat"))
        assertTrue(imeService.contains("private object Api31ImeInputCompat"))

        val coordinator = File(
            appDir(),
            "src/main/java/com/clipmax/app/ClipboardCaptureCoordinator.kt"
        ).readText()
        assertTrue(coordinator.contains("runCatching { clip.description }"))
        assertTrue(coordinator.contains("runCatching { clip.itemCount }"))
        assertTrue(coordinator.contains("runCatching { clip.getItemAt(i) }"))
    }

    @Test
    fun stylesAndManifestFollowApi26ThroughApi35Rules() {
        val app = appDir()
        val manifest = File(app, "src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("screenLayout|smallestScreenSize|locale|layoutDirection"))

        val res = File(app, "src/main/res")
        for (basePath in listOf("values/styles.xml", "values-night/styles.xml")) {
            val content = File(res, basePath).readText()
            assertTrue("$basePath must use sans-serif", content.contains(">sans-serif<"))
            assertFalse("$basePath must not use non-standard fontFamily sans", content.contains(">sans<"))
            assertFalse(
                "$basePath must not declare windowLightNavigationBar directly",
                content.contains("windowLightNavigationBar")
            )
        }

        for (v27Path in listOf("values-v27/styles.xml", "values-night-v27/styles.xml")) {
            val v27File = File(res, v27Path)
            assertTrue("Missing $v27Path", v27File.isFile)
            val content = v27File.readText()
            assertTrue(content.contains("android:windowLightNavigationBar"))
            assertTrue(content.contains(">sans-serif<"))
        }
    }

    @Test
    fun bundledWebAssetsSupportLegacyAndroidWebViews() {
        val webDir = File(appDir(), "src/main/assets/web")
        val indexHtml = File(webDir, "index.html")
        assertTrue("Missing bundled web/index.html", indexHtml.isFile)
        val html = indexHtml.readText()

        val assetsDir = File(webDir, "assets")
        assertTrue("Missing bundled web/assets directory", assetsDir.isDirectory)

        val jsFiles = assetsDir.listFiles { f -> f.isFile && f.name.endsWith(".js") }?.toList().orEmpty()
        val cssFiles = assetsDir.listFiles { f -> f.isFile && f.name.endsWith(".css") }?.toList().orEmpty()
        assertTrue("Expected at least one bundled JS asset", jsFiles.isNotEmpty())
        assertTrue("Expected at least one bundled CSS asset", cssFiles.isNotEmpty())

        for (js in jsFiles) {
            assertTrue("index.html should reference ${js.name}", html.contains(js.name))
            val text = js.readText()
            assertFalse(
                "Bundled JS ${js.name} must not contain modern optional chaining (?.) syntax",
                Regex("\\?\\.[A-Za-z_\\$]").containsMatchIn(text)
            )
            assertFalse(
                "Bundled JS ${js.name} must not contain nullish coalescing (??) syntax",
                text.contains("??")
            )
        }

        for (css in cssFiles) {
            assertTrue("index.html should reference ${css.name}", html.contains(css.name))
            val text = css.readText()
            assertFalse(
                "Bundled CSS ${css.name} must not contain oklch() colors for legacy WebViews",
                text.contains("oklch(")
            )
        }

        webDir.walkTopDown().forEach { file ->
            val lower = file.name.lowercase()
            assertFalse("Forbidden artifact in web assets: ${file.path}", lower.contains("aistudio"))
            assertFalse("Forbidden binary in web assets: ${file.path}", lower.endsWith(".apk") || lower.endsWith(".zip") || lower.endsWith(".pdf"))
        }
    }
}
