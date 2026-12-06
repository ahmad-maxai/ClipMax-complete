package com.clipmax.app

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.system.ErrnoException
import android.system.OsConstants
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowInsets
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * MainActivity acts as the host container for the approved ClipMax UI.
 * It packages and loads the React production web application via a local
 * secure WebViewAssetLoader and binds the native [ClipStore] and system
 * capabilities through [AndroidBridge].
 */
class MainActivity : Activity() {

    companion object {
        const val EXTRA_EDIT_ITEM_ID = "com.clipmax.app.extra.EDIT_ITEM_ID"
        private const val REQUEST_SELECT_FILE = 2001
        private const val REQUEST_CREATE_BACKUP_ZIP = 2002
        private const val REQUEST_EXPORT_CLIP_TXT = 2003
        private const val REQUEST_OPEN_RESTORE_ARCHIVE = 2004
        private const val INITIAL_SHINE_DELAY_MS = 1600L
        private const val STARTUP_APP_URL = "https://appassets.androidplatform.net/assets/web/index.html"
    }

    private lateinit var store: ClipStore
    private var webView: WebView? = null
    private var webViewFallbackView: View? = null
    private var webViewRenderRetryCount = 0
    private var rootContainer: FrameLayout? = null
    private var viewportContainer: FrameLayout? = null
    private var translatorButton: FrameLayout? = null
    private var translatorCircleView: FrameLayout? = null
    private var translatorGlowView: View? = null
    private var translatorSpecularView: View? = null
    private var translatorInnerRimView: View? = null
    private var translatorShineView: View? = null
    private var translatorLabelTv: TextView? = null
    private var translatorDragMachine: FloatingButtonSpec.DragStateMachine? = null
    private var translatorPositionInitialized = false
    private var activeShineAnimator: AnimatorSet? = null
    private var activeTapAnimator: AnimatorSet? = null
    private var pendingNavId: String? = null
    private var isPageLoaded = false
    private var isForegroundResumed = false
    private var activityDestroyed = false
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingExportItemId: String? = null
    private var pendingExportFilename: String? = null
    private val storageExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val onboardingRecheckRunnable = Runnable {
        dispatchImeOnboardingState()
    }
    private val translatorShineRunnable = object : Runnable {
        override fun run() {
            if (activityDestroyed || !isForegroundResumed) return
            playTranslatorLivingShine()
            mainHandler.postDelayed(this, FloatingButtonSpec.SHINE_SWEEP_INTERVAL_MS)
        }
    }
    private val storeChangeListener: () -> Unit = {
        mainHandler.post {
            evaluateWebJs("window.dispatchEvent(new CustomEvent('clipmax:refresh'))")
        }
    }
    private val translatorViewportLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        applySavedTranslatorButtonPosition()
        updateTranslatorButtonVisibility()
    }

    private val imeSettingsObserver = object : android.database.ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            dispatchImeOnboardingState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activityDestroyed = false

        store = ClipStore(filesDir)
        ClipStore.addChangeListener(storeChangeListener)
        runCatching {
            val prefs = CapturePreferences.preferences(this)
            CapturePreferences.cleanupExpired(store, prefs)
            CaptureExpiryReceiver.schedule(this)
        }
        runCatching {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_INPUT_METHODS),
                false,
                imeSettingsObserver
            )
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD),
                false,
                imeSettingsObserver
            )
        }

        // Wrap WebView (or native fallback) + in-app draggable translator button in a safe-inset viewport FrameLayout.
        // This physically offsets content below the Android status bar / display cutout and above
        // the navigation bar, keeping both the WebView and translator button strictly inside the app viewport.
        val container = FrameLayout(this).apply {
            setBackgroundColor(if (resolveCompanionIsDark()) 0xFF1E1D1B.toInt() else 0xFFF5F3EF.toInt())
        }
        rootContainer = container

        val viewport = FrameLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            clipChildren = true
            clipToPadding = true
        }
        viewportContainer = viewport
        val viewportParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        val floatingBtn = createTranslatorButton().apply {
            // Avoid a transient (0,0) top-left flash before first viewport measure completes.
            alpha = 0f
            visibility = View.VISIBLE
        }
        translatorButton = floatingBtn
        val haloPx = dpInt(FloatingButtonSpec.OUTER_HALO_DIAMETER_DP)
        viewport.addView(
            floatingBtn,
            FrameLayout.LayoutParams(haloPx, haloPx).apply {
                gravity = Gravity.TOP or Gravity.START
            }
        )
        viewport.addOnLayoutChangeListener(translatorViewportLayoutListener)
        container.addView(viewport, viewportParams)
        setContentView(container)
        applySystemBarTheme()
        refreshTranslatorButtonUi()

        container.setOnApplyWindowInsetsListener { _, insets ->
            val margins = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Api30SystemWindowHelper.extractSafeInsets(insets)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Api28InsetsHelper.extractSafeInsets(insets)
            } else {
                @Suppress("DEPRECATION")
                intArrayOf(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            if (viewportParams.leftMargin != margins[0] ||
                viewportParams.topMargin != margins[1] ||
                viewportParams.rightMargin != margins[2] ||
                viewportParams.bottomMargin != margins[3]
            ) {
                viewportParams.setMargins(margins[0], margins[1], margins[2], margins[3])
                viewport.layoutParams = viewportParams
                viewport.requestLayout()
            }
            insets
        }
        container.requestApplyInsets()

        handleEditIntent(intent)
        attachWebViewOrFallback(viewport)
        updateTranslatorButtonVisibility()
    }

    private fun evaluateWebJs(script: String) {
        val currentWebView = webView ?: return
        if (activityDestroyed || !isPageLoaded) return
        runCatching { currentWebView.evaluateJavascript(script, null) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        val instance = try {
            WebView(this)
        } catch (primaryErr: Throwable) {
            // Fallback for OEM ROMs where Activity resources/theme attributes crash WebView inflation.
            val fallbackContext = ContextThemeWrapper(
                applicationContext,
                android.R.style.Theme_Material_Light_NoActionBar
            )
            WebView(fallbackContext)
        }
        return instance.apply {
            setBackgroundColor(if (resolveCompanionIsDark()) 0xFF1E1D1B.toInt() else 0xFFF5F3EF.toInt())
            runCatching {
                settings.apply {
                    javaScriptEnabled = true
                    runCatching { domStorageEnabled = true }
                    runCatching { databaseEnabled = true }
                    runCatching { allowFileAccess = true }
                    runCatching { allowContentAccess = true }
                    runCatching { useWideViewPort = true }
                    runCatching { loadWithOverviewMode = true }
                    @Suppress("DEPRECATION")
                    runCatching { allowFileAccessFromFileURLs = true }
                    @Suppress("DEPRECATION")
                    runCatching { allowUniversalAccessFromFileURLs = true }
                    runCatching { cacheMode = WebSettings.LOAD_DEFAULT }
                }
            }
        }
    }

    private fun attachWebViewOrFallback(viewport: FrameLayout) {
        if (activityDestroyed) return
        clearWebViewFallback(viewport)
        tearDownWebView(viewport)

        val created = runCatching {
            val view = createConfiguredWebView()
            view.webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback

                    val intent = try {
                        fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "*/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                    } catch (e: Throwable) {
                        Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "*/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                    }

                    return try {
                        @Suppress("DEPRECATION")
                        startActivityForResult(intent, REQUEST_SELECT_FILE)
                        true
                    } catch (e: Throwable) {
                        this@MainActivity.filePathCallback?.onReceiveValue(null)
                        this@MainActivity.filePathCallback = null
                        false
                    }
                }
            }

            val bridge = AndroidBridge(this, store)
            view.addJavascriptInterface(bridge, "ClipMaxNative")

            val assetLoader = WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
                .build()

            view.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    return runCatching { assetLoader.shouldInterceptRequest(request.url) }.getOrNull()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (activityDestroyed || view !== this@MainActivity.webView) return
                    isPageLoaded = true
                    webViewRenderRetryCount = 0
                    pendingNavId?.let { id ->
                        dispatchNavEvent(id)
                        pendingNavId = null
                    }
                    evaluateWebJs("window.dispatchEvent(new CustomEvent('clipmax:refresh'))")
                    dispatchImeOnboardingState()
                    updateTranslatorButtonVisibility()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (activityDestroyed || view !== this@MainActivity.webView) return
                    if (request?.isForMainFrame == true) {
                        isPageLoaded = false
                        showNativeWebViewFallback(viewport, "Unable to render the companion view on this device.")
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    if (view !== this@MainActivity.webView) return true
                    isPageLoaded = false
                    tearDownWebView(viewport)
                    if (!activityDestroyed && webViewRenderRetryCount < 1) {
                        webViewRenderRetryCount++
                        mainHandler.post {
                            if (!activityDestroyed && viewportContainer === viewport) {
                                attachWebViewOrFallback(viewport)
                            }
                        }
                    } else if (!activityDestroyed) {
                        showNativeWebViewFallback(viewport, "System WebView stopped unexpectedly.")
                    }
                    return true
                }
            }
            view
        }.getOrNull()

        if (created == null) {
            showNativeWebViewFallback(
                viewport,
                "Android System WebView is unavailable or updating on this device."
            )
            return
        }

        webView = created
        isPageLoaded = false
        viewport.addView(
            created,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        runCatching {
            created.loadUrl(STARTUP_APP_URL)
        }.onFailure {
            showNativeWebViewFallback(
                viewport,
                "Android System WebView could not open the local workspace."
            )
        }
        translatorButton?.bringToFront()
    }

    private fun tearDownWebView(viewport: FrameLayout? = viewportContainer) {
        val current = webView ?: return
        webView = null
        isPageLoaded = false
        runCatching {
            viewport?.removeView(current)
            current.stopLoading()
            current.destroy()
        }
    }

    private fun clearWebViewFallback(viewport: FrameLayout) {
        webViewFallbackView?.let { old ->
            runCatching { viewport.removeView(old) }
        }
        webViewFallbackView = null
    }

    private fun showNativeWebViewFallback(viewport: FrameLayout, reason: String) {
        tearDownWebView(viewport)
        clearWebViewFallback(viewport)

        val isDark = resolveCompanionIsDark()
        val bgColor = if (isDark) 0xFF1E1D1B.toInt() else 0xFFF5F3EF.toInt()
        val cardColor = if (isDark) 0xFF2B2A27.toInt() else 0xFFFFFFFF.toInt()
        val textPrimary = if (isDark) 0xFFEDEBE7.toInt() else 0xFF211F1C.toInt()
        val textSecondary = if (isDark) 0xFFA19D96.toInt() else 0xFF66625B.toInt()
        val borderColor = if (isDark) 0x1FFFFFFF else 0x1F000000
        val accentBg = 0xFF315C52.toInt()

        val clipCount = runCatching { store.listItems().size }.getOrDefault(0)
        val locale = currentAppUiLocale()
        val isAr = AppUiStrings.isArabic(locale)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(bgColor)
            val pad = dpInt(24f)
            setPadding(pad, pad, pad, pad)
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cardColor)
                cornerRadius = dp(16f)
                setStroke(dpInt(1f), borderColor)
            }
            val cPad = dpInt(20f)
            setPadding(cPad, cPad, cPad, cPad)
        }

        val titleTv = TextView(this).apply {
            text = "ClipMax"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        }
        val subtitleTv = TextView(this).apply {
            text = if (isAr) {
                "متصفح النظام (WebView) غير متاح أو قيد التحديث حالياً على هذا الجهاز.\nالمقاطع المحفوظة بأمان: $clipCount"
            } else {
                "$reason\nClipMax keyboard and storage ($clipCount saved clips) remain active."
            }
            textSize = 14f
            setTextColor(textSecondary)
            setPadding(0, dpInt(8f), 0, dpInt(16f))
        }

        fun makeActionButton(label: String, primary: Boolean, onClick: () -> Unit): Button {
            return Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (primary) Color.WHITE else textPrimary)
                background = GradientDrawable().apply {
                    setColor(if (primary) accentBg else Color.TRANSPARENT)
                    cornerRadius = dp(12f)
                    if (!primary) setStroke(dpInt(1f), borderColor)
                }
                setOnClickListener { onClick() }
            }
        }

        val enableBtn = makeActionButton(
            if (isAr) "تفعيل لوحة مفاتيح ClipMax" else "Open Keyboard Settings",
            primary = true
        ) {
            runCatching {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            }
        }
        val selectBtn = makeActionButton(
            if (isAr) "اختيار لوحة المفاتيح" else "Select Input Method",
            primary = false
        ) {
            runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showInputMethodPicker()
            }
        }
        val retryBtn = makeActionButton(
            if (isAr) "إعادة المحاولة" else "Retry Companion UI",
            primary = false
        ) {
            webViewRenderRetryCount = 0
            attachWebViewOrFallback(viewport)
        }

        card.addView(titleTv)
        card.addView(subtitleTv)
        val btnParams = { topDp: Float ->
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpInt(topDp)
            }
        }
        card.addView(enableBtn, btnParams(0f))
        card.addView(selectBtn, btnParams(10f))
        card.addView(retryBtn, btnParams(10f))
        panel.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        webViewFallbackView = panel
        viewport.addView(
            panel,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        translatorButton?.bringToFront()
    }

    private fun updateTranslatorButtonVisibility() {
        val btn = translatorButton ?: return
        if (btn.visibility != View.VISIBLE) {
            btn.visibility = View.VISIBLE
        }
        if (translatorPositionInitialized && btn.alpha < 1f) {
            btn.alpha = 1f
        }
        btn.bringToFront()
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun dpInt(value: Float): Int = dp(value).toInt().coerceAtLeast(1)

    private fun areMotionAnimationsEnabled(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled()) {
            return false
        }
        val scale = runCatching {
            Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        return scale > 0f
    }

    private fun currentAppUiLocale(): String {
        val prefs = getSharedPreferences(SettingsPanelSpec.PREF_FILE, Context.MODE_PRIVATE)
        val raw = runCatching {
            prefs.getString(SettingsPanelSpec.PREF_APP_UI_LOCALE, SettingsPanelSpec.UI_LOCALE_ENGLISH)
        }.getOrNull()
        return SettingsPanelSpec.normalizeAppUiLocale(raw)
    }

    private fun toggleAppUiLocaleFromButton() {
        val current = currentAppUiLocale()
        val next = FloatingButtonSpec.toggleLocale(current)
        val prefs = getSharedPreferences(SettingsPanelSpec.PREF_FILE, Context.MODE_PRIVATE)
        prefs.edit().putString(SettingsPanelSpec.PREF_APP_UI_LOCALE, next).apply()
        refreshTranslatorButtonUi()
        evaluateWebJs(
            "window.dispatchEvent(new CustomEvent('clipmax:uiLocaleChanged', { detail: { locale: '$next' } }))"
        )
    }

    private fun translatorEdgeMarginPx(): Float = dp(FloatingButtonSpec.EDGE_MARGIN_DP - 4f).coerceAtLeast(2f)

    private fun applySavedTranslatorButtonPosition() {
        val viewport = viewportContainer ?: return
        val btn = translatorButton ?: return
        val machine = translatorDragMachine
        if (machine != null && machine.isTracking) return
        val vw = viewport.width.toFloat()
        val vh = viewport.height.toFloat()
        if (vw <= 1f || vh <= 1f) return
        val btnSize = (btn.width.takeIf { it > 0 } ?: dpInt(FloatingButtonSpec.OUTER_HALO_DIAMETER_DP)).toFloat()
        val prefs = getSharedPreferences(SettingsPanelSpec.PREF_FILE, Context.MODE_PRIVATE)
        val xFrac = runCatching {
            prefs.getFloat(FloatingButtonSpec.PREF_BUTTON_X_FRACTION, FloatingButtonSpec.DEFAULT_X_FRACTION)
        }.getOrDefault(FloatingButtonSpec.DEFAULT_X_FRACTION)
        val yFrac = runCatching {
            prefs.getFloat(FloatingButtonSpec.PREF_BUTTON_Y_FRACTION, FloatingButtonSpec.DEFAULT_Y_FRACTION)
        }.getOrDefault(FloatingButtonSpec.DEFAULT_Y_FRACTION)
        val pos = FloatingButtonSpec.fromFractions(
            xFraction = xFrac,
            yFraction = yFrac,
            viewportWidth = vw,
            viewportHeight = vh,
            buttonSize = btnSize,
            margin = translatorEdgeMarginPx()
        )
        btn.x = pos.x
        btn.y = pos.y
        if (!translatorPositionInitialized) {
            translatorPositionInitialized = true
            btn.alpha = 1f
        }
    }

    private fun startTranslatorShineSchedule() {
        mainHandler.removeCallbacks(translatorShineRunnable)
        if (!activityDestroyed && isForegroundResumed && areMotionAnimationsEnabled()) {
            mainHandler.postDelayed(translatorShineRunnable, INITIAL_SHINE_DELAY_MS)
        }
    }

    private fun stopTranslatorShineSchedule() {
        mainHandler.removeCallbacks(translatorShineRunnable)
        activeShineAnimator?.cancel()
        activeShineAnimator = null
        translatorShineView?.let { shine ->
            shine.alpha = 0f
            shine.translationX = -dp(FloatingButtonSpec.BUTTON_DIAMETER_DP * 1.2f)
        }
        translatorGlowView?.let { glow ->
            glow.alpha = 0.85f
            glow.scaleX = 1f
            glow.scaleY = 1f
        }
    }

    private fun playTranslatorLivingShine() {
        val shine = translatorShineView ?: return
        val glow = translatorGlowView
        val machine = translatorDragMachine
        if (activityDestroyed || !isForegroundResumed || (machine != null && machine.isTracking)) return
        if (!areMotionAnimationsEnabled()) return

        activeShineAnimator?.cancel()
        val travel = dp(FloatingButtonSpec.BUTTON_DIAMETER_DP * 1.25f)
        shine.translationX = -travel
        shine.alpha = 0f

        val sweepX = ObjectAnimator.ofFloat(shine, View.TRANSLATION_X, -travel, travel).apply {
            duration = FloatingButtonSpec.SHINE_SWEEP_DURATION_MS
            interpolator = AccelerateDecelerateInterpolator()
        }
        val sweepAlpha = ObjectAnimator.ofFloat(shine, View.ALPHA, 0f, 0.92f, 0.92f, 0f).apply {
            duration = FloatingButtonSpec.SHINE_SWEEP_DURATION_MS
        }

        val anims = mutableListOf<android.animation.Animator>(sweepX, sweepAlpha)
        if (glow != null) {
            anims += ObjectAnimator.ofFloat(glow, View.ALPHA, 0.80f, 1f, 0.80f).apply {
                duration = 1400L
                interpolator = AccelerateDecelerateInterpolator()
            }
            anims += ObjectAnimator.ofFloat(glow, View.SCALE_X, 0.97f, 1.05f, 0.97f).apply {
                duration = 1400L
                interpolator = AccelerateDecelerateInterpolator()
            }
            anims += ObjectAnimator.ofFloat(glow, View.SCALE_Y, 0.97f, 1.05f, 0.97f).apply {
                duration = 1400L
                interpolator = AccelerateDecelerateInterpolator()
            }
        }

        activeShineAnimator = AnimatorSet().apply {
            playTogether(anims)
            start()
        }
    }

    private fun animateTranslatorButtonTap() {
        val host = translatorButton ?: return
        if (!areMotionAnimationsEnabled()) {
            host.scaleX = 1f
            host.scaleY = 1f
            return
        }
        activeTapAnimator?.cancel()
        val peak = FloatingButtonSpec.TAP_SCALE_PEAK
        val expand = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(host, View.SCALE_X, host.scaleX, peak),
                ObjectAnimator.ofFloat(host, View.SCALE_Y, host.scaleY, peak)
            )
            duration = 110L
            interpolator = DecelerateInterpolator()
        }
        val settle = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(host, View.SCALE_X, peak, 1f),
                ObjectAnimator.ofFloat(host, View.SCALE_Y, peak, 1f)
            )
            duration = 185L
            interpolator = DecelerateInterpolator()
        }
        activeTapAnimator = AnimatorSet().apply {
            playSequentially(expand, settle)
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createTranslatorButton(): FrameLayout {
        val haloPx = dpInt(FloatingButtonSpec.OUTER_HALO_DIAMETER_DP)
        val circlePx = dpInt(FloatingButtonSpec.BUTTON_DIAMETER_DP)
        val touchSlopPx = dp(FloatingButtonSpec.TOUCH_SLOP_DP)
        val machine = FloatingButtonSpec.DragStateMachine(touchSlopPx)
        translatorDragMachine = machine

        val host = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            isClickable = true
            isFocusable = true
        }

        val glow = View(this).apply {
            alpha = 0.85f
        }
        translatorGlowView = glow
        host.addView(glow, FrameLayout.LayoutParams(haloPx, haloPx, Gravity.CENTER))

        val circle = FrameLayout(this).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                elevation = dp(8f)
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
            }
        }
        translatorCircleView = circle

        val specularInset = dpInt(2f)
        val specular = View(this)
        translatorSpecularView = specular
        circle.addView(
            specular,
            FrameLayout.LayoutParams(
                circlePx - specularInset * 2,
                (circlePx * 0.62f).toInt().coerceAtLeast(1),
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = specularInset
            }
        )

        val innerRim = View(this)
        translatorInnerRimView = innerRim
        circle.addView(
            innerRim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                val rimMargin = dpInt(1f)
                setMargins(rimMargin, rimMargin, rimMargin, rimMargin)
            }
        )

        val shine = View(this).apply {
            rotation = 26f
            alpha = 0f
            translationX = -dp(FloatingButtonSpec.BUTTON_DIAMETER_DP * 1.2f)
        }
        translatorShineView = shine
        circle.addView(
            shine,
            FrameLayout.LayoutParams(
                (circlePx * 0.56f).toInt().coerceAtLeast(1),
                (circlePx * 1.75f).toInt().coerceAtLeast(1),
                Gravity.CENTER
            )
        )

        val tv = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            textDirection = View.TEXT_DIRECTION_LTR
            setSingleLine(true)
        }
        translatorLabelTv = tv
        circle.addView(
            tv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        host.addView(circle, FrameLayout.LayoutParams(circlePx, circlePx, Gravity.CENTER))

        host.setOnClickListener {
            toggleAppUiLocaleFromButton()
        }

        host.setOnTouchListener { v, event ->
            val viewport = viewportContainer ?: return@setOnTouchListener false
            val vw = viewport.width.toFloat()
            val vh = viewport.height.toFloat()
            val btnSize = (v.width.takeIf { it > 0 } ?: haloPx).toFloat()
            val margin = translatorEdgeMarginPx()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeTapAnimator?.cancel()
                    machine.onDown(event.rawX, event.rawY, v.x, v.y)
                    if (areMotionAnimationsEnabled()) {
                        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(75L).start()
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val pos = machine.onMove(
                        rawX = event.rawX,
                        rawY = event.rawY,
                        viewportWidth = vw,
                        viewportHeight = vh,
                        buttonSize = btnSize,
                        margin = margin
                    )
                    if (machine.hasDragged) {
                        if (v.scaleX != 1f || v.scaleY != 1f) {
                            v.animate().scaleX(1f).scaleY(1f).setDuration(90L).start()
                        }
                        v.x = pos.x
                        v.y = pos.y
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val outcome = machine.onUp(
                        viewportWidth = vw,
                        viewportHeight = vh,
                        buttonSize = btnSize,
                        margin = margin
                    )
                    if (outcome.persistPosition) {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                        v.x = outcome.finalPosition.x
                        v.y = outcome.finalPosition.y
                        val fractions = FloatingButtonSpec.toFractions(
                            x = outcome.finalPosition.x,
                            y = outcome.finalPosition.y,
                            viewportWidth = vw,
                            viewportHeight = vh,
                            buttonSize = btnSize,
                            margin = margin
                        )
                        getSharedPreferences(SettingsPanelSpec.PREF_FILE, Context.MODE_PRIVATE)
                            .edit()
                            .putFloat(FloatingButtonSpec.PREF_BUTTON_X_FRACTION, fractions.xFraction)
                            .putFloat(FloatingButtonSpec.PREF_BUTTON_Y_FRACTION, fractions.yFraction)
                            .apply()
                    } else if (outcome.triggerTap) {
                        v.animate().cancel()
                        animateTranslatorButtonTap()
                        v.performClick()
                    } else {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                    machine.onCancel()
                    applySavedTranslatorButtonPosition()
                    true
                }
                else -> false
            }
        }

        return host
    }

    fun refreshTranslatorButtonUi() {
        val host = translatorButton ?: return
        val circle = translatorCircleView ?: return
        val glow = translatorGlowView ?: return
        val specular = translatorSpecularView
        val innerRim = translatorInnerRimView
        val shine = translatorShineView
        val tv = translatorLabelTv ?: return

        val prefs = getSharedPreferences(SettingsPanelSpec.PREF_FILE, Context.MODE_PRIVATE)
        val savedTheme = runCatching { prefs.getString(SettingsPanelSpec.PREF_APP_THEME, "system") }.getOrNull()
        val palette = KeyboardLayoutSpec.resolveThemePalette(savedTheme, isSystemNight())
        val style = FloatingButtonSpec.resolveStyle(palette)
        val locale = currentAppUiLocale()

        val label = FloatingButtonSpec.buttonLabelForLocale(locale)
        tv.text = label
        tv.setTextColor(style.textColor)
        tv.textSize = if (AppUiStrings.isArabic(locale)) 11.5f else 12.5f
        tv.setShadowLayer(
            dp(1.5f),
            0f,
            dp(0.5f),
            if (palette.isNightMode) 0x80000000.toInt() else 0x40FFFFFF.toInt()
        )
        host.contentDescription = AppUiStrings.translatorButtonA11y(locale)

        glow.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = dp(FloatingButtonSpec.OUTER_HALO_DIAMETER_DP / 2f)
            colors = intArrayOf(style.glowInnerColor, style.glowMidColor, Color.TRANSPARENT)
        }
        circle.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(style.glassTopColor, style.glassMidColor, style.glassBottomColor)
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(dpInt(1.35f), style.buttonBorderColor)
        }
        specular?.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(style.specularTopColor, 0x14FFFFFF, Color.TRANSPARENT)
        ).apply {
            shape = GradientDrawable.OVAL
        }
        innerRim?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dpInt(1f), style.rimHighlightColor)
        }
        shine?.background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.TRANSPARENT, style.shineColor, Color.TRANSPARENT)
        )
        host.bringToFront()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleEditIntent(intent)
    }

    fun launchBackupZipExport(suggestedFilename: String): Boolean {
        if (activityDestroyed || isFinishing) return false
        val safeName = suggestedFilename.trim()
            .ifEmpty { "clipmax-backup.zip" }
            .let { if (it.endsWith(".zip", ignoreCase = true)) it else "$it.zip" }
        mainHandler.post {
            if (activityDestroyed || isFinishing) return@post
            try {
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                    putExtra(Intent.EXTRA_TITLE, safeName)
                }
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQUEST_CREATE_BACKUP_ZIP)
            } catch (t: Throwable) {
                emitSafError("backup_zip", t, "Unable to open the system file saver.")
            }
        }
        return true
    }

    fun launchClipTextExport(itemId: String, suggestedFilename: String): Boolean {
        if (activityDestroyed || isFinishing) return false
        val safeName = suggestedFilename.trim()
            .ifEmpty { "clipmax-export.txt" }
            .let { if (it.endsWith(".txt", ignoreCase = true)) it else "$it.txt" }
        mainHandler.post {
            if (activityDestroyed || isFinishing) return@post
            pendingExportItemId = itemId
            pendingExportFilename = safeName
            try {
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TITLE, safeName)
                }
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQUEST_EXPORT_CLIP_TXT)
            } catch (t: Throwable) {
                pendingExportItemId = null
                pendingExportFilename = null
                emitSafError("export_txt", t, "Unable to open the system file saver.")
            }
        }
        return true
    }

    fun launchBackupRestorePicker(): Boolean {
        if (activityDestroyed || isFinishing) return false
        mainHandler.post {
            if (activityDestroyed || isFinishing) return@post
            try {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf(
                            "application/zip",
                            "application/x-zip-compressed",
                            "application/json",
                            "application/octet-stream",
                            "text/plain"
                        )
                    )
                }
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQUEST_OPEN_RESTORE_ARCHIVE)
            } catch (t: Throwable) {
                emitSafError("restore", t, "Unable to open the system file picker.")
            }
        }
        return true
    }

    private fun openOutputStreamSafely(uri: Uri): OutputStream {
        return try {
            contentResolver.openOutputStream(uri, "wt")
                ?: throw java.io.IOException("Destination provider returned a null output stream.")
        } catch (_: UnsupportedOperationException) {
            contentResolver.openOutputStream(uri)
                ?: throw java.io.IOException("Destination provider returned a null output stream.")
        } catch (_: IllegalArgumentException) {
            contentResolver.openOutputStream(uri)
                ?: throw java.io.IOException("Destination provider returned a null output stream.")
        }
    }

    private fun queryDocumentDisplayInfo(uri: Uri): Pair<String?, Long?> {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null to null
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else null
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else null
                name to size
            } ?: (null to null)
        }.getOrDefault(null to null)
    }

    private fun cleanupIncompleteSafDocument(uri: Uri) {
        runCatching {
            DocumentsContract.deleteDocument(contentResolver, uri)
        }
    }

    private fun classifyStorageError(t: Throwable): String {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is ErrnoException && (cur.errno == OsConstants.ENOSPC || cur.errno == OsConstants.EDQUOT)) {
                return "insufficient_storage"
            }
            if (cur is SecurityException) {
                return "permission_denied"
            }
            val msg = cur.message.orEmpty().lowercase()
            if (msg.contains("enospc") || msg.contains("no space") || msg.contains("quota") || msg.contains("storage full")) {
                return "insufficient_storage"
            }
            if (msg.contains("permission") || msg.contains("denied")) {
                return "permission_denied"
            }
            cur = cur.cause
        }
        return "io_error"
    }

    private fun emitSafError(op: String, t: Throwable, fallbackMsg: String) {
        val obj = JSONObject().apply {
            put("op", op)
            put("status", "error")
            put("errorCode", classifyStorageError(t))
            put("errorMessage", t.message?.takeIf { it.isNotBlank() } ?: fallbackMsg)
        }
        dispatchSafResultJson(obj)
    }

    private fun emitSafCancelled(op: String) {
        val obj = JSONObject().apply {
            put("op", op)
            put("status", "cancelled")
        }
        dispatchSafResultJson(obj)
    }

    private fun dispatchSafResultJson(payload: JSONObject) {
        mainHandler.post {
            evaluateWebJs(
                "window.dispatchEvent(new CustomEvent('clipmax:safResult', { detail: ${payload} }))"
            )
        }
    }

    private fun handleBackupZipResult(uri: Uri) {
        storageExecutor.execute {
            try {
                val prefs = CapturePreferences.preferences(this)
                val expiries = linkedMapOf<String, Long>()
                for (item in store.listItems()) {
                    if (!item.pinned && !item.isExpiryLocked) {
                        CapturePreferences.getExpiry(prefs, item.id)?.let { exp ->
                            if (exp > 0L) expiries[item.id] = exp
                        }
                    }
                }
                val summary = openOutputStreamSafely(uri).use { out ->
                    store.backupWithSummary(out, expiries)
                }
                val verification = contentResolver.openInputStream(uri)?.use { input ->
                    store.verifyBackupArchive(input)
                } ?: BackupVerificationResult(
                    valid = false,
                    itemCount = 0,
                    verifiedItems = 0,
                    formatVersion = ClipStore.BACKUP_FORMAT_VERSION,
                    hasManifest = false,
                    totalContentBytes = 0L,
                    errorMessage = "Could not re-open exported backup for verification."
                )
                if (!verification.valid || verification.verifiedItems != summary.itemCount) {
                    cleanupIncompleteSafDocument(uri)
                    val obj = JSONObject().apply {
                        put("op", "backup_zip")
                        put("status", "error")
                        put("errorCode", "verification_failed")
                        put(
                            "errorMessage",
                            verification.errorMessage ?: "Exported backup archive failed verification."
                        )
                    }
                    dispatchSafResultJson(obj)
                    return@execute
                }
                val (displayName, reportedSize) = queryDocumentDisplayInfo(uri)
                val obj = JSONObject().apply {
                    put("op", "backup_zip")
                    put("status", "success")
                    put("itemCount", summary.itemCount)
                    put("verifiedItems", verification.verifiedItems)
                    put("totalContentBytes", summary.totalContentBytes)
                    if (reportedSize != null && reportedSize >= 0L) {
                        put("bytesWritten", reportedSize)
                    }
                    if (!displayName.isNullOrBlank()) {
                        put("filename", displayName)
                    }
                }
                dispatchSafResultJson(obj)
            } catch (t: Throwable) {
                cleanupIncompleteSafDocument(uri)
                emitSafError("backup_zip", t, "Failed to save offline backup archive.")
            }
        }
    }

    private fun handleExportClipTextResult(uri: Uri, itemId: String?, fallbackName: String?) {
        if (itemId.isNullOrBlank()) {
            dispatchSafResultJson(
                JSONObject().apply {
                    put("op", "export_txt")
                    put("status", "error")
                    put("errorCode", "missing_item")
                    put("errorMessage", "No clip was selected for export.")
                }
            )
            return
        }
        storageExecutor.execute {
            try {
                val item = store.getItem(itemId)
                    ?: throw IllegalArgumentException("The selected clip no longer exists.")
                val writtenBytes = openOutputStreamSafely(uri).use { out ->
                    store.writeTextTo(item.id, out)
                }
                val verifiedBytes = contentResolver.openInputStream(uri)?.use { input ->
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                    }
                    total
                } ?: -1L

                if (verifiedBytes != writtenBytes || verifiedBytes != item.sizeBytes) {
                    cleanupIncompleteSafDocument(uri)
                    dispatchSafResultJson(
                        JSONObject().apply {
                            put("op", "export_txt")
                            put("status", "error")
                            put("errorCode", "verification_failed")
                            put("errorMessage", "Exported file size verification failed ($verifiedBytes vs $writtenBytes bytes).")
                        }
                    )
                    return@execute
                }
                val (displayName, _) = queryDocumentDisplayInfo(uri)
                dispatchSafResultJson(
                    JSONObject().apply {
                        put("op", "export_txt")
                        put("status", "success")
                        put("bytesWritten", writtenBytes)
                        put("filename", displayName ?: fallbackName ?: "${item.title}.txt")
                    }
                )
            } catch (t: Throwable) {
                cleanupIncompleteSafDocument(uri)
                emitSafError("export_txt", t, "Failed to export .txt file.")
            }
        }
    }

    private fun looksLikeJsonBackup(uri: Uri, mimeType: String?, displayName: String?): Boolean {
        if (mimeType != null && mimeType.equals("application/json", ignoreCase = true)) return true
        val peekBytes = ByteArray(64)
        val n = runCatching {
            contentResolver.openInputStream(uri)?.use { it.read(peekBytes) } ?: 0
        }.getOrDefault(0)
        if (n >= 2 && peekBytes[0] == 'P'.code.toByte() && peekBytes[1] == 'K'.code.toByte()) {
            return false
        }
        for (i in 0 until n) {
            val ch = peekBytes[i].toInt().toChar()
            if (ch.isWhitespace()) continue
            if (ch == '[' || ch == '{') return true
            break
        }
        return displayName?.endsWith(".json", ignoreCase = true) == true
    }

    private fun handleRestoreArchiveResult(uri: Uri) {
        storageExecutor.execute {
            try {
                val mime = runCatching { contentResolver.getType(uri) }.getOrNull()
                val (displayName, _) = queryDocumentDisplayInfo(uri)
                val isJson = looksLikeJsonBackup(uri, mime, displayName)
                val restoreResult = contentResolver.openInputStream(uri)?.use { input ->
                    if (isJson) {
                        store.restoreJsonBackup(input)
                    } else {
                        store.restoreDetailed(input)
                    }
                } ?: throw java.io.IOException("Could not open selected backup file.")

                if (restoreResult.restoredExpiries.isNotEmpty()) {
                    val prefs = CapturePreferences.preferences(this)
                    restoreResult.restoredExpiries.forEach { (id, exp) ->
                        CapturePreferences.setExpiry(prefs, id, exp)
                    }
                    CapturePreferences.cleanupExpired(store, prefs)
                    CaptureExpiryReceiver.schedule(this)
                }

                mainHandler.post {
                    evaluateWebJs("window.dispatchEvent(new CustomEvent('clipmax:refresh'))")
                }
                dispatchSafResultJson(
                    JSONObject().apply {
                        put("op", "restore")
                        put("status", "success")
                        put("restoredCount", restoreResult.restoredCount)
                        put("skippedCount", restoreResult.skippedCount)
                        put("warnings", JSONArray(restoreResult.warnings))
                        if (!displayName.isNullOrBlank()) {
                            put("filename", displayName)
                        }
                    }
                )
            } catch (t: Throwable) {
                emitSafError("restore", t, "Failed to restore backup archive.")
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQUEST_SELECT_FILE -> {
                val callback = filePathCallback ?: return
                val results: Array<Uri>? = if (resultCode == RESULT_OK && data != null) {
                    val clipData = data.clipData
                    if (clipData != null && clipData.itemCount > 0) {
                        Array(clipData.itemCount) { i -> clipData.getItemAt(i).uri }
                    } else {
                        data.data?.let { arrayOf(it) }
                    }
                } else {
                    null
                }
                callback.onReceiveValue(results)
                filePathCallback = null
            }
            REQUEST_CREATE_BACKUP_ZIP -> {
                val uri = if (resultCode == RESULT_OK) data?.data else null
                if (uri == null) {
                    emitSafCancelled("backup_zip")
                } else {
                    handleBackupZipResult(uri)
                }
            }
            REQUEST_EXPORT_CLIP_TXT -> {
                val itemId = pendingExportItemId
                val fallbackName = pendingExportFilename
                pendingExportItemId = null
                pendingExportFilename = null
                val uri = if (resultCode == RESULT_OK) data?.data else null
                if (uri == null) {
                    emitSafCancelled("export_txt")
                } else {
                    handleExportClipTextResult(uri, itemId, fallbackName)
                }
            }
            REQUEST_OPEN_RESTORE_ARCHIVE -> {
                val uri = if (resultCode == RESULT_OK) data?.data else null
                if (uri == null) {
                    emitSafCancelled("restore")
                } else {
                    handleRestoreArchiveResult(uri)
                }
            }
        }
    }

    private fun isSystemNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun resolveCompanionIsDark(): Boolean {
        val prefs = getSharedPreferences(SettingsPanelSpec.PREF_FILE, Context.MODE_PRIVATE)
        val saved = runCatching { prefs.getString(SettingsPanelSpec.PREF_APP_THEME, "system") }.getOrNull()
        return KeyboardLayoutSpec.resolveThemePalette(saved, isSystemNight()).isNightMode
    }

    fun applySystemBarTheme() {
        val isDark = resolveCompanionIsDark()
        val barColor = if (isDark) 0xFF1E1D1B.toInt() else 0xFFF5F3EF.toInt()
        runCatching {
            window.statusBarColor = barColor
            window.navigationBarColor = barColor
        }
        rootContainer?.setBackgroundColor(barColor)
        webView?.setBackgroundColor(barColor)
        refreshTranslatorButtonUi()
        val lightBars = !isDark
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Api30SystemWindowHelper.applySystemBarAppearance(window, lightBars)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                @Suppress("DEPRECATION")
                var vis = window.decorView.systemUiVisibility
                @Suppress("DEPRECATION")
                vis = if (lightBars) {
                    vis or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                } else {
                    vis and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                }
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = vis
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarTheme()
        applySavedTranslatorButtonPosition()
        updateTranslatorButtonVisibility()
        val systemDark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        evaluateWebJs(
            "window.dispatchEvent(new CustomEvent('clipmax:systemThemeChanged', { detail: { systemDark: $systemDark } }))"
        )
    }

    override fun onResume() {
        super.onResume()
        isForegroundResumed = true
        applySystemBarTheme()
        applySavedTranslatorButtonPosition()
        updateTranslatorButtonVisibility()
        startTranslatorShineSchedule()
        if (isPageLoaded) {
            // Inform the React UI that native state may have been updated (e.g. by IME service)
            evaluateWebJs("window.dispatchEvent(new CustomEvent('clipmax:refresh'))")
            dispatchImeOnboardingState()
            scheduleOnboardingRecheckIfNeeded()
        }
    }

    override fun onPause() {
        isForegroundResumed = false
        stopTranslatorShineSchedule()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            updateTranslatorButtonVisibility()
            dispatchImeOnboardingState()
            scheduleOnboardingRecheckIfNeeded()
            ClipboardCaptureCoordinator.captureCurrentClipboard(
                context = this,
                source = CaptureSource.CLIPBOARD_POLL
            ) { outcome ->
                if (!activityDestroyed && outcome != null && outcome.savedCount > 0) {
                    evaluateWebJs("window.dispatchEvent(new CustomEvent('clipmax:refresh'))")
                }
            }
        }
    }

    private fun scheduleOnboardingRecheckIfNeeded() {
        val state = runCatching { OnboardingStore.getReconciledState(this) }.getOrNull() ?: return
        if (!state.completed) {
            mainHandler.removeCallbacks(onboardingRecheckRunnable)
            mainHandler.postDelayed(onboardingRecheckRunnable, 200L)
        }
    }

    private fun dispatchImeOnboardingState() {
        if (activityDestroyed || !isPageLoaded || webView == null) return
        updateTranslatorButtonVisibility()
        val json = runCatching {
            OnboardingStore.toJson(OnboardingStore.getReconciledState(this))
        }.getOrNull() ?: return
        evaluateWebJs("window.dispatchEvent(new CustomEvent('clipmax:imeStatusChanged', { detail: $json }))")
    }

    private fun handleEditIntent(intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_EDIT_ITEM_ID) ?: return
        if (isPageLoaded) {
            dispatchNavEvent(id)
        } else {
            pendingNavId = id
        }
    }

    private fun dispatchNavEvent(id: String) {
        val safeId = id.replace("'", "\\'")
        val js = """
            window.dispatchEvent(new CustomEvent('clipmax:nav', {
                detail: { screen: 'editor', id: '$safeId' }
            }));
        """.trimIndent()
        evaluateWebJs(js)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val currentWebView = webView
        if (currentWebView != null && runCatching { currentWebView.canGoBack() }.getOrDefault(false)) {
            currentWebView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        activityDestroyed = true
        isForegroundResumed = false
        mainHandler.removeCallbacks(onboardingRecheckRunnable)
        stopTranslatorShineSchedule()
        activeTapAnimator?.cancel()
        activeTapAnimator = null
        viewportContainer?.removeOnLayoutChangeListener(translatorViewportLayoutListener)
        ClipStore.removeChangeListener(storeChangeListener)
        runCatching { contentResolver.unregisterContentObserver(imeSettingsObserver) }
        storageExecutor.shutdown()
        tearDownWebView()
        super.onDestroy()
    }

    @TargetApi(Build.VERSION_CODES.P)
    private object Api28InsetsHelper {
        @Suppress("DEPRECATION")
        fun extractSafeInsets(insets: WindowInsets): IntArray {
            val cutout = runCatching { insets.displayCutout }.getOrNull()
            return intArrayOf(
                maxOf(insets.systemWindowInsetLeft, cutout?.safeInsetLeft ?: 0),
                maxOf(insets.systemWindowInsetTop, cutout?.safeInsetTop ?: 0),
                maxOf(insets.systemWindowInsetRight, cutout?.safeInsetRight ?: 0),
                maxOf(insets.systemWindowInsetBottom, cutout?.safeInsetBottom ?: 0)
            )
        }
    }

    @TargetApi(Build.VERSION_CODES.R)
    private object Api30SystemWindowHelper {
        fun extractSafeInsets(insets: WindowInsets): IntArray {
            val sysBars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            return intArrayOf(sysBars.left, sysBars.top, sysBars.right, sysBars.bottom)
        }

        fun applySystemBarAppearance(window: Window, lightBars: Boolean) {
            runCatching {
                val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(
                    if (lightBars) mask else 0,
                    mask
                )
            }
        }
    }
}
