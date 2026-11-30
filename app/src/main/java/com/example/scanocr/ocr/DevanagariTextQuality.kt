package com.example.scanocr.ocr

/**
 * Cheap, dependency-free well-formedness score for Devanagari OCR output.
 *
 * Recognizer confidence alone is unreliable on degraded photocopies (PP-OCR returned ~0.87 for
 * "पर्शखाा बाद"). Malformed akshara structure is a much better tell: a word starting with a matra,
 * two matras in a row, a halant followed by a vowel sign, or Latin letters glued to Devanagari
 * letters. Those patterns essentially never occur in genuine Hindi/Marathi text.
 */
object DevanagariTextQuality {

    private fun isDevanagari(c: Char) = c.code in 0x0900..0x097F
    private fun isConsonant(c: Char) = c.code in 0x0915..0x0939 || c.code in 0x0958..0x095F
    private fun isIndependentVowel(c: Char) = c.code in 0x0904..0x0914 || c.code in 0x0960..0x0961
    private fun isMatra(c: Char) = c.code in 0x093E..0x094C || c.code == 0x0962 || c.code == 0x0963 || c.code == 0x093A || c.code == 0x093B || c.code == 0x094E || c.code == 0x094F
    private fun isModifier(c: Char) = c.code in 0x0900..0x0903 || c.code == 0x093C // chandrabindu, anusvara, visarga, nukta
    private const val HALANT = '\u094D'
    private fun isLatinLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'
    private fun isDevanagariLetterLike(c: Char) = isConsonant(c) || isIndependentVowel(c)
    private fun isNonAbbrevDigit(c: Char) = (c in '1'..'9') || (c.code in 0x0967..0x096F) // Digits 1-9 / १-९ glued into letters indicate OCR corruption (0/० allowed for abbreviations like सं0, ई0)

    /** True when a single whitespace-delimited token is structurally valid. */
    fun isWellFormedToken(token: String): Boolean {
        if (token.isEmpty()) return true
        val hasDev = token.any { isDevanagariLetterLike(it) || isMatra(it) || it == HALANT }
        if (!hasDev) return true // digits, punctuation, pure Latin: not judged here
        if (token.any { isLatinLetter(it) }) return false // script mixing inside a single word (e.g. भTीम, Tजला)
        if (token.any { isNonAbbrevDigit(it) }) return false // embedded digits inside a Devanagari word (e.g. भ१, 8सहदहर)
        var prev = '\u0000'
        for ((i, c) in token.withIndex()) {
            if (!isDevanagari(c)) { prev = c; continue }
            val atStart = i == 0 || !isDevanagari(prev)
            when {
                atStart && (isMatra(c) || c == HALANT) -> return false // word cannot start with a dependent sign
                c == HALANT && !(isConsonant(prev) || prev == '\u093C') -> return false // halant must follow a consonant
                isMatra(c) && isMatra(prev) -> return false // two vowel signs in a row
                isMatra(c) && prev == HALANT -> return false // vowel sign directly after halant
                isMatra(c) && !(isConsonant(prev) || prev == '\u093C') && !isModifier(prev) -> return false // matra must hang on a consonant
                prev == HALANT && !isConsonant(c) -> {
                    // halant may only precede a consonant (conjunct); word-final halant is tolerated
                    return false
                }
            }
            prev = c
        }
        return true
    }

    /**
     * Fraction of Devanagari-bearing tokens that are well-formed (1.0 = all, 0.0 = none).
     * Text without any Devanagari-bearing token scores 1.0 because it is not judged by this check.
     */
    fun score(text: String): Float {
        var judged = 0
        var good = 0
        for (token in text.split(' ', '\n', '\t')) {
            if (token.isEmpty()) continue
            val hasDev = token.any { isDevanagari(it) }
            if (!hasDev) continue
            judged++
            if (isWellFormedToken(token)) good++
        }
        return if (judged == 0) 1f else good.toFloat() / judged.toFloat()
    }

    /** True when the text contains at least one Devanagari letter. */
    fun hasDevanagari(text: String) = text.any { isDevanagariLetterLike(it) }
}
