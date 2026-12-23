package com.winlator.cmod.runtime.input.ime

import android.content.Context
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/**
 * Standard Daqian (大千標準鍵盤) Traditional Chinese Zhuyin (Bopomofo) composer.
 *
 * Maintains ordered (initial, medial, final, tone) slots like standard Taiwan Zhuyin IMEs so
 * physical keyboards and the on-screen Zhuyin keypad can compose Traditional Chinese characters
 * without depending on an external Android IME.
 */
class ZhuyinComposer(
    private val dictionary: Map<String, String>,
) {
    private var initial: Char? = null
    private var medial: Char? = null
    private var finalSound: Char? = null
    private var tone: Char? = null
    private var awaitingSelection: Boolean = false

    val isComposing: Boolean
        get() = initial != null || medial != null || finalSound != null || tone != null

    val isAwaitingSelection: Boolean
        get() = awaitingSelection

    val composingReading: String
        get() = buildString {
            initial?.let { append(it) }
            medial?.let { append(it) }
            finalSound?.let { append(it) }
            tone?.let { append(it) }
        }

    val candidates: List<String>
        get() {
            val reading = composingReading
            if (reading.isEmpty()) return emptyList()
            val exact = dictionary[reading]
            if (!exact.isNullOrEmpty()) {
                return splitCodePoints(exact)
            }
            // If no tone pressed yet, try exact first-tone reading or fall back to matching readings.
            if (tone == null) {
                val results = ArrayList<String>(16)
                for (t in TONE_FALLBACK_ORDER) {
                    val chars = dictionary[reading + t] ?: continue
                    var offset = 0
                    while (offset < chars.length) {
                        val cp = Character.codePointAt(chars, offset)
                        val count = Character.charCount(cp)
                        val s = chars.substring(offset, offset + count)
                        offset += count
                        if (s !in results) {
                            results.add(s)
                            if (results.size >= 36) return results
                        }
                    }
                }
                if (results.isNotEmpty()) return results
            }
            return emptyList()
        }

    private fun splitCodePoints(text: String): List<String> {
        val list = ArrayList<String>(text.length)
        var offset = 0
        while (offset < text.length) {
            val cp = Character.codePointAt(text, offset)
            val count = Character.charCount(cp)
            list.add(text.substring(offset, offset + count))
            offset += count
        }
        return list
    }

    fun clear() {
        initial = null
        medial = null
        finalSound = null
        tone = null
        awaitingSelection = false
    }

    /**
     * Handles a single ASCII key from a Daqian Zhuyin layout.
     *
     * @return committed text if a character was committed, or null if only composing state changed.
     */
    fun handleDaqianKey(key: Char): KeyResult {
        val lower = key.lowercaseChar()

        // While awaiting candidate selection after tone input, digits 1-9 select candidate.
        if (awaitingSelection && lower in '1'..'9') {
            val index = lower - '1'
            val committed = selectCandidate(index)
            return if (committed != null) KeyResult.Committed(committed) else KeyResult.Consumed
        }

        // Tone keys when composing.
        if (isComposing) {
            when (lower) {
                ' ' -> {
                    if (awaitingSelection) {
                        val committed = selectCandidate(0)
                        return if (committed != null) KeyResult.Committed(committed) else KeyResult.Consumed
                    }
                    tone = null
                    val cands = candidates
                    if (cands.size == 1) {
                        clear()
                        return KeyResult.Committed(cands[0])
                    }
                    if (cands.isNotEmpty()) {
                        awaitingSelection = true
                        return KeyResult.Consumed
                    }
                    return KeyResult.Consumed
                }
                '6', '3', '4', '7' -> {
                    tone = when (lower) {
                        '6' -> 'ˊ'
                        '3' -> 'ˇ'
                        '4' -> 'ˋ'
                        else -> '˙'
                    }
                    val cands = candidates
                    if (cands.size == 1) {
                        clear()
                        return KeyResult.Committed(cands[0])
                    }
                    if (cands.isNotEmpty()) {
                        awaitingSelection = true
                    }
                    return KeyResult.Consumed
                }
            }
        }

        val bopomofo = DAQIAN_MAP[lower] ?: return KeyResult.Ignored
        return handleBopomofoSymbol(bopomofo)
    }

    /**
     * Handles a direct Bopomofo symbol (ㄅ..ㄦ or tone ˊˇˋ˙ or space for 1st tone) from the
     * on-screen Zhuyin keypad.
     */
    fun handleBopomofoSymbol(symbol: Char): KeyResult {
        when (symbol) {
            ' ' -> {
                if (!isComposing) return KeyResult.Committed(" ")
                if (awaitingSelection) {
                    val committed = selectCandidate(0)
                    return if (committed != null) KeyResult.Committed(committed) else KeyResult.Consumed
                }
                tone = null
                val cands = candidates
                if (cands.size == 1) {
                    clear()
                    return KeyResult.Committed(cands[0])
                }
                if (cands.isNotEmpty()) {
                    awaitingSelection = true
                }
                return KeyResult.Consumed
            }
            'ˊ', 'ˇ', 'ˋ', '˙' -> {
                if (!isComposing) return KeyResult.Ignored
                tone = symbol
                val cands = candidates
                if (cands.size == 1) {
                    clear()
                    return KeyResult.Committed(cands[0])
                }
                if (cands.isNotEmpty()) {
                    awaitingSelection = true
                }
                return KeyResult.Consumed
            }
        }

        // If the user already finished a syllable and starts typing the next syllable without
        // picking a candidate, auto-commit candidate #0 and start the new syllable seamlessly.
        var autoCommitted: String? = null
        if (awaitingSelection) {
            autoCommitted = selectCandidate(0)
        }

        when {
            symbol in INITIALS -> {
                initial = symbol
                tone = null
                awaitingSelection = false
            }
            symbol in MEDIALS -> {
                medial = symbol
                tone = null
                awaitingSelection = false
            }
            symbol in FINALS -> {
                finalSound = symbol
                tone = null
                awaitingSelection = false
            }
            else -> return KeyResult.Ignored
        }

        return if (autoCommitted != null) KeyResult.Committed(autoCommitted) else KeyResult.Consumed
    }

    /**
     * Handles Backspace while composing. Returns true if a composing symbol was removed.
     */
    fun backspace(): Boolean {
        if (!isComposing) return false
        awaitingSelection = false
        when {
            tone != null -> tone = null
            finalSound != null -> finalSound = null
            medial != null -> medial = null
            initial != null -> initial = null
        }
        return true
    }

    /**
     * Selects the candidate at [index] and clears the composing buffer.
     */
    fun selectCandidate(index: Int): String? {
        val list = candidates
        if (index !in list.indices) return null
        val chosen = list[index]
        clear()
        return chosen
    }

    sealed interface KeyResult {
        data object Ignored : KeyResult
        data object Consumed : KeyResult
        data class Committed(val text: String) : KeyResult
    }

    companion object {
        const val ASSET_PATH = "zhuyin_dict.tsv"

        val INITIALS = setOf(
            'ㄅ', 'ㄆ', 'ㄇ', 'ㄈ', 'ㄉ', 'ㄊ', 'ㄋ', 'ㄌ',
            'ㄍ', 'ㄎ', 'ㄏ', 'ㄐ', 'ㄑ', 'ㄒ',
            'ㄓ', 'ㄔ', 'ㄕ', 'ㄖ', 'ㄗ', 'ㄘ', 'ㄙ',
        )
        val MEDIALS = setOf('ㄧ', 'ㄨ', 'ㄩ')
        val FINALS = setOf(
            'ㄚ', 'ㄛ', 'ㄜ', 'ㄝ', 'ㄞ', 'ㄟ', 'ㄠ', 'ㄡ',
            'ㄢ', 'ㄣ', 'ㄤ', 'ㄥ', 'ㄦ',
        )
        private val TONE_FALLBACK_ORDER = listOf("ˊ", "ˇ", "ˋ", "˙")

        val DAQIAN_MAP: Map<Char, Char> = mapOf(
            '1' to 'ㄅ', 'q' to 'ㄆ', 'a' to 'ㄇ', 'z' to 'ㄈ',
            '2' to 'ㄉ', 'w' to 'ㄊ', 's' to 'ㄋ', 'x' to 'ㄌ',
            'e' to 'ㄍ', 'd' to 'ㄎ', 'c' to 'ㄏ',
            'r' to 'ㄐ', 'f' to 'ㄑ', 'v' to 'ㄒ',
            '5' to 'ㄓ', 't' to 'ㄔ', 'g' to 'ㄕ', 'b' to 'ㄖ',
            'y' to 'ㄗ', 'h' to 'ㄘ', 'n' to 'ㄙ',
            'u' to 'ㄧ', 'j' to 'ㄨ', 'm' to 'ㄩ',
            '8' to 'ㄚ', 'i' to 'ㄛ', 'k' to 'ㄜ', ',' to 'ㄝ',
            '9' to 'ㄞ', 'o' to 'ㄟ', 'l' to 'ㄠ', '.' to 'ㄡ',
            '0' to 'ㄢ', 'p' to 'ㄣ', ';' to 'ㄤ', '/' to 'ㄥ',
            '-' to 'ㄦ',
        )

        @Volatile
        private var cachedDictionary: Map<String, String>? = null

        fun loadDictionary(inputStream: InputStream): Map<String, String> {
            val map = HashMap<String, String>(1600)
            BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    val tab = line.indexOf('\t')
                    if (tab > 0 && tab + 1 < line.length) {
                        val reading = line.substring(0, tab)
                        val chars = line.substring(tab + 1)
                        map[reading] = chars
                    }
                    line = reader.readLine()
                }
            }
            return map
        }

        fun getDictionary(context: Context): Map<String, String> {
            cachedDictionary?.let { return it }
            synchronized(this) {
                cachedDictionary?.let { return it }
                val loaded =
                    try {
                        context.assets.open(ASSET_PATH).use { loadDictionary(it) }
                    } catch (_: Exception) {
                        emptyMap()
                    }
                cachedDictionary = loaded
                return loaded
            }
        }
    }
}
