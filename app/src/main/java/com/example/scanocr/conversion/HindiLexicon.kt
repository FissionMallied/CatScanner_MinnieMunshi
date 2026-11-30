package com.example.scanocr.conversion // Declare package for layout, conversion, and Indic linguistic utilities
//
import java.util.Collections // Import Collections utility for unmodifiable set wrappers
//
// HindiLexicon provides an on-device, zero-dependency Devanagari (Hindi + Marathi) vocabulary
// for OCR arbitration, shirorekha-break rejoining, and visual-twin disambiguation:
// 1. Disambiguates visually confused Devanagari glyph twins (e.g. 'ख' vs 'रव', 'घ' vs 'ध', 'व' vs 'ब', 'भ' vs 'म').
// 2. Resolves broken shirorekha word splits where OCR fragments a single compound word into syllables.
// 3. Validates candidate words in O(1) time without external network or heavy disk assets.
// 4. Guards high-confidence tokens (>= 0.92) against unintended rewriting.
object HindiLexicon { // Singleton object holding verified Devanagari vocabulary and disambiguation rules
//
    private const val HIGH_CONFIDENCE_BYPASS = 0.92f // Skip speculative visual-twin rewrites on high-confidence lines
    private val WORDS: Set<String> = buildLexicon() // Pre-indexed hash set of canonical Hindi & Marathi words
//
    // Checks if a word exists in the curated Devanagari vocabulary.
    fun contains(word: String): Boolean { // Query lexicon membership
        val clean = word.trim() // Trim leading and trailing whitespace
        return WORDS.contains(clean) // Check O(1) existence in dictionary set
    } // End contains function
//
    // Exposes current lexicon size for diagnostics and unit tests.
    fun size(): Int = WORDS.size // Return total vocabulary count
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
    // Disambiguates common visual OCR character confusion pairs (backward-compatible default overload).
    fun disambiguateWord(candidate: String): String = disambiguateWord(candidate, confidence = 0.70f)
//
    // Disambiguates common visual OCR character confusion pairs with confidence gating:
    // - Skips speculative substitutions when line confidence >= 0.92f.
    // - Only modifies the word if the candidate itself is NOT in the lexicon, BUT the substitution IS.
    // - 'ख' vs 'रव' (e.g. 'रवबर' -> 'खबर', 'रवयाल' -> 'ख्याल', but preserves 'रवाना')
    // - 'घ' vs 'ध' (e.g. 'धंट' -> 'घंट', 'घर्म' -> 'धर्म', 'घनुष' -> 'धनुष')
    // - 'व' vs 'ब' (e.g. 'बिकास' -> 'विकास', 'बिद्यालय' -> 'विद्यालय', 'बिभाग' -> 'विभाग')
    // - 'भ' vs 'म' (e.g. 'मारत' -> 'भारत', 'मूमि' -> 'भूमि')
    // - 'श' vs '२ा' or '२' (e.g. '२ांति' -> 'शांति', '२ब्द' -> 'शब्द')
    fun disambiguateWord(candidate: String, confidence: Float): String { // Disambiguate visually confusable Devanagari glyphs
        if (confidence >= HIGH_CONFIDENCE_BYPASS) return candidate // Never second-guess very high-confidence recognitions
        val trimmed = candidate.trim() // Strip surrounding whitespace
        if (trimmed.length < 2 || !trimmed.any { isDevanagariChar(it) }) { // Fast exit for single chars or non-Indic tokens
            return candidate // Return unmodified
        } // End length check
//
        val core = trimmed.trim('।', '॥', ',', '.', '-', ':', ';', '(', ')', '/', '"', '\'') // Strip outer punctuation for lookup
        if (core.length < 2) return candidate // Skip pure punctuation
//
        // If the candidate word is already a known, valid Devanagari word, preserve it untouched!
        if (WORDS.contains(core)) { // Check if word is already valid
            return candidate // Do not modify genuine words
        } // End valid check
//
        // 1. Check 'रव' vs 'ख' (Most common Devanagari OCR confusion due to shirorekha disconnection)
        if (core.startsWith("रव")) { // Word begins with 'रव'
            val candidateKha = "ख" + core.substring(2) // Substitute leading 'रव' with 'ख'
            if (WORDS.contains(candidateKha)) { // Check if 'ख' substitution yields valid word
                return preserveCaseAndPunctuation(candidate, candidateKha) // Return corrected word
            } // End candidateKha check
            val candidateKhya = "ख" + core.substring(2).replaceFirst("या", "्या") // Substitute 'रवया' with 'ख्या'
            if (WORDS.contains(candidateKhya)) { // Check conjunct form
                return preserveCaseAndPunctuation(candidate, candidateKhya) // Return corrected conjunct word
            } // End candidateKhya check
        } // End 'रव' prefix check
//
        if (core.contains("रव")) { // Internal 'रव'
            val candidateKha = core.replace("रव", "ख") // Substitute internal 'रव' with 'ख'
            if (WORDS.contains(candidateKha)) { // Check if substitution is valid
                return preserveCaseAndPunctuation(candidate, candidateKha) // Return corrected word
            } // End internal candidateKha check
        } // End internal 'रव' check
//
        // 2. Check 'घ' vs 'ध'
        if (core.startsWith("ध")) { // Word begins with 'ध'
            val candidateGha = "घ" + core.substring(1) // Substitute 'घ'
            if (WORDS.contains(candidateGha)) { // Check if 'घ' word is valid
                return preserveCaseAndPunctuation(candidate, candidateGha) // Return corrected word
            } // End candidateGha check
        } else if (core.startsWith("घ")) { // Word begins with 'घ'
            val candidateDha = "ध" + core.substring(1) // Substitute 'ध'
            if (WORDS.contains(candidateDha)) { // Check if 'ध' word is valid
                return preserveCaseAndPunctuation(candidate, candidateDha) // Return corrected word
            } // End candidateDha check
        } // End 'घ' vs 'ध' check
//
        // 3. Check 'ब' vs 'व' (Common phonetic/visual confusion)
        if (core.startsWith("ब")) { // Word begins with 'ब'
            val candidateVa = "व" + core.substring(1) // Substitute 'व'
            if (WORDS.contains(candidateVa)) { // Check if 'व' word is valid
                return preserveCaseAndPunctuation(candidate, candidateVa) // Return corrected word
            } // End candidateVa check
        } // End 'ब' vs 'व' check
//
        // 4. Check 'म' vs 'भ'
        if (core.startsWith("म")) { // Word begins with 'म'
            val candidateBha = "भ" + core.substring(1) // Substitute 'भ'
            if (WORDS.contains(candidateBha)) { // Check if 'भ' word is valid
                return preserveCaseAndPunctuation(candidate, candidateBha) // Return corrected word
            } // End candidateBha check
        } // End 'म' vs 'भ' check
//
        // 5. Check numeral '२' / '२ा' substituted for 'श'
        if (core.startsWith("२ा")) { // '२ा' substituted for 'श'
            val candidateSha = "श" + core.substring(2) // Replace '२ा' with 'श'
            if (WORDS.contains(candidateSha)) { // Check valid word
                return preserveCaseAndPunctuation(candidate, candidateSha) // Return corrected word
            } // End candidateSha check
        } else if (core.startsWith("२")) { // '२' substituted for 'श'
            val candidateSha = "श" + core.substring(1) // Replace '२' with 'श'
            if (WORDS.contains(candidateSha)) { // Check valid word
                return preserveCaseAndPunctuation(candidate, candidateSha) // Return corrected word
            } // End candidateSha check
        } // End '२' check
//
        return candidate // Return unchanged if no substitution yielded a verified lexicon word
    } // End disambiguateWord function
//
    // Checks if two consecutive tokens represent a broken shirorekha word split.
    // If concatenating word1 and word2 forms a verified Devanagari lexicon entry, returns the merged word.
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
            return w1 + w2 // Return directly merged token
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
    // Builds and returns the expanded in-memory set of Hindi and Marathi Devanagari words and stems.
    private fun buildLexicon(): Set<String> { // Initialize curated Hindi + Marathi lexicon set
        val set = HashSet<String>(1400) // Allocate hash set with generous load-factor head-room
//
        // Core Hindi pronouns, postpositions, and auxiliary verbs
        val coreGrammar = arrayOf(
            "यह", "वह", "ये", "वे", "इस", "उस", "इन", "उन", "का", "की", "के", "को", "से", "में", "पर", "तक",
            "लिए", "द्वारा", "साथ", "पास", "ने", "ही", "भी", "तो", "था", "थी", "थे", "है", "हैं", "हो", "हूँ",
            "होता", "होती", "होते", "हुआ", "हुई", "हुए", "किया", "किए", "कीजिए", "करना", "करते", "करता", "करती",
            "कराना", "कराया", "चाहता", "चाहती", "चाहते", "होगी", "होगा", "होंगे", "जायेगा", "जायेगी", "जाएगा", "जाएगी",
            "और", "तथा", "एवं", "या", "अथवा", "किन्तु", "परन्तु", "लेकिन", "मगर", "क्योंकि", "इसलिए", "यदि", "अतः",
            "जब", "तब", "कब", "कहाँ", "यहाँ", "वहाँ", "जहाँ", "कैसे", "ऐसे", "वैसे", "जैसे", "कौन", "क्या", "कुछ",
            "नहीं", "नही", "सभी", "उक्त", "पूर्व", "बाद", "अन्दर", "अंदर", "बाहर", "ऊपर", "नीचे", "अनुसार", "हेतु",
            "रहा", "रही", "रहे", "चला", "चली", "चले", "जाकर", "देकर", "लेकर", "करने", "होने", "जाने", "मिलने", "रखने",
            "अपना", "अपनी", "अपने", "उसका", "उसकी", "उसके", "इसका", "इसकी", "इसके", "जिनका", "जिसका", "जिसकी", "जिसके"
        )
        Collections.addAll(set, *coreGrammar)
//
        // Administrative, judicial, revenue, legal, and official Indian document terms
        val adminTerms = arrayOf(
            "भारत", "सरकार", "मंत्रालय", "विभाग", "विभागीय", "कार्यालय", "अधिनियम", "अनुभाग", "योजना", "आदेश", "सूचना",
            "प्रमाणपत्र", "प्रमाणित", "दिनांक", "संख्या", "विवरण", "नाम", "पता", "हस्ताक्षर", "आवेदन", "आवेदक", "आवेदनपत्र",
            "सेवा", "सत्यापन", "विषय", "महोदय", "मान्यवर", "अधिकारी", "अधिशासी", "जिलाधिकारी", "अपर", "सचिव", "निदेशक",
            "आयोग", "परिषद", "संस्थान", "विश्वविद्यालय", "महाविद्यालय", "विद्यालय", "पुस्तकालय", "पुस्तक", "शिक्षा", "स्वास्थ्य",
            "विकास", "कार्य", "प्रगति", "रिपोर्ट", "अखिल", "आयुर्विज्ञान", "प्रतिवेदन", "नियम", "शर्तें", "मूल्य", "राशि",
            "धनराशि", "रुपये", "रुपया", "खाता", "बैंक", "शाखा", "पंजीकरण", "क्रमांक", "पंजीकृत", "मुख्यालय", "संसद",
            "विधानसभा", "न्यायालय", "उच्चतम", "उच्च", "माननीय", "समक्ष", "इलाहाबाद", "जिला", "तहसील", "तहसीलदार", "ग्राम",
            "पंचायत", "नगर", "नगरपालिका", "निगम", "राज्य", "केंद्रीय", "राष्ट्रीय", "अंतरराष्ट्रीय", "प्रशासन", "प्रशासनिक",
            "अनुक्रमणिका", "अन्तर्गत", "अंतर्गत", "प्रतिशपथ", "शपथपत्र", "व्यवहार", "प्रकीर्ण", "याचिका", "याची", "बनाम",
            "प्रतिपक्षी", "प्रतिपक्षीगण", "अधिवक्ता", "स्थायी", "शासनादेश", "संलग्नक", "संलग्न", "सर्किल", "रेट", "लाइसेंस",
            "चालान", "कर्मचारी", "निरीक्षण", "स्थल", "नजूल", "खसरा", "गाटा", "आंशिक", "वर्गफुट", "वर्गमीटर", "मीटर", "फीट",
            "कब्जा", "किरायेदार", "किराया", "चौहद्दी", "निम्नवत", "अस्पताल", "दक्षिण", "पश्चिम", "पूरब", "नक्शा", "नजरी",
            "प्रार्थी", "निवेदन", "प्रतिशत", "अनुमन्य", "पट्टाधारक", "पट्टा", "उत्तराधिकारी", "विधिक", "समायोजित", "आवंटन",
            "आवासीय", "अनावासीय", "व्यावसायिक", "अनुरोध", "स्वीकार", "स्वीकृति", "निर्गत", "कृपा", "मूलप्रति", "प्रतिलिपि",
            "निवासी", "मोहल्ला", "मुहल्ला", "सन्दर्भ", "संदर्भ", "आपत्ति", "सूचनार्थ", "आख्या", "प्रेषित", "फ्रीहोल्ड",
            "दुकानदार", "दुकान", "सड़क", "रोड", "किरोसीन", "तेल", "बेचने", "थोक", "खतौनी", "बैनामा", "राजस्व", "वित्त",
            "नोटिस", "डिमांड", "किश्त", "किश्तों", "ब्याज", "छूट", "सीमा", "आकलित", "प्राविधान", "प्रस्तर", "अवैध",
            "विनियमित", "अतिक्रमण", "अनुमोदन", "अनुमोदनोपरान्त", "लेखपाल", "पटवारी", "मुकदमा", "निर्णय", "अपील", "स्थगन",
            "अंतरिम", "कार्यवाही", "कार्रवाई", "जाँच", "जांच", "पत्रांक", "संशोधित", "निर्धारित", "उपलब्ध", "संबंधित",
            "सम्बन्ध", "संबंध", "अतिरिक्त", "प्रस्ताव", "प्रमाण", "फर्रुखाबाद", "फतेहगढ़", "उत्तरप्रदेश", "लखनऊ", "दिल्ली",
            "वार्षिक", "मासिक", "छमाही", "त्रैमासिक", "दैनिक", "पत्र", "प्रपत्र", "अभिलेख", "नियमावली", "अधिसूचना"
        )
        Collections.addAll(set, *adminTerms)
//
        // Core Marathi Devanagari vocabulary (grammar, municipal, revenue & judicial terms)
        val marathiTerms = arrayOf(
            "आहे", "आहेत", "नाही", "नाहीत", "होता", "होती", "होते", "होत्या", "केले", "केला", "केली", "केल्या",
            "करणे", "करण्यात", "करता", "करीत", "करून", "झाले", "झाला", "झाली", "असून", "असलेल्या", "असलेले",
            "माझी", "माझा", "माझे", "तुमची", "तुमचा", "तुमचे", "आमची", "आमचा", "आमचे", "त्यांची", "त्यांचा", "त्यांचे",
            "यांची", "यांचा", "यांचे", "त्यामुळे", "यामुळे", "म्हणून", "परंतु", "आणि", "किंवा", "अथवा", "तसेच",
            "मध्ये", "पासून", "पर्यंत", "करिता", "साठी", "बद्दल", "सोबत", "द्वारे", "नुसार", "प्रमाणे", "खालील", "वरील",
            "मराठी", "मायबोळी", "महाराष्ट्र", "शासन", "अर्ज", "अर्जदार", "विनंती", "तालुका", "जिल्हा", "जिल्हाधिकारी",
            "ग्रामपंचायत", "महानगरपालिका", "नगरपरिषद", "तलाठी", "कागदपत्रे", "सही", "नाव", "रक्कम", "वापर",
            "जागा", "जमीन", "मिळकत", "सातबारा", "उतारा", "नोंदणी", "सुनावणी", "दाखला", "तक्रार", "माहिती", "अहवाल"
        )
        Collections.addAll(set, *marathiTerms)
//
        // Frequent 'ख' words (Crucial for disambiguating 'रव' vs 'ख')
        val khaWords = arrayOf(
            "खबर", "खत", "खतरा", "खर्च", "खाद्य", "खाली", "खास", "खुश", "खुलना", "खुला", "खेती", "खेल",
            "खोदना", "खोज", "खुराक", "खूब", "खूबसूरत", "ख्याल", "खराब", "खरीद", "खरीदना", "खत्म", "खिलाड़ी",
            "खिलौना", "खिड़की", "खड़ा", "खड़ी", "खड़े", "खण्ड", "खंड", "खनिज", "खजाना", "खेत", "खलिहान",
            "खामोश", "खाता", "खाते", "खाना", "खाया", "खिलाना", "खोना", "खोया", "खोजबीन", "खूबी", "खराबी"
        )
        Collections.addAll(set, *khaWords)
//
        // Frequent 'घ' words (Crucial for disambiguating 'घ' vs 'ध')
        val ghaWords = arrayOf(
            "घर", "घरेलू", "घंटा", "घंटी", "घटना", "घटित", "घटाना", "घोषणा", "घोषित", "घूमना", "घमंड", "घास",
            "घाव", "घातक", "घोल", "घायल", "घनिष्ठ", "घबराना", "घबराहट", "घेरना", "घेरा", "घुटना", "घोड़ा"
        )
        Collections.addAll(set, *ghaWords)
//
        // Frequent 'ध' words (Crucial for disambiguating 'ध' vs 'घ')
        val dhaWords = arrayOf(
            "धरती", "धर्म", "धार्मिक", "धनुष", "धन", "धनी", "धन्यवाद", "ध्यान", "धारा", "धारण", "धूल",
            "धुआं", "धोखा", "धोना", "धीमा", "धीरे", "धैर्य", "धड़कन", "धंधा", "धरोहर", "ध्वनि", "ध्रुव"
        )
        Collections.addAll(set, *dhaWords)
//
        // Frequent 'व' words (Crucial for disambiguating 'व' vs 'ब')
        val vaWords = arrayOf(
            "विकास", "विभाग", "विद्यालय", "विशेष", "व्यवस्था", "व्यक्ति", "व्यक्तिगत", "वर्ष", "वार्षिक",
            "वर्तमान", "विचार", "विद्या", "विद्यार्थी", "विधि", "विधान", "विवरण", "विस्तार", "विषय", "विश्व",
            "विश्वास", "व्यापार", "व्यावसायिक", "व्यवहार", "व्याख्या", "वाहन", "वायु", "वाणी", "वातावरण",
            "वास्तविक", "वचन", "वजह", "वजन", "वर्ग", "वर्णन", "वरिष्ठ", "वकील", "वसंत", "वस्तु", "व्यापक"
        )
        Collections.addAll(set, *vaWords)
//
        // Frequent 'भ' words (Crucial for disambiguating 'भ' vs 'म')
        val bhaWords = arrayOf(
            "भारत", "भारतीय", "भाषा", "भाग", "भावना", "भाग्य", "भविष्य", "भूमि", "भूगोल", "भुगतान", "भेंट",
            "भेद", "भोजन", "भवन", "भलाई", "भरोसा", "भारी", "भर्ती", "भूल", "भौतिक", "भाई", "भिन्न", "भय"
        )
        Collections.addAll(set, *bhaWords)
//
        // Frequent 'श' words (Crucial for disambiguating 'श' vs '२ा' / '२')
        val shaWords = arrayOf(
            "शांति", "शब्द", "शिक्षा", "शिक्षक", "शासक", "शासन", "शाखा", "शर्त", "शुरुआत", "शुरू", "शरीर",
            "शहर", "शाम", "शानदार", "शुद्ध", "शुल्क", "शून्य", "शक्ति", "शताब्दी", "शपथ", "श्रम", "श्रमिक",
            "श्रीमान", "श्रीमती", "श्री", "श्रोता", "श्रेष्ठ", "श्रद्धा", "श्रृंखला", "शुक्रवार", "शुभ", "शोषण"
        )
        Collections.addAll(set, *shaWords)
//
        // Frequent genuine 'रव' words and core nouns (to prevent false substitution with 'ख')
        val rawaWords = arrayOf(
            "रवाना", "रविवार", "रवानगी", "रवैया", "रवा", "रवींद्र", "कार", "काम", "कारण"
        )
        Collections.addAll(set, *rawaWords)
//
        // Common conjunct words (संयुक्ताक्षर)
        val conjunctWords = arrayOf(
            "क्षेत्र", "क्षेत्रफल", "ज्ञान", "विज्ञान", "ज्ञाता", "त्रिकोण", "त्रिपाठी", "पत्र", "मित्र", "शत्रु", "छात्र",
            "छात्रा", "अध्यक्ष", "मुख्य", "संख्या", "प्रकार", "प्रकाश", "प्रक्रिया", "प्रयास", "प्रार्थना", "प्रश्न",
            "उत्तर", "मध्य", "सिद्ध", "बुद्धि", "प्रसिद्ध", "स्थान", "स्थिति", "स्थापित", "राष्ट्र", "राष्ट्रीय",
            "सृष्टि", "दृष्टि", "सच्चा", "अच्छा", "बच्चा", "उत्पन्न", "सम्पर्क", "संपर्क", "सम्मान", "महत्व", "तत्त्व"
        )
        Collections.addAll(set, *conjunctWords)
//
        return Collections.unmodifiableSet(set) // Return immutable pre-indexed vocabulary set
    } // End buildLexicon function
} // End HindiLexicon object
