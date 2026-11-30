package com.example.scanocr.conversion // Declare package for layout, conversion, and Indic linguistic utilities
//
import java.text.Normalizer // Import Unicode Normalizer for canonical NFC decomposition and composition
import java.util.regex.Pattern // Import regex Pattern for compiled expression performance
//
// IndicOrthographicCorrector implements multi-pass orthographic normalization for Devanagari OCR:
// 1. Canonical Unicode NFC normalization for all Devanagari characters, matras, and nuktas.
// 2. Stray intra-word Latin 'T' -> 'ा' repair (common typewriter photocopy artifact like 'भTग' -> 'भाग').
// 3. Inverted short 'i' matra reordering: transforms '\u093F + consonant' into canonical 'consonant + \u093F'.
// 4. Detached vowel matra, halant, and nukta reattachment to eliminate stray whitespace gaps.
// 5. Separated conjunct (संयुक्ताक्षर) rejoining (e.g. 'क ् ष' -> 'क्ष').
// 6. Sentence punctuation normalization: maps ASCII pipes '|' and '||' into Devanagari Dandas '।' and '॥'.
// 7. Confidence-gated shirorekha-break rejoining and glyph twin disambiguation via HindiLexicon.
object IndicOrthographicCorrector { // Singleton object performing multi-pass orthographic correction
//
    // Pre-compiled regex patterns for zero-allocation regex passes
    private val INTRA_DEVANAGARI_STRAY_T: Pattern = Pattern.compile("([\\u0915-\\u0939\\u0958-\\u095F][\\u093C]?)T(?=[\\u0900-\\u097F]|\\b)") // Stray ASCII 'T' right after Devanagari consonant -> aa-matra 'ा'
    private val INVERTED_SHORT_I: Pattern = Pattern.compile("(^|[^\\u0915-\\u0939\\u0958-\\u095F\\u093C])([\\u093F])([\\u0915-\\u0939\\u0958-\\u095F][\\u093C]?)") // Matches inverted short 'i' only when NOT preceded by a consonant
    private val DETACHED_MATRAS: Pattern = Pattern.compile("([\\u0915-\\u0939\\u0958-\\u095F][\\u093C]?)\\s+([\\u093E-\\u094C\\u0962\\u0963])") // Matches consonant separated from matra
    private val DETACHED_HALANT: Pattern = Pattern.compile("([\\u0915-\\u0939\\u0958-\\u095F][\\u093C]?)\\s+([\\u094D])") // Matches consonant separated from virama
    private val SEPARATED_CONJUNCT: Pattern = Pattern.compile("([\\u0915-\\u0939\\u0958-\\u095F][\\u093C]?[\\u094D])\\s+([\\u0915-\\u0939\\u0958-\\u095F])") // Matches half-consonant separated from full consonant
    private val DETACHED_MODIFIERS: Pattern = Pattern.compile("([\\u0900-\\u094F])\\s+([\\u0901-\\u0903])") // Matches detached anusvara, chandrabindu, or visarga
    private val DETACHED_NUKTA: Pattern = Pattern.compile("([\\u0915-\\u0939])\\s+([\\u093C])") // Matches detached nukta dot
    private val DOUBLE_DANDA_PIPE: Pattern = Pattern.compile("([\\u0900-\\u097F])\\s*\\|\\|") // Matches double pipe following Indic character
    private val SINGLE_DANDA_PIPE: Pattern = Pattern.compile("([\\u0900-\\u097F])\\s*\\|") // Matches single pipe following Indic character
//
    // Backward-compatible default entry point (uses medium confidence so standard repairs apply).
    fun correctText(rawText: String?): String = correctText(rawText, confidence = 0.70f)
//
    // Executes the complete orthographic correction pipeline with confidence gating:
    // - Returns original text untouched if blank or non-Indic.
    // - Runs NFC normalization, matra repairs, conjunct rejoining, punctuation, and lexicon disambiguation.
    // - When confidence >= 0.92f (e.g. crisp printed lines or validated Gemma Vision output), skips
    //   speculative visual-twin rewrites while keeping deterministic Unicode NFC and matra repairs.
    fun correctText(rawText: String?, confidence: Float): String { // Main orthographic correction entry point
        if (rawText.isNullOrBlank()) return "" // Return empty string for null or blank input
//
        // Check if string contains any Indic characters (Devanagari, Bengali, Gujarati, etc.)
        val hasIndic = rawText.any { it.code in 0x0900..0x0D7F || it.code in 0xA8E0..0xA8FF } // Test Indic range
        if (!hasIndic) { // Bypass Indic pipeline for purely Latin/numeric content
            return Normalizer.normalize(rawText.trim(), Normalizer.Form.NFC) // Return NFC normalized Latin text
        } // End non-Indic fast path
//
        // Pass 1: Canonical Unicode NFC normalization
        var text = Normalizer.normalize(rawText.trim(), Normalizer.Form.NFC) // Decompose and compose canonically
//
        // Pass 1b: Repair stray ASCII 'T' misread for aa-matra 'ा' inside Devanagari words on low-confidence scans
        if (confidence < 0.92f) {
            text = INTRA_DEVANAGARI_STRAY_T.matcher(text).replaceAll("$1\u093E")
        }
//
        // Pass 2: Inverted short 'i' matra reordering
        text = INVERTED_SHORT_I.matcher(text).replaceAll("$1$3$2") // Reorder leading isolated \u093F to [consonant + \u093F]
//
        // Pass 3: Detached matra, halant, and modifier reattachment
        text = DETACHED_MATRAS.matcher(text).replaceAll("$1$2") // Reattach vowel matras
        text = DETACHED_HALANT.matcher(text).replaceAll("$1$2") // Reattach halant (virama)
        text = SEPARATED_CONJUNCT.matcher(text).replaceAll("$1$2") // Rejoin broken conjuncts
        text = DETACHED_MODIFIERS.matcher(text).replaceAll("$1$2") // Reattach anusvara/chandrabindu
        text = DETACHED_NUKTA.matcher(text).replaceAll("$1$2") // Reattach nukta dot
//
        // Pass 4: Punctuation normalization (ASCII pipes to Devanagari Dandas)
        text = DOUBLE_DANDA_PIPE.matcher(text).replaceAll("$1 ॥") // Replace || with double danda
        text = SINGLE_DANDA_PIPE.matcher(text).replaceAll("$1 ।") // Replace | with single danda
//
        // Pass 5: Line-by-line token rejoining (broken shirorekha) and confidence-gated lexicon disambiguation
        text = processLinesWithLexicon(text, confidence) // Run vocabulary-based disambiguation and shirorekha merger
//
        return text // Return finalized, orthographically accurate text
    } // End correctText function
//
    // Processes lines individually to preserve paragraph structure while applying token-level
    // shirorekha mergers and lexicon-based visual disambiguation.
    private fun processLinesWithLexicon(text: String, confidence: Float): String { // Process each line with vocabulary rules
        val lines = text.split("\n") // Split text into individual lines
        val result = StringBuilder(text.length + 32) // Allocate string builder with margin
//
        for ((lineIndex, line) in lines.withIndex()) { // Iterate lines
            if (lineIndex > 0) result.append("\n") // Preserve line breaks
            if (line.isBlank()) { // Handle blank lines
                result.append(line) // Preserve empty line
                continue // Next line
            } // End blank line check
//
            val tokens = line.split(" ") // Split line into space-delimited tokens
            val processedTokens = mutableListOf<String>() // Accumulate processed tokens
            var i = 0 // Token pointer
//
            while (i < tokens.size) { // Walk tokens
                val current = tokens[i].trim() // Read current token
                if (current.isEmpty()) { // Handle multiple consecutive spaces
                    i++ // Advance pointer
                    continue // Next token
                } // End empty check
//
                // Check if current token and next token can be merged (broken shirorekha)
                if (i + 1 < tokens.size) { // Look ahead to next token
                    val next = tokens[i + 1].trim() // Read next token
                    val merged = HindiLexicon.canMergeBrokenShirorekha(current, next) // Check lexicon merge
                    if (merged != null) { // Successful merge
                        val disambiguatedMerged = HindiLexicon.disambiguateWord(merged, confidence) // Disambiguate merged word
                        processedTokens.add(disambiguatedMerged) // Add merged word
                        i += 2 // Skip both merged tokens
                        continue // Next iteration
                    } // End merged check
                } // End lookahead check
//
                // Disambiguate single token ('ख' vs 'रव', 'घ' vs 'ध', etc.)
                val disambiguated = HindiLexicon.disambiguateWord(current, confidence) // Disambiguate single token
                processedTokens.add(disambiguated) // Add to token list
                i++ // Advance pointer
            } // End tokens loop
//
            result.append(processedTokens.joinToString(" ")) // Rejoin tokens with single spaces
        } // End lines loop
//
        return result.toString() // Return processed multi-line text
    } // End processLinesWithLexicon function
} // End IndicOrthographicCorrector object
