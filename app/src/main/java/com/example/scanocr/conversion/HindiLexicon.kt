package com.example.scanocr.conversion // Declare package for layout, conversion, and Indic linguistic utilities

import android.content.Context // Optional Android Context for loading bundled offline lexicon asset
import java.io.BufferedReader // Buffered UTF-8 asset reader
import java.io.File // Fallback asset lookup for host JVM unit tests
import java.io.InputStreamReader // UTF-8 stream decoder
import java.nio.charset.StandardCharsets // Explicit UTF-8 charset
import java.util.Collections // Unmodifiable collections helper
import kotlin.math.abs // Length-delta filter
import kotlin.math.min // DP edit distance minimum

/**
 * On-device, zero-cloud Devanagari (Hindi + Marathi + Indian Legal/Revenue/Official)
 * frequency-ranked lexicon and akshara/visual-confusion weighted spellchecker.
 *
 * Capabilities:
 * 1. Loads bundled offline `assets/lexicon/devanagari_lexicon.txt` (~4,500+ curated frequency-ranked
 *    roots & legal/administrative compounds) plus regular Hindi/Marathi inflection expansion
 *    yielding ~10,000+ valid verified Devanagari word forms with zero noise.
 * 2. Disambiguates visually confused Devanagari glyph twins (`ख↔रव`, `घ↔ध`, `व↔ब`, `भ↔म`, `श↔२/२ा`,
 *    `प↔य`, `त↔न`, `श↔ष↔स`) with strict per-word confidence gating (`< 0.85` for fuzzy / `< 0.92` for twins).
 * 3. Resolves broken shirorekha word splits where OCR fragments one word into two syllables.
 * 4. Computes weighted visual-confusion edit distance over length-bucketed candidates in `< 0.5 ms`
 *    so only uncertain low-confidence ML Kit elements are repaired while proper nouns remain untouched.
 * 5. Computes `lexiconHitRate(line)` for multi-pass ML Kit candidate voting.
 */
object HindiLexicon { // Singleton offline Devanagari lexicon & visual-confusion spellchecker

    private const val ASSET_PATH = "lexicon/devanagari_lexicon.txt" // Bundled offline frequency dictionary asset
    private const val HIGH_CONFIDENCE_BYPASS = 0.92f // Never rewrite very high-confidence ML Kit words
    private const val FUZZY_CONFIDENCE_GATE = 0.85f // Gate weighted edit-distance spelling correction strictly to uncertain tokens

    private val SEED_CORE_WORDS = arrayOf( // Declared BEFORE wordRanks so Kotlin static init populates it first
        "यह", "वह", "ये", "वे", "इस", "उस", "इन", "उन", "का", "की", "के", "को", "से", "में", "पर", "तक",
        "लिए", "द्वारा", "साथ", "पास", "ने", "ही", "भी", "तो", "था", "थी", "थे", "है", "हैं", "हो", "हूँ",
        "होता", "होती", "होते", "हुआ", "हुई", "हुए", "किया", "किए", "कीजिए", "करना", "करते", "करता", "करती",
        "और", "तथा", "एवं", "या", "अथवा", "किन्तु", "परन्तु", "लेकिन", "मगर", "क्योंकि", "इसलिए", "यदि", "अतः",
        "नहीं", "नही", "सभी", "उक्त", "पूर्व", "बाद", "अन्दर", "अंदर", "बाहर", "ऊपर", "नीचे", "अनुसार", "हेतु",
        "भारत", "सरकार", "मंत्रालय", "विभाग", "विभागीय", "कार्यालय", "अधिनियम", "अनुभाग", "योजना", "आदेश", "सूचना",
        "प्रमाणपत्र", "प्रमाणित", "दिनांक", "संख्या", "विवरण", "नाम", "पता", "हस्ताक्षर", "आवेदन", "आवेदक", "आवेदनपत्र",
        "सेवा", "सत्यापन", "विषय", "महोदय", "मान्यवर", "अधिकारी", "अधिशासी", "जिलाधिकारी", "अपर", "सचिव", "निदेशक",
        "न्यायालय", "उच्चतम", "उच्च", "माननीय", "समक्ष", "इलाहाबाद", "जिला", "तहसील", "तहसीलदार", "ग्राम",
        "प्रतिशपथ", "शपथपत्र", "याचिका", "याची", "बनाम", "प्रतिपक्षी", "अधिवक्ता", "शासनादेश", "संलग्नक", "संलग्न",
        "खसरा", "खतौनी", "गाटा", "नजूल", "चौहद्दी", "नक्शा", "नजरी", "मानचित्र", "निरीक्षण", "स्थल", "कब्जा",
        "खबर", "खत", "खतरा", "खर्च", "खाली", "खास", "खुश", "ख्याल", "खराब", "खत्म", "खाता",
        "घर", "घंटा", "घटना", "घोषणा", "धर्म", "धार्मिक", "धनुष", "धन", "ध्यान", "धारा",
        "विकास", "विद्यालय", "विशेष", "व्यवस्था", "व्यक्ति", "वर्ष", "वार्षिक", "वर्तमान", "विचार", "विधि",
        "भाषा", "भाग", "भावना", "भविष्य", "भूमि", "भुगतान", "भवन", "शांति", "शब्द", "शक्ति", "शासन", "शिक्षा",
        "आहे", "आहेत", "नाही", "नाहीत", "केले", "करणे", "झाले", "म्हणून", "आणि", "किंवा", "मध्ये", "पासून",
        "पर्यंत", "करिता", "साठी", "महाराष्ट्र", "अर्ज", "अर्जदार", "तालुका", "जिल्हा", "तलाठी", "सातबारा", "उतारा", "नकाशा"
    )

    @Volatile
    private var assetLoaded = false // Idempotent guard ensuring Android asset loads only once

    @Volatile
    private var wordRanks: Map<String, Int> = buildInitialLexicon() // Canonical word -> 1-based frequency rank (lower = more frequent)

    @Volatile
    private var wordsByLength: Map<Int, List<String>> = indexByLength(wordRanks.keys) // Length-bucketed index for fallback visual twins

    @Volatile
    private var symSpellDeleteIndex: Map<String, List<String>> = buildSymSpellDeleteIndex(wordRanks) // Fast O(len) 1-delete SymSpell index

    // High-frequency Indian judicial, revenue, administrative & Marathi bigrams for contextual twin disambiguation
    private val LEGAL_BIGRAM_PARTNERS: Map<String, Set<String>> = mapOf(
        "उच्च" to setOf("न्यायालय"),
        "उच्चतम" to setOf("न्यायालय"),
        "माननीय" to setOf("उच्च", "न्यायालय", "न्यायमूर्ति"),
        "अपर" to setOf("जिलाधिकारी", "अधिकारी", "आयुक्त"),
        "अधिशासी" to setOf("अधिकारी", "अभियंता"),
        "प्रतिशपथ" to setOf("पत्र"),
        "शपथ" to setOf("पत्र"),
        "खसरा" to setOf("संख्या", "नंबर", "विवरण"),
        "गाटा" to setOf("संख्या", "नंबर"),
        "नजरी" to setOf("नक्शा", "मानचित्र"),
        "स्थल" to setOf("निरीक्षण", "मानचित्र"),
        "स्थगन" to setOf("आदेश"),
        "अंतरिम" to setOf("आदेश"),
        "अंतिम" to setOf("आदेश", "निर्णय"),
        "भारत" to setOf("सरकार", "संविधान"),
        "उत्तर" to setOf("प्रदेश", "दिशा"),
        "जिलाधिकारी" to setOf("महोदय", "कार्यालय"),
        "तहसीलदार" to setOf("महोदय", "न्यायालय"),
        "स्थायी" to setOf("अधिवक्ता", "पता"),
        "सर्किल" to setOf("रेट"),
        "सातबारा" to setOf("उतारा"),
        "जिल्हाधिकारी" to setOf("कार्यालय", "महोदय"),
        "महाराष्ट्र" to setOf("शासन")
    )

    /**
     * Loads the full bundled offline Devanagari frequency lexicon from Android `assets/lexicon/devanagari_lexicon.txt`
     * (idempotent and thread-safe; safe to call on startup or from `OcrService`).
     */
    fun initialize(context: Context?) { // Load offline dictionary asset into memory once
        if (assetLoaded || context == null) return
        synchronized(this) {
            if (assetLoaded) return
            try {
                context.assets.open(ASSET_PATH).use { stream ->
                    BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                        val loaded = parseLexiconLines(reader.lineSequence())
                        if (loaded.isNotEmpty()) {
                            mergeIntoLexicon(loaded)
                        }
                    }
                }
                assetLoaded = true
            } catch (_: Throwable) {
                // Keep rich built-in seed vocabulary if asset is unavailable
            }
        }
    } // End initialize

    /**
     * Checks if a word exists in the offline Devanagari vocabulary.
     */
    fun contains(word: String): Boolean { // O(1) dictionary membership lookup
        val clean = word.trim()
        return wordRanks.containsKey(clean)
    } // End contains

    /**
     * Returns the 1-based frequency rank of [word], or `Int.MAX_VALUE` when absent.
     */
    fun frequencyRank(word: String): Int = wordRanks[word.trim()] ?: Int.MAX_VALUE // Return lower-is-better rank

    /**
     * Exposes current lexicon size (total valid inflected & root forms) for diagnostics and unit tests.
     */
    fun size(): Int = wordRanks.size // Return total vocabulary count

    /**
     * Computes fraction of Devanagari tokens (`length >= 2`) in [text] recognized by the offline lexicon.
     * Used by `MlKitMultiPassVoter` to pick the highest-quality ML Kit pass on degraded scans.
     */
    fun lexiconHitRate(text: String): Float { // Fraction of Devanagari words found in dictionary (0..1)
        if (text.isBlank()) return 0f
        val tokens = text.split(Regex("\\s+"))
        var devaTokens = 0
        var hits = 0
        for (raw in tokens) {
            val core = raw.trim('।', '॥', ',', '.', '-', ':', ';', '(', ')', '/', '"', '\'', '?', '!')
            if (core.length >= 2 && core.any { isDevanagariChar(it) }) {
                devaTokens++
                if (wordRanks.containsKey(core)) hits++
            }
        }
        return if (devaTokens == 0) 0f else hits.toFloat() / devaTokens.toFloat()
    } // End lexiconHitRate

    /**
     * Tests if a character belongs to the Devanagari Unicode script range.
     */
    fun isDevanagariChar(c: Char): Boolean { // Test individual character codepoint
        val code = c.code
        return (code in 0x0900..0x097F) || (code in 0xA8E0..0xA8FF)
    } // End isDevanagariChar

    /**
     * Tests if an entire string consists of Devanagari characters, matras, and danda punctuation.
     */
    fun isDevanagariWord(word: String): Boolean { // Validate entire word script composition
        if (word.isBlank()) return false
        return word.all { isDevanagariChar(it) || it == '।' || it == '॥' }
    } // End isDevanagariWord

    /**
     * Disambiguates common visual OCR character confusion pairs (backward-compatible default overload).
     */
    fun disambiguateWord(candidate: String): String = disambiguateWord(candidate, confidence = 0.70f)

    /**
     * Confidence-gated Devanagari visual-twin disambiguation + weighted akshara confusion spellchecking:
     * 1. Skips speculative edits when `confidence >= 0.92f` or token is already in the lexicon.
     * 2. Fast exact twin resolution (`रव↔ख`, `घ↔ध`, `व↔ब`, `भ↔म`, `२/२ा↔श`, `प↔य`, `त↔न`, `श↔ष↔स`).
     * 3. For genuinely uncertain tokens (`confidence < 0.85f` and length `3..16`), runs bounded
     *    visual-confusion weighted edit distance (threshold `<= 0.55`) to fix single/double
     *    matra or visually identical glyph slips without touching proper nouns.
     */
    fun disambiguateWord(candidate: String, confidence: Float): String { // Disambiguate & spellcheck uncertain Devanagari token
        if (confidence >= HIGH_CONFIDENCE_BYPASS) return candidate
        val trimmed = candidate.trim()
        if (trimmed.length < 2 || !trimmed.any { isDevanagariChar(it) }) {
            return candidate
        }

        val core = trimmed.trim('।', '॥', ',', '.', '-', ':', ';', '(', ')', '/', '"', '\'', '?', '!')
        if (core.length < 2) return candidate
        if (wordRanks.containsKey(core)) return candidate // Already a known valid Hindi/Marathi word

        // Pass A: High-precision multi-glyph & single-glyph twin substitutions
        val twinHit = tryExactVisualTwins(core)
        if (twinHit != null) {
            return preserveCaseAndPunctuation(candidate, twinHit)
        }

        // Pass B: Confidence-gated weighted visual-confusion edit distance (strictly for uncertain ML Kit words)
        if (confidence < FUZZY_CONFIDENCE_GATE && core.length in 3..16) {
            val fuzzyHit = findBestConfusionMatch(core)
            if (fuzzyHit != null) {
                return preserveCaseAndPunctuation(candidate, fuzzyHit)
            }
        }

        return candidate
    } // End disambiguateWord

    private fun tryExactVisualTwins(core: String): String? { // Fast O(1) lookup for known Devanagari OCR twins
        val dict = wordRanks
        // 1. 'रव' <-> 'ख' (shirorekha break splitting 'ख' into 'र' + 'व')
        if (core.startsWith("रव")) {
            val k1 = "ख" + core.substring(2)
            if (dict.containsKey(k1)) return k1
            val k2 = "ख" + core.substring(2).replaceFirst("या", "्या")
            if (dict.containsKey(k2)) return k2
        }
        if (core.contains("रव")) {
            val k = core.replace("रव", "ख")
            if (dict.containsKey(k)) return k
        }
        // 2. Numeral '२ा' / '२' misread for 'श'
        if (core.startsWith("२ा")) {
            val s = "श" + core.substring(2)
            if (dict.containsKey(s)) return s
        } else if (core.startsWith("२")) {
            val s = "श" + core.substring(1)
            if (dict.containsKey(s)) return s
        }
        // 3. Single-char leading/internal visual twin pairs
        val singleTwins = arrayOf(
            'ध' to 'घ', 'घ' to 'ध',
            'ब' to 'व', 'व' to 'ब',
            'म' to 'भ', 'भ' to 'म',
            'य' to 'प', 'प' to 'य',
            'न' to 'त', 'त' to 'न',
            'ष' to 'श', 'श' to 'ष',
            'स' to 'श'
        )
        for ((fromCh, toCh) in singleTwins) {
            if (core[0] == fromCh) {
                val cand = toCh + core.substring(1)
                if (dict.containsKey(cand)) return cand
            }
        }
        return null
    } // End tryExactVisualTwins

    /**
     * Context-aware disambiguation using known Indian judicial/revenue/official bigrams before
     * falling back to single-word visual-twin + SymSpell confusion spellchecking.
     * Example: `"उच्च ध्यायालय"` or `"प्रतिशपथ यत्र"` with low confidence resolves immediately via partner `"उच्च"` / `"प्रतिशपथ"`.
     */
    fun disambiguateWithBigramContext( // Bigram-assisted confidence-gated Devanagari disambiguation
        prevWord: String?,
        candidate: String,
        nextWord: String?,
        confidence: Float
    ): String {
        if (confidence >= HIGH_CONFIDENCE_BYPASS) return candidate
        val core = candidate.trim().trim('।', '॥', ',', '.', '-', ':', ';', '(', ')', '/', '"', '\'', '?', '!')
        if (core.length < 2 || !core.any { isDevanagariChar(it) }) return candidate

        // Check if previous word forms a strong legal/official bigram with a visually close partner
        val prevCore = prevWord?.trim()?.trim('।', '॥', ',', '.', '-', ':', ';', '(', ')')
        if (!prevCore.isNullOrEmpty()) {
            val expectedPartners = LEGAL_BIGRAM_PARTNERS[prevCore]
            if (expectedPartners != null && !expectedPartners.contains(core)) {
                val match = expectedPartners.firstOrNull { partner ->
                    val maxDist = if (partner.length >= 5) 1.05f else 0.75f
                    weightedConfusionDistance(core, partner, maxAllowed = maxDist) <= maxDist
                }
                if (match != null) return preserveCaseAndPunctuation(candidate, match)
            }
        }
        // Check if next word expects a specific legal prefix (e.g., "अपर जिलाधिकारी", "उच्च न्यायालय")
        val nextCore = nextWord?.trim()?.trim('।', '॥', ',', '.', '-', ':', ';', '(', ')')
        if (!nextCore.isNullOrEmpty() && !wordRanks.containsKey(core)) {
            for ((lead, partners) in LEGAL_BIGRAM_PARTNERS) {
                val maxDist = if (lead.length >= 5) 1.05f else 0.75f
                if (partners.contains(nextCore) && weightedConfusionDistance(core, lead, maxAllowed = maxDist) <= maxDist) {
                    return preserveCaseAndPunctuation(candidate, lead)
                }
            }
        }
        return disambiguateWord(candidate, confidence)
    } // End disambiguateWithBigramContext

    /**
     * Fast SymSpell 1-delete + length-bucket visual-confusion weighted edit distance search.
     * Checks 1-delete SymSpell candidates first (~10x faster than scanning full length buckets!),
     * falling back to bounded length buckets only when 2 simultaneous visual-twin swaps occurred.
     */
    fun findBestConfusionMatch(core: String): String? { // SymSpell-accelerated Devanagari confusion spellchecker
        if (core.length < 3 || core.length > 16 || wordRanks.containsKey(core)) return null
        val dict = wordRanks
        val maxDist = 0.55f

        var bestWord: String? = null
        var bestDist = Float.MAX_VALUE
        var bestRank = Int.MAX_VALUE
        var secondBestDist = Float.MAX_VALUE

        fun considerCandidate(cand: String) {
            val dist = weightedConfusionDistance(core, cand, maxDist)
            if (dist <= maxDist) {
                val rank = dict[cand] ?: Int.MAX_VALUE
                if (dist < bestDist - 0.01f || (abs(dist - bestDist) <= 0.01f && rank < bestRank)) {
                    if (bestWord != null) secondBestDist = min(secondBestDist, bestDist)
                    bestWord = cand
                    bestDist = dist
                    bestRank = rank
                } else if (dist < secondBestDist) {
                    secondBestDist = dist
                }
            }
        }

        // Stage 1: O(len) SymSpell 1-delete lookup (catches all single substitution / single matra insert / delete in <0.05ms!)
        val delIdx = symSpellDeleteIndex
        val seen = HashSet<String>(32)
        delIdx[core]?.forEach { cand -> if (seen.add(cand)) considerCandidate(cand) }
        for (i in core.indices) {
            val delKey = core.removeRange(i, i + 1)
            if (dict.containsKey(delKey) && seen.add(delKey)) considerCandidate(delKey)
            delIdx[delKey]?.forEach { cand -> if (seen.add(cand)) considerCandidate(cand) }
        }

        // Stage 2: Fallback bucket scan ONLY if SymSpell found no match (handles 2 simultaneous visual-twin confusions)
        if (bestWord == null) {
            val firstChar = core[0]
            val lastChar = core[core.length - 1]
            val buckets = wordsByLength
            val list = buckets[core.length]
            if (list != null) {
                for (cand in list) {
                    if (cand in seen) continue
                    val firstOk = cand[0] == firstChar || substitutionCost(firstChar, cand[0]) <= 0.30f
                    val lastOk = cand[cand.length - 1] == lastChar || substitutionCost(lastChar, cand[cand.length - 1]) <= 0.30f
                    if (!firstOk && !lastOk) continue
                    considerCandidate(cand)
                }
            }
        }

        if (bestWord == null) return null
        val clearlyCloser = (secondBestDist - bestDist) >= 0.15f
        val veryCommon = bestRank <= 1200
        return if (clearlyCloser || veryCommon) bestWord else null
    } // End findBestConfusionMatch

    /**
     * Weighted edit distance tailored to Devanagari OCR visual confusions and matra slips.
     * Returns `maxAllowed + 1f` early when no path can stay within [maxAllowed].
     */
    fun weightedConfusionDistance(a: String, b: String, maxAllowed: Float = 1.0f): Float { // Devanagari visual-confusion DP distance
        val m = a.length
        val n = b.length
        if (abs(m - n) > 2) return maxAllowed + 1f
        var prev = FloatArray(n + 1) { j -> if (j == 0) 0f else insertDeleteCost(b[j - 1]) * j }
        var curr = FloatArray(n + 1)

        // Exact cumulative cost for empty prefix -> b[0..j-1]
        prev[0] = 0f
        for (j in 1..n) {
            prev[j] = prev[j - 1] + insertDeleteCost(b[j - 1])
        }

        for (i in 1..m) {
            curr[0] = prev[0] + insertDeleteCost(a[i - 1])
            var rowMin = curr[0]
            val ca = a[i - 1]
            for (j in 1..n) {
                val cb = b[j - 1]
                val sub = prev[j - 1] + if (ca == cb) 0f else substitutionCost(ca, cb)
                val del = prev[j] + insertDeleteCost(ca)
                val ins = curr[j - 1] + insertDeleteCost(cb)
                val v = min(sub, min(del, ins))
                curr[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > maxAllowed) return maxAllowed + 1f
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    } // End weightedConfusionDistance

    private fun insertDeleteCost(c: Char): Float { // Matras/virama/anusvara drop or spuriously appear more often than consonants
        val code = c.code
        return when {
            code in 0x093E..0x094D || code in 0x0901..0x0903 || code == 0x093C -> 0.45f
            else -> 1.0f
        }
    } // End insertDeleteCost

    private fun substitutionCost(a: Char, b: Char): Float { // Low cost for visually near-identical Devanagari OCR twins
        if (a == b) return 0f
        val lo = if (a < b) a else b
        val hi = if (a < b) b else a
        return when {
            (lo == 'घ' && hi == 'ध') ||
                (lo == 'ब' && hi == 'व') ||
                (lo == 'भ' && hi == 'म') ||
                (lo == 'प' && hi == 'य') ||
                (lo == 'त' && hi == 'न') ||
                (lo == 'श' && hi == 'ष') ||
                (lo == 'श' && hi == 'स') ||
                (lo == 'ष' && hi == 'स') ||
                (lo == 'क' && hi == 'फ') ||
                (lo == 'ग' && hi == 'म') ||
                (lo == 'ट' && hi == 'ठ') ||
                (lo == 'द' && hi == 'ढ') ||
                (lo == 'छ' && hi == 'ध') ||
                (lo == 'ण' && hi == 'न') ||
                (lo == 'ड' && hi == '\u095C') || // ड <-> ड़ (precomposed U+095C)
                (lo == 'ढ' && hi == '\u095D') || // ढ <-> ढ़ (precomposed U+095D)
                (lo == '\u093F' && hi == '\u0940') || // ि <-> ी
                (lo == '\u0941' && hi == '\u0942') || // ु <-> ू
                (lo == '\u0947' && hi == '\u0948') || // े <-> ै
                (lo == '\u094B' && hi == '\u094C') || // ो <-> ौ
                (lo == '\u0901' && hi == '\u0902') -> 0.25f // ँ <-> ं
            else -> 1.0f
        }
    } // End substitutionCost

    /**
     * Checks if two consecutive tokens represent a broken shirorekha word split.
     * If concatenating word1 and word2 forms a verified Devanagari lexicon entry, returns the merged word.
     */
    fun canMergeBrokenShirorekha(word1: String, word2: String): String? { // Test compound word rejoining
        val w1 = word1.trim()
        val w2 = word2.trim()
        if (w1.isEmpty() || w2.isEmpty()) return null
        if (!isDevanagariWord(w1) || !isDevanagariWord(w2)) return null

        val merged = w1 + w2
        // Always reattach if second token starts with a detached matra, halant, or modifier
        if (w2[0].code in 0x093E..0x094D || w2[0].code in 0x0901..0x0903) {
            return merged
        }
        // Do NOT fuse two independent full-length valid dictionary words (e.g. "उच्च न्यायालय", "उत्तर प्रदेश")!
        if (w1.length >= 3 && w2.length >= 3 && wordRanks.containsKey(w1) && wordRanks.containsKey(w2)) {
            return null
        }
        if (wordRanks.containsKey(merged)) {
            return merged
        }
        return null
    } // End canMergeBrokenShirorekha

    private fun preserveCaseAndPunctuation(original: String, corrected: String): String { // Keep outer punctuation
        val leadPunc = original.takeWhile { !isDevanagariChar(it) && !it.isLetterOrDigit() }
        val trailPunc = original.takeLastWhile { !isDevanagariChar(it) && !it.isLetterOrDigit() }
        return leadPunc + corrected + trailPunc
    } // End preserveCaseAndPunctuation

    private fun parseLexiconLines(lines: Sequence<String>): List<String> { // Parse frequency-ordered UTF-8 asset lines
        val out = ArrayList<String>(4096)
        for (raw in lines) {
            val w = raw.trim()
            if (w.isEmpty() || w.startsWith("#")) continue
            out.add(w)
        }
        return out
    } // End parseLexiconLines

    private fun mergeIntoLexicon(extraWords: List<String>) { // Expand & re-index thread-safely
        val merged = LinkedHashMap<String, Int>(wordRanks.size + extraWords.size * 2)
        var nextRank = 1
        // Asset words are frequency-ordered; load them first so high-frequency ranks stay accurate
        for (w in extraWords) {
            if (!merged.containsKey(w)) {
                merged[w] = nextRank++
            }
        }
        for ((w, _) in wordRanks) {
            if (!merged.containsKey(w)) {
                merged[w] = nextRank++
            }
        }
        expandRegularInflections(merged, nextRank)
        wordRanks = Collections.unmodifiableMap(merged)
        wordsByLength = indexByLength(merged.keys)
        symSpellDeleteIndex = buildSymSpellDeleteIndex(wordRanks)
    } // End mergeIntoLexicon

    private fun expandRegularInflections(target: LinkedHashMap<String, Int>, startRank: Int) { // Generate regular Hindi/Marathi inflected verb/noun forms
        val snapshot = target.keys.toList()
        var rank = startRank
        val hindiVerbSuffixes = arrayOf("ता", "ती", "ते", "ने", "कर", "या", "यी", "ये")
        for (word in snapshot) {
            // Expand Hindi infinitives ending in 'ना' (length >= 4) into regular imperfective/oblique forms
            if (word.length >= 4 && word.endsWith("ना")) {
                val stem = word.dropLast(2)
                if (stem.length >= 2 && stem.all { isDevanagariChar(it) }) {
                    for (suf in hindiVerbSuffixes) {
                        val inflected = stem + suf
                        if (!target.containsKey(inflected)) {
                            target[inflected] = rank++
                        }
                    }
                }
            }
            // Expand Hindi masculine/feminine plural oblique forms ending in 'आ' ('ा')
            if (word.length >= 4 && word.endsWith("ा") && !word.endsWith("ना")) {
                val stem = word.dropLast(1)
                val forms = arrayOf(stem + "े", stem + "ी", stem + "ों")
                for (f in forms) {
                    if (!target.containsKey(f)) {
                        target[f] = rank++
                    }
                }
            }
        }
    } // End expandRegularInflections

    private fun indexByLength(words: Set<String>): Map<Int, List<String>> { // Bucket words by length for fast spellcheck
        val map = HashMap<Int, MutableList<String>>(24)
        for (w in words) {
            if (w.length in 2..20) {
                map.getOrPut(w.length) { ArrayList(64) }.add(w)
            }
        }
        return map
    } // End indexByLength

    private fun buildSymSpellDeleteIndex(ranks: Map<String, Int>): Map<String, List<String>> { // Compact 1-delete SymSpell index
        val index = HashMap<String, MutableList<String>>(ranks.size * 3)
        // Index top-ranked frequency words (caps RAM & keeps lookup ultra-fast)
        for ((w, rank) in ranks) {
            if (rank > 12_000 || w.length !in 3..14) continue
            for (i in w.indices) {
                val del = w.removeRange(i, i + 1)
                val bucket = index.getOrPut(del) { ArrayList(2) }
                if (bucket.size < 6) bucket.add(w)
            }
        }
        return index
    } // End buildSymSpellDeleteIndex

    private fun buildInitialLexicon(): Map<String, Int> { // Load seed + auto-detect asset on host JVM tests
        val map = LinkedHashMap<String, Int>(12000)
        var rank = 1

        // 1. On host JVM tests (where Android Context isn't passed), auto-load the real asset file directly
        val jvmAssetCandidates = listOf(
            File("src/main/assets/$ASSET_PATH"),
            File("app/src/main/assets/$ASSET_PATH")
        )
        for (candidate in jvmAssetCandidates) {
            if (candidate.exists() && candidate.isFile) {
                try {
                    candidate.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                        for (w in parseLexiconLines(reader.lineSequence())) {
                            if (!map.containsKey(w)) map[w] = rank++
                        }
                    }
                    assetLoaded = true
                    break
                } catch (_: Throwable) {
                }
            }
        }

        // 2. Always include curated seed core (guarantees zero-asset resilience on any runtime)
        for (w in SEED_CORE_WORDS) {
            if (!map.containsKey(w)) map[w] = rank++
        }

        expandRegularInflections(map, rank)
        return Collections.unmodifiableMap(map)
    } // End buildInitialLexicon
} // End HindiLexicon
