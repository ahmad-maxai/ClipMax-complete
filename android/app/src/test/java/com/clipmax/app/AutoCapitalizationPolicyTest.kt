package com.clipmax.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoCapitalizationPolicyTest {

    @Test
    fun testSpecializedAndPasswordFieldsDisableAutoCapitalization() {
        val disabledTypes = listOf(
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_PASSWORD,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputFieldPolicy.TYPE_CLASS_NUMBER or InputFieldPolicy.TYPE_NUMBER_VARIATION_PASSWORD,
            InputFieldPolicy.TYPE_CLASS_NUMBER,
            InputFieldPolicy.TYPE_CLASS_PHONE,
            InputFieldPolicy.TYPE_CLASS_DATETIME,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_URI,
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_FILTER,
            InputFieldPolicy.TYPE_CLASS_TEXT or AutoCapitalizationPolicy.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )

        for (inputType in disabledTypes) {
            val mode = AutoCapitalizationPolicy.resolveCapMode(inputType, isFilterMode = false)
            assertEquals("Expected NONE for inputType=$inputType", AutoCapitalizationPolicy.CapMode.NONE, mode)
            assertFalse(AutoCapitalizationPolicy.shouldAutoShift(mode, "", ""))
            assertFalse(AutoCapitalizationPolicy.shouldAutoShift(mode, "Hello. ", ""))
        }

        // Internal Search Clips filter bar also disables auto-cap
        assertEquals(
            AutoCapitalizationPolicy.CapMode.NONE,
            AutoCapitalizationPolicy.resolveCapMode(InputFieldPolicy.TYPE_CLASS_TEXT, isFilterMode = true)
        )
    }

    @Test
    fun testFreshFieldAndSentenceBoundariesAutoShiftProperly() {
        val mode = AutoCapitalizationPolicy.resolveCapMode(
            InputFieldPolicy.TYPE_CLASS_TEXT or AutoCapitalizationPolicy.TYPE_TEXT_FLAG_CAP_SENTENCES
        )
        assertEquals(AutoCapitalizationPolicy.CapMode.SENTENCES, mode)

        // Fresh empty field -> Shift active
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(mode, "", ""))

        // After first letter or mid-word -> Shift inactive
        assertFalse(AutoCapitalizationPolicy.shouldAutoShift(mode, "H", ""))
        assertFalse(AutoCapitalizationPolicy.shouldAutoShift(mode, "Hello ", ""))

        // Period without trailing space yet -> Shift still inactive
        assertFalse(AutoCapitalizationPolicy.shouldAutoShift(mode, "Hello.", ""))
        assertFalse(AutoCapitalizationPolicy.shouldAutoShift(mode, "example.", ""))

        // Period + space -> Shift activates
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(mode, "Hello. ", ""))
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(mode, "Hello.   ", ""))

        // Question mark / exclamation + space -> Shift activates
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(mode, "How are you? ", ""))
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(mode, "Done! ", ""))

        // Newline paragraph break -> Shift activates
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(mode, "Hello.\n", ""))
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(mode, "Line one\n  ", ""))

        // Mid-sentence word or decimal -> does NOT capitalize every word
        assertFalse(AutoCapitalizationPolicy.shouldAutoShift(mode, "Version 3.14 ", ""))
        assertFalse(AutoCapitalizationPolicy.shouldAutoShift(mode, "How are ", ""))
    }

    @Test
    fun testCursorMovementMidWordAndTargetCapFlags() {
        val sentencesMode = AutoCapitalizationPolicy.resolveCapMode(InputFieldPolicy.TYPE_CLASS_TEXT)
        assertEquals(AutoCapitalizationPolicy.CapMode.SENTENCES, sentencesMode)

        // Editing immediately before an existing word at start of field should NOT randomly force shift
        assertFalse(AutoCapitalizationPolicy.shouldAutoShift(sentencesMode, "", "hello"))
        // Cursor moved into middle of word after a period
        assertFalse(AutoCapitalizationPolicy.shouldAutoShift(sentencesMode, "Hello. ", "how"))
        // Cursor moved back to end right after ". " with trailing space/empty after
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(sentencesMode, "Hello. ", " World"))

        // Active text selection suppresses auto-shift
        assertFalse(AutoCapitalizationPolicy.shouldAutoShift(sentencesMode, "Hello. ", "", hasSelection = true))

        // CAP_WORDS & PERSON_NAME capitalize each word boundary
        val wordsMode = AutoCapitalizationPolicy.resolveCapMode(
            InputFieldPolicy.TYPE_CLASS_TEXT or AutoCapitalizationPolicy.TYPE_TEXT_FLAG_CAP_WORDS
        )
        assertEquals(AutoCapitalizationPolicy.CapMode.WORDS, wordsMode)
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(wordsMode, "John ", ""))

        val personNameMode = AutoCapitalizationPolicy.resolveCapMode(
            InputFieldPolicy.TYPE_CLASS_TEXT or InputFieldPolicy.TYPE_TEXT_VARIATION_PERSON_NAME
        )
        assertEquals(AutoCapitalizationPolicy.CapMode.WORDS, personNameMode)
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(personNameMode, "Ahmad ", ""))

        // CAP_CHARACTERS keeps shift active throughout
        val charsMode = AutoCapitalizationPolicy.resolveCapMode(
            InputFieldPolicy.TYPE_CLASS_TEXT or AutoCapitalizationPolicy.TYPE_TEXT_FLAG_CAP_CHARACTERS
        )
        assertEquals(AutoCapitalizationPolicy.CapMode.CHARACTERS, charsMode)
        assertTrue(AutoCapitalizationPolicy.shouldAutoShift(charsMode, "AB", ""))
    }

    @Test
    fun testCapsLockDoubleTapTimeoutResetAndNoneFieldPersistence() {
        val sm = AutoCapitalizationPolicy.ShiftKeyStateMachine()
        val timeoutMs = 300L

        // 1. Slow taps outside platform timeout toggle 0 -> 1 -> 0 without entering Caps Lock
        assertEquals(1, sm.onShiftPress(nowMs = 1000L, doubleTapTimeoutMs = timeoutMs))
        assertEquals(0, sm.onShiftPress(nowMs = 1400L, doubleTapTimeoutMs = timeoutMs))

        // 2. Rapid double-tap within timeout enters Caps Lock (2)
        assertEquals(1, sm.onShiftPress(nowMs = 2000L, doubleTapTimeoutMs = timeoutMs))
        assertEquals(2, sm.onShiftPress(nowMs = 2180L, doubleTapTimeoutMs = timeoutMs))

        // 3. Typing letters and non-letters keeps Caps Lock active
        sm.onLetterCommitted(AutoCapitalizationPolicy.CapMode.SENTENCES)
        assertEquals(2, sm.shiftState)
        sm.onNonLetterInput()
        assertEquals(2, sm.shiftState)

        // 4. Manual Caps Lock remains available even when autoCapMode is NONE (e.g., URL/Search Clips)
        assertFalse(sm.syncWithAutoCap(AutoCapitalizationPolicy.CapMode.NONE, preserveManualShift = false) { false })
        assertEquals(2, sm.shiftState)

        // 5. Exiting Caps Lock clears double-tap timer so an immediate tap enters 1-shot Shift (not Caps Lock)
        assertEquals(0, sm.onShiftPress(nowMs = 3000L, doubleTapTimeoutMs = timeoutMs))
        assertEquals(1, sm.onShiftPress(nowMs = 3100L, doubleTapTimeoutMs = timeoutMs))

        // 6. Typing a letter resets double-tap timer, so tapping Shift right after enters 1-shot Shift (1), not Caps Lock
        sm.onLetterCommitted(AutoCapitalizationPolicy.CapMode.SENTENCES)
        assertEquals(0, sm.shiftState)
        assertEquals(1, sm.onShiftPress(nowMs = 3150L, doubleTapTimeoutMs = timeoutMs))

        // 7. Non-letter input (space/backspace) resets double-tap timer
        sm.onNonLetterInput()
        assertEquals(0, sm.onShiftPress(nowMs = 3200L, doubleTapTimeoutMs = timeoutMs)) // toggled 1 -> 0, not 2!

        // 8. Focus change / session reset clears Caps Lock and timer cleanly
        assertEquals(1, sm.onShiftPress(nowMs = 4000L, doubleTapTimeoutMs = timeoutMs))
        assertEquals(2, sm.onShiftPress(nowMs = 4150L, doubleTapTimeoutMs = timeoutMs))
        sm.onInputSessionReset()
        assertEquals(0, sm.shiftState)
        assertFalse(sm.manualShiftOverride)
    }

    @Test
    fun testDoubleSpacePeriodControllerConversionsAndResets() {
        val dsp = AutoCapitalizationPolicy.DoubleSpacePeriodController(timeoutMs = 500L)

        // 1. First space starts timer and does NOT convert
        assertFalse(dsp.onSpacePressed(1000L, AutoCapitalizationPolicy.CapMode.SENTENCES, "hello"))
        // Second space within 500ms after "hello " converts to ". "
        assertTrue(dsp.onSpacePressed(1250L, AutoCapitalizationPolicy.CapMode.SENTENCES, "hello "))

        // 2. Third immediate space after ". " does not double-period
        assertFalse(dsp.onSpacePressed(1400L, AutoCapitalizationPolicy.CapMode.SENTENCES, "hello. "))

        // 3. Expired (> 500ms) second space does NOT convert
        dsp.reset()
        assertFalse(dsp.onSpacePressed(2000L, AutoCapitalizationPolicy.CapMode.SENTENCES, "world"))
        assertFalse(dsp.onSpacePressed(2650L, AutoCapitalizationPolicy.CapMode.SENTENCES, "world "))

        // 4. Multiple trailing spaces / punctuation / start of field rejected
        assertFalse(dsp.isEligiblePrefix(""))
        assertFalse(dsp.isEligiblePrefix(" "))
        assertFalse(dsp.isEligiblePrefix("word  "))
        assertFalse(dsp.isEligiblePrefix("word, "))
        assertFalse(dsp.isEligiblePrefix("word. "))
        assertFalse(dsp.isEligiblePrefix("word! "))
        assertFalse(dsp.isEligiblePrefix("word? "))
        assertTrue(dsp.isEligiblePrefix("word "))
        assertTrue(dsp.isEligiblePrefix("(done) "))
        assertTrue(dsp.isEligiblePrefix("42 "))

        // 5. Disabled outside sentence mode (NONE = URL/password/filter, WORDS, CHARACTERS)
        dsp.reset()
        for (mode in listOf(
            AutoCapitalizationPolicy.CapMode.NONE,
            AutoCapitalizationPolicy.CapMode.WORDS,
            AutoCapitalizationPolicy.CapMode.CHARACTERS
        )) {
            assertFalse(dsp.onSpacePressed(3000L, mode, "hello"))
            assertFalse(dsp.onSpacePressed(3100L, mode, "hello "))
        }

        // 6. Reset clears pending first-space timestamp on cursor jump or other keys
        assertFalse(dsp.onSpacePressed(4000L, AutoCapitalizationPolicy.CapMode.SENTENCES, "hello"))
        dsp.reset()
        assertFalse(dsp.onSpacePressed(4100L, AutoCapitalizationPolicy.CapMode.SENTENCES, "hello "))
    }
}
