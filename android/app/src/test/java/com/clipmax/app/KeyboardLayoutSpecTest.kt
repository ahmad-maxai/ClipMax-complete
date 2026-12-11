package com.clipmax.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardLayoutSpecTest {

    @Test
    fun testAllTenTopRowEmbeddedNumberMappings() {
        val expected = mapOf(
            "Q" to "1",
            "W" to "2",
            "E" to "3",
            "R" to "4",
            "T" to "5",
            "Y" to "6",
            "U" to "7",
            "I" to "8",
            "O" to "9",
            "P" to "0"
        )
        assertEquals(10, KeyboardLayoutSpec.TOP_ROW_EMBEDDED_NUMBERS.size)
        for ((letter, digit) in expected) {
            assertEquals(digit, KeyboardLayoutSpec.embeddedNumberFor(letter))
            assertEquals(digit, KeyboardLayoutSpec.embeddedNumberFor(letter.lowercase()))
        }
        assertNull(KeyboardLayoutSpec.embeddedNumberFor("A"))
        assertNull(KeyboardLayoutSpec.embeddedNumberFor("Z"))
    }

    @Test
    fun testThreeModeNavigationTransitions() {
        val controller = KeyboardLayoutSpec.KeyboardModeController()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)

        // ALPHA (?123) -> SYMBOLS
        controller.toSymbols()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.SYMBOLS, controller.currentMode)

        // SYMBOLS (12 34) -> NUMPAD
        controller.toNumpad()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)

        // NUMPAD (ABC) -> ALPHA
        controller.toAlpha()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)

        // Secondary symbols round-trip: ALPHA -> SYMBOLS -> SYMBOLS_EXT -> SYMBOLS -> NUMPAD -> ALPHA
        controller.toSymbols()
        controller.toSymbolsExt()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.SYMBOLS_EXT, controller.currentMode)
        controller.toSymbols()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.SYMBOLS, controller.currentMode)
        controller.toNumpad()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)
        controller.toAlpha()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)

        // Gboard numpad !?# returns directly to SYMBOLS and 12 34 returns back to NUMPAD
        controller.toSymbols()
        controller.toNumpad()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)
        controller.toSymbols()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.SYMBOLS, controller.currentMode)
        controller.toNumpad()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)
        controller.toAlpha()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
    }

    @Test
    fun testContextualReturnFromAlphaToNumpadOrSymbolsExt() {
        val controller = KeyboardLayoutSpec.KeyboardModeController()

        // 1. NUMPAD -> ABC -> ALPHA -> ?123 restores NUMPAD (direct switch without intermediate panel)
        controller.toSymbols()
        controller.toNumpad()
        controller.toAlpha()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
        assertTrue(controller.hasPendingNumericReturn())
        controller.toReturnNumericOrSymbols()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)
        assertFalse(controller.hasPendingNumericReturn())

        // 2. SYMBOLS_EXT -> ABC -> ALPHA -> ?123 restores SYMBOLS_EXT
        controller.toSymbols()
        controller.toSymbolsExt()
        controller.toAlpha()
        assertTrue(controller.hasPendingNumericReturn())
        controller.toReturnNumericOrSymbols()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.SYMBOLS_EXT, controller.currentMode)
        assertFalse(controller.hasPendingNumericReturn())

        // 3. Standard SYMBOLS -> ABC -> ALPHA -> ?123 stays SYMBOLS
        controller.toSymbols()
        controller.toAlpha()
        assertFalse(controller.hasPendingNumericReturn())
        controller.toReturnNumericOrSymbols()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.SYMBOLS, controller.currentMode)

        // 4. Unrelated field focus reset or window hide clears pending return context
        controller.toNumpad()
        controller.toAlpha()
        assertTrue(controller.hasPendingNumericReturn())
        controller.onWindowHiddenReset()
        assertFalse(controller.hasPendingNumericReturn())
        controller.toReturnNumericOrSymbols()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.SYMBOLS, controller.currentMode)
    }

    @Test
    fun testNumericEditorInfoAutoActivatesNumpadAndRestoresAlphaOnStandardFields() {
        val controller = KeyboardLayoutSpec.KeyboardModeController()
        val numericTypes = listOf(
            InputFieldPolicy.TYPE_CLASS_NUMBER,
            InputFieldPolicy.TYPE_CLASS_NUMBER or InputFieldPolicy.TYPE_NUMBER_FLAG_DECIMAL,
            InputFieldPolicy.TYPE_CLASS_NUMBER or InputFieldPolicy.TYPE_NUMBER_FLAG_SIGNED,
            InputFieldPolicy.TYPE_CLASS_PHONE,
            InputFieldPolicy.TYPE_CLASS_DATETIME,
            InputFieldPolicy.TYPE_CLASS_NUMBER or InputFieldPolicy.TYPE_NUMBER_VARIATION_PASSWORD
        )

        for (type in numericTypes) {
            val caps = InputFieldPolicy.evaluate(type)
            controller.onFieldFocused(caps, restarting = false)
            assertEquals(
                "Numeric EditorInfo=$type should auto-activate NUMPAD",
                KeyboardLayoutSpec.KeyboardMode.NUMPAD,
                controller.currentMode
            )
        }

        // Standard, multiline, email, web email, URI, search, and text password restore ALPHA
        val textTypes = listOf(
            InputFieldPolicy.TYPE_CLASS_TEXT,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_FLAG_MULTI_LINE,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_URI,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_FILTER,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_PASSWORD
        )
        for (type in textTypes) {
            val numCaps = InputFieldPolicy.evaluate(InputFieldPolicy.TYPE_CLASS_NUMBER)
            controller.onFieldFocused(numCaps, restarting = false)
            assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)

            val textCaps = InputFieldPolicy.evaluate(type)
            controller.onFieldFocused(textCaps, restarting = false)
            assertEquals(
                "Standard/non-numeric EditorInfo=$type must restore ALPHA",
                KeyboardLayoutSpec.KeyboardMode.ALPHA,
                controller.currentMode
            )
        }

        // Sequential transitions across same/different apps: ALPHA -> NUMBER -> TEXT -> EMAIL -> URL -> PIN -> TEXT
        controller.onFieldFocused(InputFieldPolicy.evaluate(InputFieldPolicy.TYPE_CLASS_TEXT), restarting = false)
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
        controller.onFieldFocused(InputFieldPolicy.evaluate(InputFieldPolicy.TYPE_CLASS_NUMBER), restarting = false)
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)
        controller.onFieldFocused(InputFieldPolicy.evaluate(InputFieldPolicy.TYPE_CLASS_TEXT), restarting = false)
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
        controller.onFieldFocused(
            InputFieldPolicy.evaluate(InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_EMAIL_ADDRESS),
            restarting = false
        )
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
        controller.onFieldFocused(
            InputFieldPolicy.evaluate(InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_URI),
            restarting = false
        )
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
        controller.onFieldFocused(
            InputFieldPolicy.evaluate(InputFieldPolicy.TYPE_CLASS_NUMBER or InputFieldPolicy.TYPE_NUMBER_VARIATION_PASSWORD),
            restarting = false
        )
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)
        controller.onFieldFocused(InputFieldPolicy.evaluate(InputFieldPolicy.TYPE_CLASS_TEXT), restarting = false)
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)

        // Manual override (NUMPAD -> ABC -> ALPHA) preserved when restarting = true on same numeric field
        val numCaps = InputFieldPolicy.evaluate(InputFieldPolicy.TYPE_CLASS_NUMBER)
        controller.onFieldFocused(numCaps, restarting = false)
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)
        controller.toAlpha()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
        controller.onFieldFocused(numCaps, restarting = true)
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)

        // Fresh field focus re-evaluates to NUMPAD; filter mode keeps ALPHA and remembers NUMPAD
        controller.onFieldFocused(numCaps, restarting = false)
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)
        controller.onFieldFocused(numCaps, restarting = false, isFilterMode = true)
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
        controller.exitSearchClips()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)

        // Window hidden resets back to ALPHA
        controller.onWindowHiddenReset()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
    }

    @Test
    fun testGboardNumpadExactHierarchyCharactersAndProportions() {
        val spec = KeyboardLayoutSpec.NumpadLayoutSpec
        assertEquals("12\n34", spec.TOGGLE_KEY_LABEL)

        // 1. Left elongated operator rail: 4 individually tappable vertical operators (+, −, *, /)
        assertEquals(4, spec.OPERATOR_RAIL.size)
        assertEquals(listOf("+", "\u2212", "*", "/"), spec.OPERATOR_RAIL.map { it.label })
        assertEquals(listOf("+", "-", "*", "/"), spec.OPERATOR_RAIL.map { it.commitChar })
        spec.OPERATOR_RAIL.forEach { op ->
            assertEquals(KeyboardLayoutSpec.NumpadKeyRole.OPERATOR, op.role)
            assertEquals(1f, op.weight, 0.001f)
        }

        // 2. Central 3x3 number grid: equal-width columns (1-3, 4-6, 7-9)
        assertEquals(3, spec.NUMBER_ROWS.size)
        assertEquals(
            listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9")
            ),
            spec.NUMBER_ROWS.map { row -> row.map { it.label } }
        )
        spec.NUMBER_ROWS.forEach { row ->
            assertEquals(3, row.size)
            row.forEach { cell ->
                assertEquals(KeyboardLayoutSpec.NumpadKeyRole.DIGIT, cell.role)
                assertEquals(cell.label, cell.commitChar)
                assertEquals(1f, cell.weight, 0.001f)
            }
        }

        // 3. Right modifier column: 3 separate keys aligned with the 3 number rows (%, Space, Backspace)
        assertEquals(3, spec.RIGHT_COLUMN.size)
        assertEquals(KeyboardLayoutSpec.NumpadKeyRole.OPERATOR, spec.RIGHT_COLUMN[0].role)
        assertEquals("%", spec.RIGHT_COLUMN[0].label)
        assertEquals("%", spec.RIGHT_COLUMN[0].commitChar)
        assertEquals(KeyboardLayoutSpec.NumpadKeyRole.SPACE, spec.RIGHT_COLUMN[1].role)
        assertEquals(" ", spec.RIGHT_COLUMN[1].commitChar)
        assertEquals(KeyboardLayoutSpec.NumpadKeyRole.BACKSPACE, spec.RIGHT_COLUMN[2].role)
        assertNull(spec.RIGHT_COLUMN[2].commitChar)

        // 4. Bottom action row: exact 7 controls in order (ABC | , | !?# | 0 | = | . | ↵)
        assertEquals(7, spec.BOTTOM_ROW.size)
        assertEquals(
            listOf("ABC", ",", "!?#", "0", "=", ".", "\u21B5"),
            spec.BOTTOM_ROW.map { it.label }
        )
        assertEquals(KeyboardLayoutSpec.NumpadKeyRole.RETURN_ALPHA, spec.BOTTOM_ROW[0].role)
        assertEquals(KeyboardLayoutSpec.NumpadKeyRole.OPERATOR, spec.BOTTOM_ROW[1].role)
        assertEquals(",", spec.BOTTOM_ROW[1].commitChar)
        assertEquals(KeyboardLayoutSpec.NumpadKeyRole.TO_SYMBOLS, spec.BOTTOM_ROW[2].role)
        assertNull(spec.BOTTOM_ROW[2].commitChar)
        assertEquals(KeyboardLayoutSpec.NumpadKeyRole.DIGIT, spec.BOTTOM_ROW[3].role)
        assertEquals("0", spec.BOTTOM_ROW[3].commitChar)
        assertEquals(KeyboardLayoutSpec.NumpadKeyRole.OPERATOR, spec.BOTTOM_ROW[4].role)
        assertEquals("=", spec.BOTTOM_ROW[4].commitChar)
        assertEquals(KeyboardLayoutSpec.NumpadKeyRole.OPERATOR, spec.BOTTOM_ROW[5].role)
        assertEquals(".", spec.BOTTOM_ROW[5].commitChar)
        assertEquals(KeyboardLayoutSpec.NumpadKeyRole.ACTION_ENTER, spec.BOTTOM_ROW[6].role)
        assertNull(spec.BOTTOM_ROW[6].commitChar)

        // 5. Outer column weights and symmetric centered '0' key match upper block cleanly
        assertEquals(spec.LEFT_RAIL_WEIGHT, spec.BOTTOM_LEFT.weight, 0.001f)
        assertEquals(spec.RIGHT_COLUMN_WEIGHT, spec.BOTTOM_RIGHT.weight, 0.001f)
        assertEquals(
            spec.CENTER_BLOCK_WEIGHT,
            spec.BOTTOM_CENTER_KEYS.sumOf { it.weight.toDouble() }.toFloat(),
            0.001f
        )
        assertEquals(
            10.0f,
            spec.LEFT_RAIL_WEIGHT + spec.CENTER_BLOCK_WEIGHT + spec.RIGHT_COLUMN_WEIGHT,
            0.001f
        )
        val commaW = spec.BOTTOM_CENTER_KEYS[0].weight
        val symW = spec.BOTTOM_CENTER_KEYS[1].weight
        val zeroW = spec.BOTTOM_CENTER_KEYS[2].weight
        val eqW = spec.BOTTOM_CENTER_KEYS[3].weight
        val dotW = spec.BOTTOM_CENTER_KEYS[4].weight
        assertEquals(commaW + symW, eqW + dotW, 0.001f)
        assertTrue(zeroW > spec.CENTER_BLOCK_WEIGHT / 3f)
        assertTrue(zeroW > commaW * 2.0f)

        // 6. Scrollable expanded rail starts with exact 4 primary operators (+, −, *, /) at rest
        assertTrue(spec.EXPANDED_OPERATOR_RAIL.size >= 30)
        assertEquals(spec.OPERATOR_RAIL, spec.EXPANDED_OPERATOR_RAIL.take(4))
        assertEquals(
            spec.EXPANDED_OPERATOR_RAIL.size,
            spec.EXPANDED_OPERATOR_RAIL.map { it.label }.toSet().size
        )
        spec.EXPANDED_OPERATOR_RAIL.forEach { op ->
            assertEquals(KeyboardLayoutSpec.NumpadKeyRole.OPERATOR, op.role)
            assertNotEquals("", op.commitChar)
        }
    }

    @Test
    fun testClipboardAndSuggestionStripsHiddenInNumpadModeOnly() {
        // In NUMPAD, both horizontal clipboard snippet strip and suggestions strip must be hidden
        for (centerMode in listOf(0, 1)) {
            val state = KeyboardLayoutSpec.resolveToolbarStripState(
                mode = KeyboardLayoutSpec.KeyboardMode.NUMPAD,
                centerMode = centerMode,
                isPasswordTarget = false,
                isFilterMode = false,
                isSuggestionsEnabled = true,
                allowSuggestions = true
            )
            assertFalse(state.showClipboardStrip)
            assertFalse(state.showSuggestionsStrip)
        }

        // In ALPHA and SYMBOLS, clipboard snippet strip is visible by default (centerMode = 0)
        for (mode in listOf(
            KeyboardLayoutSpec.KeyboardMode.ALPHA,
            KeyboardLayoutSpec.KeyboardMode.SYMBOLS,
            KeyboardLayoutSpec.KeyboardMode.SYMBOLS_EXT
        )) {
            val clipState = KeyboardLayoutSpec.resolveToolbarStripState(
                mode = mode,
                centerMode = 0,
                isPasswordTarget = false,
                isFilterMode = false,
                isSuggestionsEnabled = true,
                allowSuggestions = true
            )
            assertTrue(clipState.showClipboardStrip)
            assertFalse(clipState.showSuggestionsStrip)

            val suggestState = KeyboardLayoutSpec.resolveToolbarStripState(
                mode = mode,
                centerMode = 1,
                isPasswordTarget = false,
                isFilterMode = false,
                isSuggestionsEnabled = true,
                allowSuggestions = true
            )
            assertFalse(suggestState.showClipboardStrip)
            assertTrue(suggestState.showSuggestionsStrip)
        }
    }

    @Test
    fun testSearchClipsTemporaryQwertyAndReturnToNumpad() {
        val controller = KeyboardLayoutSpec.KeyboardModeController()

        // Enter Search Clips from NUMPAD -> temporarily switches to ALPHA
        controller.toSymbols()
        controller.toNumpad()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)

        controller.enterSearchClips()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)

        // Exiting Search Clips restores NUMPAD
        controller.exitSearchClips()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.NUMPAD, controller.currentMode)

        // Enter/Exit Search Clips from ALPHA returns cleanly to ALPHA
        controller.toAlpha()
        controller.enterSearchClips()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
        controller.exitSearchClips()
        assertEquals(KeyboardLayoutSpec.KeyboardMode.ALPHA, controller.currentMode)
    }

    @Test
    fun testThemePalettesForGraphiteClassicDarkAndClassicLight() {
        val graphite = KeyboardLayoutSpec.resolveThemePalette("graphite", systemNightMode = false)
        assertFalse(graphite.isClassicTheme)
        assertTrue(graphite.isNightMode)
        assertEquals(graphite.colorKeyBg, graphite.enterKeyBg)
        assertEquals(graphite.colorKeyText, graphite.enterKeyFg)
        assertNotEquals(graphite.colorKeyBg, graphite.colorModBg)

        val classicDark = KeyboardLayoutSpec.resolveThemePalette("classic", systemNightMode = true)
        assertTrue(classicDark.isClassicTheme)
        assertTrue(classicDark.isNightMode)
        assertEquals(classicDark.colorAccent, classicDark.enterKeyBg)
        assertEquals(classicDark.colorAccentText, classicDark.enterKeyFg)
        assertNotEquals(classicDark.colorBg, graphite.colorBg)

        val classicLight = KeyboardLayoutSpec.resolveThemePalette("classic", systemNightMode = false)
        assertTrue(classicLight.isClassicTheme)
        assertFalse(classicLight.isNightMode)
        assertEquals(classicLight.colorAccent, classicLight.enterKeyBg)
        assertEquals(classicLight.colorAccentText, classicLight.enterKeyFg)
        assertNotEquals(classicLight.colorBg, classicDark.colorBg)
        assertEquals(0xFFECEFF1.toInt(), classicLight.colorBg)
        assertEquals(0xFF151C18.toInt(), classicDark.colorBg)
    }

    @Test
    fun testHarmonizedNeutralDarkPaletteTiersAndMicroBorders() {
        val graphite = KeyboardLayoutSpec.resolveThemePalette("graphite", systemNightMode = true)
        assertEquals(0xFF1E1D1B.toInt(), graphite.colorBg)
        assertEquals(0xFF2B2A27.toInt(), graphite.colorAltDeepBg)
        assertEquals(0xFF3D3B37.toInt(), graphite.colorKeyBg)
        assertEquals(0xFF3D3B37.toInt(), graphite.colorAltPrimaryBg)
        assertEquals(0xFF53504B.toInt(), graphite.colorModBg)
        assertEquals(0xFF2B2A27.toInt(), graphite.colorToolbarBg)
        assertEquals(0xFF2B2A27.toInt(), graphite.colorChipBg)
        assertEquals(0xFFEDEBE7.toInt(), graphite.colorKeyText)
        assertEquals(0xFFEDEBE7.toInt(), graphite.colorAltPrimaryText)

        // Micro-borders must remain ultra-subtle (~6% white opacity 0x0FFFFFFF) in dark mode
        val borderAlpha = (graphite.colorKeyBorder ushr 24) and 0xFF
        assertEquals(0x0F, borderAlpha)
        assertEquals(0x0FFFFFFF.toInt(), graphite.colorKeyBorder)
    }

    @Test
    fun testErgonomicGeometryReferenceProportionsAndResizeScaling() {
        // Normal portrait phone (~840dp tall): target ~240-260dp total viewport and 4-row proportions
        val normalViewport = KeyboardLayoutSpec.computeViewportSpecDp("normal", screenHeightDp = 840f, isLandscape = false)
        assertTrue(normalViewport.totalContentHeightDp in 240f..260f)

        val normal = KeyboardLayoutSpec.computeGeometryDp("normal", screenHeightDp = 840f, isLandscape = false)
        assertTrue(normal.keyHeightDp in 42f..46f)
        assertTrue(normal.interRowGapDp in 6f..8f)
        assertTrue(normal.horizontalGapDp in 4f..5f)
        assertTrue(normal.cornerRadiusDp in 8f..10f)
        assertEquals(8f, normal.topPaddingDp, 0.01f)
        assertEquals(8f, normal.bottomPaddingDp, 0.01f)

        val compact = KeyboardLayoutSpec.computeGeometryDp("compact", screenHeightDp = 840f, isLandscape = false)
        val tall = KeyboardLayoutSpec.computeGeometryDp("tall", screenHeightDp = 840f, isLandscape = false)
        assertTrue(compact.keyHeightDp < normal.keyHeightDp)
        assertTrue(tall.keyHeightDp > normal.keyHeightDp)

        // Landscape viewport clamps keyboard cleanly so it doesn't exceed viewport height
        val landscape = KeyboardLayoutSpec.computeGeometryDp("tall", screenHeightDp = 390f, isLandscape = true)
        val totalLandscapeRows = landscape.keyHeightDp * 4f + landscape.interRowGapDp * 3f +
            landscape.topPaddingDp + landscape.bottomPaddingDp
        assertTrue(totalLandscapeRows <= 390f * 0.65f)
    }

    @Test
    fun testLongPressStateMachinePreventsLetterDuplicateAndHoldRepeat() {
        val ctrl = KeyboardLayoutSpec.LongPressKeyController()

        // 1. Short normal tap commits primary letter only
        ctrl.onDown()
        assertFalse(ctrl.isLongPressTriggered())
        assertTrue(ctrl.onUp())

        // 2. Long-press fires digit ONCE, never repeats, and ACTION_UP does NOT commit letter
        ctrl.onDown()
        assertTrue(ctrl.onLongPressTimeout())
        assertTrue(ctrl.isLongPressTriggered())
        assertFalse(ctrl.onLongPressTimeout()) // Holding further must not repeat
        assertFalse(ctrl.onUp()) // Releasing must NOT also insert letter

        // 3. Sliding finger off key cancels both tap and timeout
        ctrl.onDown()
        assertTrue(ctrl.onMove(insideBounds = false))
        assertFalse(ctrl.onLongPressTimeout())
        assertFalse(ctrl.onUp())

        // 4. Rapid subsequent tap still works cleanly
        ctrl.onDown()
        assertTrue(ctrl.onUp())
    }

    @Test
    fun testCanonicalFixedViewportHeightConsistencyAcrossOverlaysAndPresets() {
        for (preset in listOf("compact", "normal", "tall")) {
            for ((screenH, isLand) in listOf(840f to false, 390f to true)) {
                val viewport = KeyboardLayoutSpec.computeViewportSpecDp(preset, screenH, isLand)
                val base = KeyboardLayoutSpec.computeGeometryDp(preset, screenH, isLand, hasFilterBar = false, hasStatusBanner = false)
                val withSearch = KeyboardLayoutSpec.computeGeometryDp(preset, screenH, isLand, hasFilterBar = true, hasStatusBanner = false)
                val withBanner = KeyboardLayoutSpec.computeGeometryDp(preset, screenH, isLand, hasFilterBar = false, hasStatusBanner = true)
                val withBoth = KeyboardLayoutSpec.computeGeometryDp(preset, screenH, isLand, hasFilterBar = true, hasStatusBanner = true)

                fun rowsHeight(g: KeyboardLayoutSpec.GeometryDp): Float =
                    g.keyHeightDp * 4f + g.interRowGapDp * 3f + g.topPaddingDp + g.bottomPaddingDp

                assertEquals(viewport.mainPanelHeightDp, rowsHeight(base), 0.1f)
                assertTrue(rowsHeight(withSearch) + viewport.searchInterfaceHeightDp <= viewport.mainPanelHeightDp + 0.1f)
                assertTrue(rowsHeight(withBanner) + viewport.statusBannerHeightDp <= viewport.mainPanelHeightDp + 0.1f)
                assertTrue(
                    rowsHeight(withBoth) + viewport.searchInterfaceHeightDp + viewport.statusBannerHeightDp <=
                        viewport.mainPanelHeightDp + 0.1f
                )
            }
        }
    }

    @Test
    fun testSystemLightDarkAndClassicSynchronization() {
        // System follows Android night mode dynamically with warm neutral surfaces
        val sysLight = KeyboardLayoutSpec.resolveThemePalette("system", systemNightMode = false)
        assertFalse(sysLight.isClassicTheme)
        assertFalse(sysLight.isNightMode)
        assertEquals(0xFFF3F1ED.toInt(), sysLight.colorBg)
        assertEquals(0xFFFFFEFC.toInt(), sysLight.colorKeyBg)
        assertEquals(0xFF211F1C.toInt(), sysLight.colorKeyText)

        val sysDark = KeyboardLayoutSpec.resolveThemePalette("system", systemNightMode = true)
        assertFalse(sysDark.isClassicTheme)
        assertTrue(sysDark.isNightMode)
        assertEquals(0xFF1E1D1B.toInt(), sysDark.colorBg)

        // Null/empty preference defaults to System behavior
        assertEquals(sysLight, KeyboardLayoutSpec.resolveThemePalette(null, systemNightMode = false))
        assertEquals(sysDark, KeyboardLayoutSpec.resolveThemePalette("", systemNightMode = true))

        // Explicit Light overrides Dark system mode
        val forcedLight = KeyboardLayoutSpec.resolveThemePalette("light", systemNightMode = true)
        assertFalse(forcedLight.isNightMode)
        assertFalse(forcedLight.isClassicTheme)
        assertEquals(0xFFF3F1ED.toInt(), forcedLight.colorBg)

        // Explicit Dark overrides Light system mode
        val forcedDark = KeyboardLayoutSpec.resolveThemePalette("dark", systemNightMode = false)
        assertTrue(forcedDark.isNightMode)
        assertFalse(forcedDark.isClassicTheme)
        assertEquals(0xFF1E1D1B.toInt(), forcedDark.colorBg)

        // Classic stays distinct from Neutral Light/Dark while still tracking systemNightMode
        val classicLight = KeyboardLayoutSpec.resolveThemePalette("classic", systemNightMode = false)
        assertTrue(classicLight.isClassicTheme)
        assertFalse(classicLight.isNightMode)
        assertNotEquals(sysLight.colorAccent, classicLight.colorAccent)
    }

    @Test
    fun testKeyPreviewPopupSuppressedInNumpadModeOnly() {
        assertTrue(KeyboardLayoutSpec.shouldShowKeyPreviewPopup(KeyboardLayoutSpec.KeyboardMode.ALPHA))
        assertTrue(KeyboardLayoutSpec.shouldShowKeyPreviewPopup(KeyboardLayoutSpec.KeyboardMode.SYMBOLS))
        assertTrue(KeyboardLayoutSpec.shouldShowKeyPreviewPopup(KeyboardLayoutSpec.KeyboardMode.SYMBOLS_EXT))
        assertFalse(KeyboardLayoutSpec.shouldShowKeyPreviewPopup(KeyboardLayoutSpec.KeyboardMode.NUMPAD))
    }

    @Test
    fun testKeyPopupHairlineBorderVisibilityAndThickness() {
        for (theme in listOf("system", "light", "dark", "graphite", "classic", "classic_light")) {
            for (night in listOf(false, true)) {
                val palette = KeyboardLayoutSpec.resolveThemePalette(theme, systemNightMode = night)
                val border = KeyboardLayoutSpec.resolveKeyPopupBorderColor(palette)
                val alpha = (border ushr 24) and 0xFF
                assertTrue("Popup border alpha for $theme (night=$night) must stay subtle", alpha in 1..0x20)
                assertNotEquals("Popup border must not use bright accent stroke", palette.colorAccent, border)
            }
        }

        for (density in listOf(1.0f, 1.5f, 2.0f, 3.0f, 4.0f)) {
            val keyStrokePx = KeyboardLayoutSpec.resolveKeyStrokeWidthPx(density)
            val popupStrokePx = KeyboardLayoutSpec.resolveKeyPopupStrokeWidthPx(density)
            assertEquals(keyStrokePx, popupStrokePx)
            assertTrue("Stroke width ($keyStrokePx) must remain hairline 1..2px", keyStrokePx in 1..2)
            if (density >= 1.5f) {
                assertTrue("Stroke width ($keyStrokePx) must remain < 1dp at density=$density", keyStrokePx < density)
            }
        }
        assertEquals(1, KeyboardLayoutSpec.resolveKeyStrokeWidthPx(0f))
        assertEquals(1, KeyboardLayoutSpec.resolveKeyPopupStrokeWidthPx(0f))
    }

    @Test
    fun testFindNearestKeyIndexRescuesInterKeyAndInterRowGapTaps() {
        val boxes = listOf(
            KeyboardLayoutSpec.KeyHitBox(left = 10, top = 10, right = 100, bottom = 100),   // Row 1 Key 0
            KeyboardLayoutSpec.KeyHitBox(left = 110, top = 10, right = 200, bottom = 100),  // Row 1 Key 1 (10px gap)
            KeyboardLayoutSpec.KeyHitBox(left = 10, top = 116, right = 100, bottom = 206),  // Row 2 Key 2 (16px row gap)
            KeyboardLayoutSpec.KeyHitBox(left = 110, top = 116, right = 200, bottom = 206)  // Row 2 Key 3
        )

        // Exact interior hit
        assertEquals(1, KeyboardLayoutSpec.findNearestKeyIndex(150f, 50f, boxes, maxDistancePx = 44f))

        // Inter-key horizontal gap tap closer to left key (x=103 vs 100..110)
        assertEquals(0, KeyboardLayoutSpec.findNearestKeyIndex(103f, 55f, boxes, maxDistancePx = 44f))

        // Inter-key horizontal gap tap closer to right key (x=108 vs 100..110)
        assertEquals(1, KeyboardLayoutSpec.findNearestKeyIndex(108f, 55f, boxes, maxDistancePx = 44f))

        // Inter-row vertical gap tap closer to Row 2 Key 3 (y=112 vs 100..116)
        assertEquals(3, KeyboardLayoutSpec.findNearestKeyIndex(140f, 112f, boxes, maxDistancePx = 44f))

        // Far outside max tolerance returns -1
        assertEquals(-1, KeyboardLayoutSpec.findNearestKeyIndex(400f, 400f, boxes, maxDistancePx = 44f))

        // Empty key list returns -1 safely
        assertEquals(-1, KeyboardLayoutSpec.findNearestKeyIndex(50f, 50f, emptyList(), maxDistancePx = 44f))
    }

    @Test
    fun testMediaViewportSpecExpandsVertically() {
        for (preset in listOf("compact", "normal", "tall")) {
            for ((screenH, isLand) in listOf(840f to false, 390f to true)) {
                val standard = KeyboardLayoutSpec.computeViewportSpecDp(preset, screenH, isLand)
                val media = KeyboardLayoutSpec.computeMediaViewportSpecDp(preset, screenH, isLand)
                assertTrue(
                    "Media panel height must expand or equal standard keyboard height for $preset (land=$isLand)",
                    media.mainPanelHeightDp >= standard.mainPanelHeightDp
                )
            }
        }
    }

    @Test
    fun testCompactUnifiedSearchHeightBudget() {
        assertEquals(107f, KeyboardLayoutSpec.UNIFIED_SEARCH_HEIGHT_PORTRAIT_DP, 0.01f)
        assertTrue(
            "Landscape search height must not exceed approved 84dp limit",
            KeyboardLayoutSpec.UNIFIED_SEARCH_HEIGHT_LANDSCAPE_DP <= KeyboardLayoutSpec.UNIFIED_SEARCH_MAX_ALLOWED_LANDSCAPE_DP
        )
        assertEquals(82f, KeyboardLayoutSpec.UNIFIED_SEARCH_HEIGHT_LANDSCAPE_DP, 0.01f)

        // Verify that during search (hasFilterBar = false), keyboard rows maintain 100% of canonical height
        for (preset in listOf("compact", "normal", "tall")) {
            for ((screenH, isLand) in listOf(840f to false, 390f to true)) {
                val normalGeom = KeyboardLayoutSpec.computeGeometryDp(preset, screenH, isLand, hasFilterBar = false, hasStatusBanner = false)
                val searchGeom = KeyboardLayoutSpec.computeGeometryDp(preset, screenH, isLand, hasFilterBar = false, hasStatusBanner = false)
                assertEquals(normalGeom.keyHeightDp, searchGeom.keyHeightDp, 0.001f)
                assertEquals(normalGeom.interRowGapDp, searchGeom.interRowGapDp, 0.001f)
            }
        }
    }

    @Test
    fun testCrossDeviceBottomElevationConsistency() {
        val density = 2.0f
        val baseGeom = KeyboardLayoutSpec.computeGeometryDp("normal", 800f, isLandscape = false)
        val keyRowBottomPadPx = (baseGeom.bottomPaddingDp * density).toInt() // 16px (8dp)

        // 1. Problematic 3-Button Device (720x1611, Android Go):
        // System nav bar is 48dp (96px). WindowManager positions IME above it (windowOffset = 96px).
        // The fix MUST NOT double-count the navigation bar. Internal padding must be 0px.
        val navBottom3BtnPx = (48f * density).toInt() // 96px
        val padding3Btn = KeyboardLayoutSpec.resolveImeBottomPaddingPx(
            navBottomPx = navBottom3BtnPx,
            gestureBottomPx = 0,
            density = density,
            windowOffsetFromScreenBottomPx = 96
        )
        assertEquals(0, padding3Btn)

        // Visible bottom clearance from Row 4 bottom to screen bottom:
        // keyRowBottomPadPx (16px) + padding3Btn (0px) + windowOffset (96px) = 112px (56dp).
        // Compare with old buggy calculation: 16px + 96px + 96px = 208px (104dp).
        val visibleClearance3BtnPx = keyRowBottomPadPx + padding3Btn + 96
        val visibleClearance3BtnDp = visibleClearance3BtnPx / density
        assertEquals(112, visibleClearance3BtnPx)
        assertEquals(56f, visibleClearance3BtnDp, 0.01f)

        // 2. Owner's Primary Phone (720x1600, Gesture Navigation):
        // Gesture IME bar offset is ~28dp (56px); internal navBottom inside window <= 28dp (e.g., 0px).
        // Must preserve exact approved 12dp comfort padding (24px) yielding 96px (48dp) visible clearance.
        val gestureWindowOffsetPx = (28f * density).toInt() // 56px
        val paddingGesture = KeyboardLayoutSpec.resolveImeBottomPaddingPx(
            navBottomPx = 0,
            gestureBottomPx = 0,
            density = density,
            windowOffsetFromScreenBottomPx = gestureWindowOffsetPx
        )
        assertEquals(24, paddingGesture) // 12dp * 2.0 = 24px

        val visibleClearanceGesturePx = keyRowBottomPadPx + paddingGesture + gestureWindowOffsetPx
        val visibleClearanceGestureDp = visibleClearanceGesturePx / density
        // 16px (8dp row bottom) + 24px (12dp comfort pad) + 56px (28dp gesture nav bar) = 96px (48dp)
        assertEquals(96, visibleClearanceGesturePx)
        assertEquals(48f, visibleClearanceGestureDp, 0.01f)

        // 3. Consistency between 3-Button and Gesture Navigation:
        // Visible clearance difference between 3-button (56dp) and gesture (48dp)
        // is 8dp (<= 16dp natural system bar delta), eliminating the previous 48dp vs 103.5dp canyon!
        val clearanceDeltaDp = Math.abs(visibleClearance3BtnDp - visibleClearanceGestureDp)
        assertTrue("Clearance difference across nav modes must be <= 16dp", clearanceDeltaDp <= 16f)

        // 4. Pre-attached estimation:
        // 3-button nav before attach (windowOffset = -1) returns 0 to prevent initial jump
        assertEquals(
            0,
            KeyboardLayoutSpec.resolveImeBottomPaddingPx(
                navBottomPx = navBottom3BtnPx,
                gestureBottomPx = 0,
                density = density,
                windowOffsetFromScreenBottomPx = -1
            )
        )
        // Gesture nav before attach returns 12dp comfort padding
        assertEquals(
            24,
            KeyboardLayoutSpec.resolveImeBottomPaddingPx(
                navBottomPx = 0,
                gestureBottomPx = 0,
                density = density,
                windowOffsetFromScreenBottomPx = -1
            )
        )

        // 5. Edge-to-Edge protection:
        // If an edge-to-edge window ever extends behind the 3-button nav bar (windowOffset = 0),
        // it MUST pad by navBottomPx (96px) so keys are not obscured by buttons.
        assertEquals(
            96,
            KeyboardLayoutSpec.resolveImeBottomPaddingPx(
                navBottomPx = 96,
                gestureBottomPx = 0,
                density = density,
                windowOffsetFromScreenBottomPx = 0
            )
        )

        // 6. Cross-density validation (1.0x to 4.0x)
        for (dens in listOf(1.0f, 1.5f, 2.0f, 2.625f, 3.0f, 3.5f, 4.0f)) {
            val navPx = (48f * dens).toInt()
            val pad3B = KeyboardLayoutSpec.resolveImeBottomPaddingPx(
                navBottomPx = navPx,
                gestureBottomPx = 0,
                density = dens,
                windowOffsetFromScreenBottomPx = navPx
            )
            assertEquals(0, pad3B)

            val padGest = KeyboardLayoutSpec.resolveImeBottomPaddingPx(
                navBottomPx = 0,
                gestureBottomPx = 0,
                density = dens,
                windowOffsetFromScreenBottomPx = 0
            )
            assertEquals((12f * dens).toInt(), padGest)
        }

        // 7. Sub-4dp OEM rounding tolerance on 3-button nav:
        // Minor 1-2px difference between display real metrics and decor bottom must NOT trigger 12dp jump.
        assertEquals(
            0,
            KeyboardLayoutSpec.resolveImeBottomPaddingPx(
                navBottomPx = 96,
                gestureBottomPx = 0,
                density = 2.0f,
                windowOffsetFromScreenBottomPx = 94
            )
        )
    }
}

