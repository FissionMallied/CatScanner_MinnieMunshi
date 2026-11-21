package com.example.scanocr.conversion // Declare package for layout, conversion, and Indic linguistic utilities
//
import java.util.Collections // Import Collections utility for unmodifiable set wrappers
//
// HindiLexicon provides an on-device, zero-dependency Devanagari vocabulary and trie-like lookup
// for Phase 1 and Phase 3 of the Hindi OCR enhancement roadmap:
// 1. Disambiguates visually confused Devanagari glyph twins (e.g. 'ख' vs 'रव', 'घ' vs 'ध', 'व' vs 'ब').
// 2. Resolves broken shirorekha word splits where OCR fragments a single compound word into syllables.
// 3. Validates candidate words in O(1) time without external network or heavy disk assets.
object HindiLexicon { // Singleton object holding verified Devanagari vocabulary and disambiguation rules
//
    private val WORDS: Set<String> = buildLexicon() // Pre-indexed hash set of canonical Hindi words
//
    // Checks if a word exists in the curated Hindi vocabulary.
    fun contains(word: String): Boolean { // Query lexicon membership
        val clean = word.trim() // Trim leading and trailing whitespace
        return WORDS.contains(clean) // Check O(1) existence in dictionary set
    } // End contains function
//
    // Tests if a character belongs to the Devanagari Unicode script range.
    fun isDevanagariChar(c: Char): Boolean { // Test individual character codepoint
        val code = c.code // Read integer Unicode codepoint
        return (code in 0x0900..0x097F) || (code in 0xA8E0..0xA8FF) // Match Devanagari or Devanagari Extended block
    } // End isDevanagariChar function
//
    // Tests if an entire string consists of Devanagari characters, matras, and common punctuation.
    fun isDevanagariWord(word: String): Boolean { // Validate entire word script composition
        if (word.isBlank()) return false // Return false for empty or whitespace-only strings
        return word.all { isDevanagariChar(it) || it == '।' || it == '॥' } // Check every character against Devanagari blocks
    } // End isDevanagariWord function
//
    // Disambiguates common visual OCR character confusion pairs:
    // - Only modifies the word if the candidate itself is NOT in the lexicon, BUT the substitution IS.
    // - 'ख' vs 'रव' (e.g. 'रवबर' -> 'खबर', 'रवयाल' -> 'ख्याल' or 'खयाल', but preserves 'रवाना')
    // - 'घ' vs 'ध' (e.g. 'धंट' -> 'घंट', 'घर्म' -> 'धर्म', 'घनुष' -> 'धनुष')
    // - 'व' vs 'ब' (e.g. 'बिकास' -> 'विकास', 'बिद्यालय' -> 'विद्यालय', 'बिभाग' -> 'विभाग')
    // - 'भ' vs 'म' (e.g. 'मारत' -> 'भारत', 'मूमि' -> 'भूमि')
    // - 'श' vs '२ा' or '२' (e.g. '२ांति' -> 'शांति', '२ब्द' -> 'शब्द')
    fun disambiguateWord(candidate: String): String { // Disambiguate visually confusable Hindi glyphs
        val trimmed = candidate.trim() // Strip surrounding whitespace
        if (trimmed.length < 2 || !trimmed.any { isDevanagariChar(it) }) { // Fast exit for single chars or non-Indic tokens
            return candidate // Return unmodified
        } // End length check
//
        // If the candidate word is already a known, valid Hindi word, preserve it untouched!
        if (WORDS.contains(trimmed)) { // Check if word is already valid
            return candidate // Do not modify genuine words
        } // End valid check
//
        // 1. Check 'रव' vs 'ख' (Most common Devanagari OCR confusion due to shirorekha disconnection)
        if (trimmed.startsWith("रव")) { // Word begins with 'रव'
            val candidateKha = "ख" + trimmed.substring(2) // Substitute leading 'रव' with 'ख'
            if (WORDS.contains(candidateKha)) { // Check if 'ख' substitution yields valid word
                return preserveCaseAndPunctuation(candidate, candidateKha) // Return corrected word
            } // End candidateKha check
            val candidateKhya = "ख" + trimmed.substring(2).replaceFirst("या", "्या") // Substitute 'रवया' with 'ख्या'
            if (WORDS.contains(candidateKhya)) { // Check conjunct form
                return preserveCaseAndPunctuation(candidate, candidateKhya) // Return corrected conjunct word
            } // End candidateKhya check
        } // End 'रव' prefix check
//
        if (trimmed.contains("रव")) { // Internal 'रव'
            val candidateKha = trimmed.replace("रव", "ख") // Substitute internal 'रव' with 'ख'
            if (WORDS.contains(candidateKha)) { // Check if substitution is valid
                return preserveCaseAndPunctuation(candidate, candidateKha) // Return corrected word
            } // End internal candidateKha check
        } // End internal 'रव' check
//
        // 2. Check 'घ' vs 'ध'
        if (trimmed.startsWith("ध")) { // Word begins with 'ध'
            val candidateGha = "घ" + trimmed.substring(1) // Substitute 'घ'
            if (WORDS.contains(candidateGha)) { // Check if 'घ' word is valid
                return preserveCaseAndPunctuation(candidate, candidateGha) // Return corrected word
            } // End candidateGha check
        } else if (trimmed.startsWith("घ")) { // Word begins with 'घ'
            val candidateDha = "ध" + trimmed.substring(1) // Substitute 'ध'
            if (WORDS.contains(candidateDha)) { // Check if 'ध' word is valid
                return preserveCaseAndPunctuation(candidate, candidateDha) // Return corrected word
            } // End candidateDha check
        } // End 'घ' vs 'ध' check
//
        // 3. Check 'ब' vs 'व' (Common phonetic/visual confusion)
        if (trimmed.startsWith("ब")) { // Word begins with 'ब'
            val candidateVa = "व" + trimmed.substring(1) // Substitute 'व'
            if (WORDS.contains(candidateVa)) { // Check if 'व' word is valid
                return preserveCaseAndPunctuation(candidate, candidateVa) // Return corrected word
            } // End candidateVa check
        } // End 'ब' vs 'व' check
//
        // 4. Check 'म' vs 'भ'
        if (trimmed.startsWith("म")) { // Word begins with 'म'
            val candidateBha = "भ" + trimmed.substring(1) // Substitute 'भ'
            if (WORDS.contains(candidateBha)) { // Check if 'भ' word is valid
                return preserveCaseAndPunctuation(candidate, candidateBha) // Return corrected word
            } // End candidateBha check
        } // End 'म' vs 'भ' check
//
        // 5. Check numeral '२' / '२ा' substituted for 'श'
        if (trimmed.startsWith("२ा")) { // '२ा' substituted for 'श'
            val candidateSha = "श" + trimmed.substring(2) // Replace '२ा' with 'श'
            if (WORDS.contains(candidateSha)) { // Check valid word
                return preserveCaseAndPunctuation(candidate, candidateSha) // Return corrected word
            } // End candidateSha check
        } else if (trimmed.startsWith("२")) { // '२' substituted for 'श'
            val candidateSha = "श" + trimmed.substring(1) // Replace '२' with 'श'
            if (WORDS.contains(candidateSha)) { // Check valid word
                return preserveCaseAndPunctuation(candidate, candidateSha) // Return corrected word
            } // End candidateSha check
        } // End '२' check
//
        return candidate // Return unchanged if no substitution yielded a verified lexicon word
    } // End disambiguateWord function
//
    // Checks if two consecutive tokens represent a broken shirorekha word split.
    // If concatenating word1 and word2 forms a verified Hindi lexicon entry, returns the merged word.
    fun canMergeBrokenShirorekha(word1: String, word2: String): String? { // Test compound word rejoining
        val w1 = word1.trim() // Clean first token
        val w2 = word2.trim() // Clean second token
        if (w1.isEmpty() || w2.isEmpty()) return null // Return null if either token is blank
        if (!isDevanagariWord(w1) || !isDevanagariWord(w2)) return null // Both tokens must be Devanagari
//
        val merged = w1 + w2 // Concatenate candidate tokens
        if (WORDS.contains(merged)) { // Check if merged token is a verified lexicon entry
            return merged // Return merged compound word
        } // End merged check
//
        // Also test if second token begins with a matra or halant that was erroneously split
        if (w2.isNotEmpty() && (w2[0].code in 0x093E..0x094D)) { // Second token starts with matra or halant
            val directMerge = w1 + w2 // Concatenate directly
            return directMerge // Return directly merged token
        } // End matra split check
//
        return null // Cannot merge
    } // End canMergeBrokenShirorekha function
//
    // Helper to preserve leading or trailing punctuation from the original token.
    private fun preserveCaseAndPunctuation(original: String, corrected: String): String { // Wrap corrected word with original punctuation
        val leadPunc = original.takeWhile { !isDevanagariChar(it) && !it.isLetterOrDigit() } // Extract leading punctuation
        val trailPunc = original.takeLastWhile { !isDevanagariChar(it) && !it.isLetterOrDigit() } // Extract trailing punctuation
        return leadPunc + corrected + trailPunc // Recombine punctuation
    } // End preserveCaseAndPunctuation function
//
    // Builds and returns the comprehensive in-memory set of Hindi words and stems (~600 core words).
    private fun buildLexicon(): Set<String> { // Initialize curated lexicon set
        val set = HashSet<String>(750) // Allocate hash set with load-factor head-room
//
        // Core pronouns, postpositions, and aux verbs
        val coreGrammar = arrayOf( // Common grammatical words
            "यह", "वह", "ये", "वे", "इस", "उस", "इन", "उन", "का", "की", "के", "को", "से", "में", "पर", "तक", // Postpositions
            "लिए", "द्वारा", "साथ", "पास", "ने", "ही", "भी", "तो", "था", "थी", "थे", "है", "हैं", "हो", "हूँ", // Aux verbs
            "होता", "होती", "होते", "हुआ", "हुई", "हुए", "किया", "किए", "कीजिए", "करना", "करते", "करता", "करती", // Verb forms
            "और", "तथा", "एवं", "या", "अथवा", "किन्तु", "परन्तु", "लेकिन", "मगर", "क्योंकि", "इसलिए", "यदि", "तो", // Conjunctions
            "जब", "तब", "कब", "कहाँ", "यहाँ", "वहाँ", "जहाँ", "कैसे", "ऐसे", "वैसे", "जैसे", "कौन", "क्या", "कुछ" // Adverbs / interrogatives
        ) // End coreGrammar
        Collections.addAll(set, *coreGrammar) // Add core grammar words
//
        // Administrative, official, legal, and educational terms (Frequent in scanned docs)
        val adminTerms = arrayOf( // Official document vocabulary
            "भारत", "सरकार", "मंत्रालय", "विभाग", "कार्यालय", "अधिनियम", "अनुभाग", "योजना", "आदेश", "सूचना", // Institutions
            "प्रमाणपत्र", "प्रमाणित", "दिनांक", "संख्या", "विवरण", "नाम", "पता", "हस्ताक्षर", "आवेदन", "आवेदक", // Form fields
            "सेवा", "सत्यापन", "विषय", "महोदय", "अधिकारी", "सचिव", "निदेशक", "आयोग", "परिषद", "संस्थान", // Designations
            "विश्वविद्यालय", "महाविद्यालय", "विद्यालय", "पुस्तकालय", "पुस्तक", "शिक्षा", "स्वास्थ्य", "विकास", "कार्य", "प्रगति", "रिपोर्ट", // Education / public
            "अखिल", "आयुर्विज्ञान", "प्रतिवेदन", "नियम", "शर्तें", "मूल्य", "राशि", "रुपये", "खाता", "बैंक", "शाखा", "पंजीकरण", "क्रमांक", // Banking / health / finance
            "पंजीकृत", "मुख्यालय", "संसद", "विधानसभा", "न्यायालय", "उच्चतम", "उच्च", "जिला", "तहसील", "ग्राम", // Judicial / municipal
            "पंचायत", "नगर", "निगम", "राज्य", "केंद्रीय", "राष्ट्रीय", "अंतरराष्ट्रीय", "प्रशासन", "प्रशासनिक" // Administrative entities
        ) // End adminTerms
        Collections.addAll(set, *adminTerms) // Add administrative terms
//
        // Frequent 'ख' words (Crucial for disambiguating 'रव' vs 'ख')
        val khaWords = arrayOf( // Words with 'ख'
            "खबर", "खत", "खतरा", "खर्च", "खाद्य", "खाली", "खास", "खुश", "खुलना", "खुला", "खेती", "खेल", // Everyday terms
            "खोदना", "खोज", "खुराक", "खूब", "खूबसूरत", "ख्याल", "खराब", "खरीद", "खरीदना", "खत्म", "खिलाड़ी", // Descriptives
            "खिलौना", "खिड़की", "खड़ा", "खड़ी", "खड़े", "खण्ड", "खंड", "खनिज", "खजाना", "खेत", "खलिहान", // Physical / spatial
            "खामोश", "खाता", "खाते", "खाना", "खाया", "खिलाना", "खोना", "खोया", "खोजबीन", "खूबी", "खराबी" // Verbs / nouns
        ) // End khaWords
        Collections.addAll(set, *khaWords) // Add 'ख' words
//
        // Frequent 'घ' words (Crucial for disambiguating 'घ' vs 'ध')
        val ghaWords = arrayOf( // Words with 'घ'
            "घर", "घरेलू", "घंटा", "घंटी", "घटना", "घटित", "घटाना", "घोषणा", "घोषित", "घूमना", "घमंड", "घास", // Common nouns / verbs
            "घाव", "घातक", "घोल", "घायल", "घनिष्ठ", "घबराना", "घबराहट", "घेरना", "घेरा", "घुटना", "घोड़ा" // Additional 'घ' words
        ) // End ghaWords
        Collections.addAll(set, *ghaWords) // Add 'घ' words
//
        // Frequent 'ध' words (Crucial for disambiguating 'ध' vs 'घ')
        val dhaWords = arrayOf( // Words with 'ध'
            "धरती", "धर्म", "धार्मिक", "धनुष", "धन", "धनी", "धन्यवाद", "ध्यान", "धारा", "धारण", "धूल", // Abstract / nouns
            "धुआं", "धोखा", "धोना", "धीमा", "धीरे", "धैर्य", "धड़कन", "धंधा", "धरोहर", "ध्वनि", "ध्रुव" // Additional 'ध' words
        ) // End dhaWords
        Collections.addAll(set, *dhaWords) // Add 'ध' words
//
        // Frequent 'व' words (Crucial for disambiguating 'व' vs 'ब')
        val vaWords = arrayOf( // Words with 'व'
            "विकास", "विभाग", "विद्यालय", "विशेष", "व्यवस्था", "व्यक्ति", "व्यक्तिगत", "वर्ष", "वार्षिक", // Abstract / academic
            "वर्तमान", "विचार", "विद्या", "विद्यार्थी", "विधि", "विधान", "विवरण", "विस्तार", "विषय", "विश्व", // Institutional
            "विश्वास", "व्यापार", "व्यावसायिक", "व्यवहार", "व्याख्या", "वाहन", "वायु", "वाणी", "वातावरण", // General nouns
            "वास्तविक", "वचन", "वजह", "वजन", "वर्ग", "वर्णन", "वरिष्ठ", "वकील", "वसंत", "वस्तु", "व्यापक" // Modifiers / nouns
        ) // End vaWords
        Collections.addAll(set, *vaWords) // Add 'व' words
//
        // Frequent 'भ' words (Crucial for disambiguating 'भ' vs 'म')
        val bhaWords = arrayOf( // Words with 'भ'
            "भारत", "भारतीय", "भाषा", "भाग", "भावना", "भाग्य", "भविष्य", "भूमि", "भूगोल", "भुगतान", "भेंट", // Geographic / economic
            "भेद", "भोजन", "भवन", "भलाई", "भरोसा", "भारी", "भर्ती", "भूल", "भौतिक", "भाई", "भिन्न", "भय" // General vocabulary
        ) // End bhaWords
        Collections.addAll(set, *bhaWords) // Add 'भ' words
//
        // Frequent 'श' words (Crucial for disambiguating 'श' vs '२ा' / '२')
        val shaWords = arrayOf( // Words with 'श'
            "शांति", "शब्द", "शिक्षा", "शिक्षक", "शासक", "शासन", "शाखा", "शर्त", "शुरुआत", "शुरू", "शरीर", // Common terms
            "शहर", "शाम", "शानदार", "शुद्ध", "शुल्क", "शून्य", "शक्ति", "शताब्दी", "शपथ", "श्रम", "श्रमिक", // Social / labor
            "श्रीमान", "श्रीमती", "श्री", "श्रोता", "श्रेष्ठ", "श्रद्धा", "श्रृंखला", "शुक्रवार", "शुभ", "शोषण" // Honorifics / titles
        ) // End shaWords
        Collections.addAll(set, *shaWords) // Add 'श' words
//
        // Frequent genuine 'रव' words and core nouns (to prevent false substitution with 'ख')
        val rawaWords = arrayOf( // Words containing genuine 'रव'
            "रवाना", "रविवार", "रवानगी", "रवैया", "रवा", "रवींद्र", "कार", "काम", "कारण" // Genuine 'रव' words and frequent stems
        ) // End rawaWords
        Collections.addAll(set, *rawaWords) // Add genuine 'रव' words
//
        // Common conjunct words (संयुक्ताक्षर)
        val conjunctWords = arrayOf( // Conjuncts and ligatures
            "क्षेत्र", "ज्ञान", "विज्ञान", "ज्ञाता", "त्रिकोण", "त्रिपाठी", "पत्र", "मित्र", "शत्रु", "छात्र", // Classic ligatures
            "छात्रा", "अध्यक्ष", "मुख्य", "संख्या", "प्रकार", "प्रकाश", "प्रक्रिया", "प्रयास", "प्रार्थना", "प्रश्न", // Prefixed 'प्र'
            "उत्तर", "मध्य", "सिद्ध", "बुद्धि", "प्रसिद्ध", "स्थान", "स्थिति", "स्थापित", "राष्ट्र", "राष्ट्रीय", // Staggered conjuncts
            "सृष्टि", "दृष्टि", "सच्चा", "अच्छा", "बच्चा", "उत्पन्न", "सम्पर्क", "संपर्क", "सम्मान", "महत्व", "तत्त्व" // Geminate consonants
        ) // End conjunctWords
        Collections.addAll(set, *conjunctWords) // Add conjunct words
//
        return Collections.unmodifiableSet(set) // Return immutable pre-indexed vocabulary set
    } // End buildLexicon function
} // End HindiLexicon object
