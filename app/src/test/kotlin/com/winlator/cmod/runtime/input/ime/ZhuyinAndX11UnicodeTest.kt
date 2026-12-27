package com.winlator.cmod.runtime.input.ime

import com.winlator.cmod.runtime.display.xserver.Keyboard
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZhuyinAndX11UnicodeTest {
    private fun loadBundledDictionary(): Map<String, String> {
        val candidates = listOf(
            File("src/main/assets/${ZhuyinComposer.ASSET_PATH}"),
            File("app/src/main/assets/${ZhuyinComposer.ASSET_PATH}"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate ${ZhuyinComposer.ASSET_PATH} from ${File(".").absolutePath}")
        return file.inputStream().use { ZhuyinComposer.loadDictionary(it) }
    }

    @Test
    fun daqianZhuyinComposesTraditionalChineseCorrectly() {
        val composer = ZhuyinComposer(loadBundledDictionary())

        // 你 = s(ㄋ) u(ㄧ) 3(ˇ)
        assertEquals(ZhuyinComposer.KeyResult.Consumed, composer.handleDaqianKey('s'))
        assertEquals(ZhuyinComposer.KeyResult.Consumed, composer.handleDaqianKey('u'))
        assertEquals("ㄋㄧ", composer.composingReading)
        assertEquals(ZhuyinComposer.KeyResult.Consumed, composer.handleDaqianKey('3'))
        assertEquals("ㄋㄧˇ", composer.composingReading)
        assertEquals("你", composer.candidates.first())

        // Selecting 1 commits 你
        assertEquals(ZhuyinComposer.KeyResult.Committed("你"), composer.handleDaqianKey('1'))
        assertFalse(composer.isComposing)

        // 好 = c(ㄏ) l(ㄠ) 3(ˇ). Dictionary order already ranks 好 ahead of 郝.
        composer.handleDaqianKey('c')
        composer.handleDaqianKey('l')
        composer.handleDaqianKey('3')
        assertEquals("ㄏㄠˇ", composer.composingReading)
        assertEquals("好", composer.candidates.first())
        assertEquals("郝", composer.candidates[1])

        // After a tone, digits 1-9 select candidates (overlay labels them "1.好", "2.郝").
        // Key 2 therefore commits 郝, not 好. Commit the default with 1, then type 的.
        assertEquals(ZhuyinComposer.KeyResult.Committed("好"), composer.handleDaqianKey('1'))
        assertFalse(composer.isComposing)

        // 的 = 2(ㄉ) k(ㄜ) 7(˙)
        composer.handleDaqianKey('2')
        composer.handleDaqianKey('k')
        composer.handleDaqianKey('7')
        assertEquals("的", composer.candidates.first())
        assertEquals("的", composer.selectCandidate(0))
    }

    @Test
    fun daqianDigitTwoSelectsSecondHaoCandidate() {
        val composer = ZhuyinComposer(loadBundledDictionary())
        composer.handleDaqianKey('c')
        composer.handleDaqianKey('l')
        composer.handleDaqianKey('3')
        assertEquals("好", composer.candidates.first())
        assertEquals(ZhuyinComposer.KeyResult.Committed("郝"), composer.handleDaqianKey('2'))
    }

    @Test
    fun nextLetterSyllableAutoCommitsDefaultHao() {
        val composer = ZhuyinComposer(loadBundledDictionary())
        composer.handleDaqianKey('c')
        composer.handleDaqianKey('l')
        composer.handleDaqianKey('3')
        // 's' is ㄋ, not a candidate digit, so candidate #0 (好) auto-commits.
        assertEquals(ZhuyinComposer.KeyResult.Committed("好"), composer.handleDaqianKey('s'))
        assertEquals("ㄋ", composer.composingReading)
    }

    @Test
    fun commonSyllableDefaultCandidatesAreSane() {
        val composer = ZhuyinComposer(loadBundledDictionary())
        fun firstAfter(vararg keys: Char): String {
            composer.clear()
            keys.forEach { composer.handleDaqianKey(it) }
            return composer.candidates.first()
        }
        assertEquals("你", firstAfter('s', 'u', '3'))
        assertEquals("我", firstAfter('j', 'i', '3'))
        assertEquals("是", firstAfter('g', '4'))
        assertEquals("的", firstAfter('2', 'k', '7'))
        assertEquals("好", firstAfter('c', 'l', '3'))
        assertEquals("中", firstAfter('5', 'j', '/', ' '))
        assertEquals("文", firstAfter('j', 'p', '6'))
    }

    @Test
    fun outOfOrderSlotNormalizationAndBackspaceWork() {
        val composer = ZhuyinComposer(loadBundledDictionary())

        // Type medial ㄧ before initial ㄋ -> still normalizes to ㄋㄧ
        composer.handleDaqianKey('u')
        composer.handleDaqianKey('s')
        assertEquals("ㄋㄧ", composer.composingReading)

        // Backspace removes final/medial/initial in order
        assertTrue(composer.backspace())
        assertEquals("ㄋ", composer.composingReading)
        assertTrue(composer.backspace())
        assertFalse(composer.isComposing)
        assertFalse(composer.backspace())
    }

    @Test
    fun x11UnicodeKeysymEncodingAndHighKeycodeSlotsWork() {
        assertEquals(0x01004F60, Keyboard.unicodeCodePointToKeysym('你'.code))
        assertEquals(0x0100597D, Keyboard.unicodeCodePointToKeysym('好'.code))
        assertEquals(0x0100FF0C, Keyboard.unicodeCodePointToKeysym('，'.code))
        assertEquals('A'.code, Keyboard.unicodeCodePointToKeysym('A'.code))
        assertEquals(65293, Keyboard.unicodeCodePointToKeysym('\n'.code))

        // Keycodes 140..235 have negative signed byte values (-116..-21) and must index cleanly!
        val highKeycode = 200.toByte()
        val offset = Keyboard.keysymArrayOffset(highKeycode)
        assertEquals((200 - Keyboard.MIN_KEYCODE) * Keyboard.KEYSYMS_PER_KEYCODE, offset)
        assertTrue(offset + 1 < Keyboard.KEYS_COUNT * Keyboard.KEYSYMS_PER_KEYCODE)
        assertEquals(-1, Keyboard.keysymArrayOffset(7.toByte()))
        assertEquals(0, Keyboard.keysymArrayOffset(8.toByte()))
        assertEquals(
            (255 - Keyboard.MIN_KEYCODE) * Keyboard.KEYSYMS_PER_KEYCODE,
            Keyboard.keysymArrayOffset(255.toByte()),
        )
    }

    @Test
    fun supplementaryCjkCandidatesAreNotSplit() {
        val composer = ZhuyinComposer(loadBundledDictionary())
        composer.handleDaqianKey('s')
        composer.handleDaqianKey('u')
        composer.handleDaqianKey('3')
        // Verify no candidate is an unpaired UTF-16 surrogate
        for (cand in composer.candidates) {
            assertEquals(1, cand.codePointCount(0, cand.length))
        }
    }

    @Test
    fun asciiUppercaseAndShiftedSymbolsMapToRealHardwareKeycodes() {
        assertEquals(com.winlator.cmod.runtime.display.xserver.XKeycode.KEY_A, Keyboard.asciiToXKeycode('A'.code))
        assertTrue(Keyboard.isAsciiShifted('A'.code))
        assertEquals(com.winlator.cmod.runtime.display.xserver.XKeycode.KEY_A, Keyboard.asciiToXKeycode('a'.code))
        assertFalse(Keyboard.isAsciiShifted('a'.code))
        assertEquals(com.winlator.cmod.runtime.display.xserver.XKeycode.KEY_Z, Keyboard.asciiToXKeycode('Z'.code))
        assertTrue(Keyboard.isAsciiShifted('Z'.code))
        assertEquals(com.winlator.cmod.runtime.display.xserver.XKeycode.KEY_1, Keyboard.asciiToXKeycode('!'.code))
        assertTrue(Keyboard.isAsciiShifted('!'.code))
        assertEquals(com.winlator.cmod.runtime.display.xserver.XKeycode.KEY_2, Keyboard.asciiToXKeycode('@'.code))
        assertTrue(Keyboard.isAsciiShifted('@'.code))
        assertEquals(com.winlator.cmod.runtime.display.xserver.XKeycode.KEY_SPACE, Keyboard.asciiToXKeycode(' '.code))
        assertFalse(Keyboard.isAsciiShifted(' '.code))
        assertEquals(null, Keyboard.asciiToXKeycode('你'.code))
    }
}
