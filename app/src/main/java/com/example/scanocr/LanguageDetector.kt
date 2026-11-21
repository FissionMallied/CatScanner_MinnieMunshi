package com.example.scanocr // Declare the root package namespace for the ScanOCR application

import com.google.mlkit.nl.languageid.LanguageIdentification // Import ML Kit entry point for on-device neural language identification
import kotlinx.coroutines.Dispatchers // Import coroutine dispatchers for background CPU thread execution
import kotlinx.coroutines.suspendCancellableCoroutine // Import coroutine bridge to wrap callback-based ML Kit Tasks safely
import kotlinx.coroutines.withContext // Import context switcher to offload detection work off the main UI thread
import kotlin.coroutines.resume // Import continuation resume extension to deliver async callback results

/**
 * Enumeration of all languages supported and detectable by the document scanner.
 * Includes English, Hindi, Marathi, Gujarati, Bangla, Kannada, Tamil, Telugu, and Auto-Detect fallback.
 */
enum class DetectedLanguage( // Declare enum representing a detected or user-selected document language
    val code: String, // Store the standard ISO 639-1 / BCP-47 language code string
    val displayName: String, // Store the English human-readable name of the language
    val nativeName: String // Store the native script endonym for localized UI display
) { // Open the DetectedLanguage enum body
    MARATHI("mr", "Marathi", "मराठी"), // Define Marathi language entry with ISO code mr and Devanagari native label
    GUJARATI("gu", "Gujarati", "ગુજરાતી"), // Define Gujarati language entry with ISO code gu and Gujarati native label
    BANGLA("bn", "Bangla", "বাংলা"), // Define Bangla language entry with ISO code bn and Bengali native label
    KANNADA("kn", "Kannada", "ಕನ್ನಡ"), // Define Kannada language entry with ISO code kn and Kannada native label
    TAMIL("ta", "Tamil", "தமிழ்"), // Define Tamil language entry with ISO code ta and Tamil native label
    TELUGU("te", "Telugu", "తెలుగు"), // Define Telugu language entry with ISO code te and Telugu native label
    HINDI("hi", "Hindi", "हिन्दी"), // Define Hindi language entry with ISO code hi and Devanagari native label
    ENGLISH("en", "English", "English"), // Define English language entry with ISO code en and Latin native label
    UNKNOWN("und", "Auto-Detect", "Auto-Detect"); // Define undetermined fallback entry used when language is auto-detected or unknown

    val displayLabel: String // Declare computed property formatting the language name for UI badges and menus
        get() = if (this == UNKNOWN) displayName else "$displayName ($nativeName)" // Return plain Auto-Detect for UNKNOWN or combined English and native name otherwise

    companion object { // Declare companion object holding static lookup utilities for DetectedLanguage
        fun fromCode(code: String?): DetectedLanguage { // Resolve a DetectedLanguage enum constant from a nullable BCP-47 code string
            return entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: UNKNOWN // Match code case-insensitively against enum entries or fall back to UNKNOWN
        } // Close the fromCode lookup function

        fun getSupportedOcrLanguages(): List<DetectedLanguage> { // Return full ordered list of all supported document languages
            return listOf( // Enumerate supported languages in priority order
                ENGLISH, // English Latin script
                HINDI, // Hindi Devanagari script
                MARATHI, // Marathi Devanagari script
                GUJARATI, // Gujarati script
                BANGLA, // Bangla Eastern Nagari script
                KANNADA, // Kannada script
                TAMIL, // Tamil Dravidian script
                TELUGU, // Telugu Dravidian script
                UNKNOWN // Auto-Detect fallback entry
            ) // End of supported languages list
        } // Close getSupportedOcrLanguages function
    } // Close the DetectedLanguage companion object
} // Close the DetectedLanguage enum class

/**
 * LanguageDetector identifies document language across English, Hindi, Marathi,
 * Gujarati, Bangla, Kannada, Tamil, and Telugu using fast single-pass integer
 * Unicode codepoint ranges, extensive lexical/morphological markers, and a cached
 * Google ML Kit LanguageIdentifier singleton.
 */
object LanguageDetector { // Declare thread-safe singleton object providing synchronous and asynchronous language detection

    private val WORD_SPLIT_REGEX = Regex("[\\s,;:.?!।॥]+") // Pre-compile regex splitting text on whitespace, ASCII punctuation, and Indic dandas once at initialization

    private val mlKitIdentifier by lazy { // Lazily initialize and cache a single shared ML Kit LanguageIdentifier client across calls
        LanguageIdentification.getClient() // Create the underlying on-device ML Kit language identification client instance once
    } // Close lazy initializer block for mlKitIdentifier singleton

    private val MARATHI_MARKERS = setOf( // Define immutable hash set of high-frequency Marathi function words, pronouns, and verb markers
        "आहे", "नाही", "आणि", "च्या", "चे", "ची", "होते", "केले", "करा", "मध्ये", // Include Marathi copulas, negation, conjunction, genitive markers, and locative postposition
        "वर", "सर्व", "या", "त्या", "झाले", "गेले", "घेऊन", "दिला", "दिली", "म्हणून", // Include Marathi demonstratives, past participles, and causal conjunctions
        "कारण", "तसेच", "आहेत", "असेल", "नसेल", "काम", "पुढील", "केली", "केला", // Include Marathi plural/future auxiliaries and common document vocabulary
        "आम्ही", "तुम्ही", "काय", "कसा", "कसे", "किती", "कधी", "कुठे", "कोण", "मला", // Include Marathi personal and interrogative pronouns
        "तुला", "त्याला", "तिला", "आम्हाला", "तुम्हाला", "त्यांना", "येथे", "तेथे", // Include Marathi oblique pronoun forms and spatial adverbs
        "जवळ", "नंतर", "आधी", "आता", "तेव्हा", "जेव्हा", "जर", "तर", "फक्त", "केवळ", // Include Marathi temporal adverbs, conditionals, and restrictives
        "सुद्धा", "देखील", "खूप", "फार", "थोडे", "जास्त", "माझी", "माझे", "माझा", "आपण" // Include Marathi intensifiers, possessives, and honorific pronouns
    ) // Close MARATHI_MARKERS set literal

    private val MARATHI_SUFFIXES = listOf( // Define list of distinctive Marathi inflectional case and postpositional suffixes
        "च्या", "तील", "हून", "मुळे", "साठी", "कडे", "प्रमाणे", "विषयी", "वरून", "कडून" // Suffixes frequently attached to nouns in Marathi
    ) // Close MARATHI_SUFFIXES list

    private val HINDI_MARKERS = setOf( // Define immutable hash set of high-frequency Hindi function words, auxiliaries, and postpositions
        "है", "हैं", "नहीं", "और", "के", "की", "का", "में", "से", "पर", "को", // Include Hindi present copulas, negation, conjunction, and core case postpositions
        "था", "थे", "थी", "किया", "होगा", "लेकिन", "किन्तु", "क्योंकि", "इस", "उस", // Include Hindi past/future auxiliaries, adversative conjunctions, and demonstratives
        "होता", "होती", "रहा", "रही", "रहे", "द्वारा", "हम", "आप", "क्या", "कब", // Include Hindi aspect markers, personal pronouns, and interrogatives
        "कहाँ", "कैसे", "क्यों", "मुझे", "तुझे", "उसे", "उन्हें", "यहाँ", "वहाँ" // Include Hindi oblique pronouns and spatial adverbs
    ) // Close HINDI_MARKERS set literal

    /**
     * Fast synchronous language detection using 1-cycle integer Unicode codepoint range checks
     * and Devanagari lexical disambiguation across all 8 target languages.
     */
    fun detectFromScriptAndText(text: String): DetectedLanguage { // Analyze raw text synchronously to classify script and language
        if (text.isBlank()) return DetectedLanguage.UNKNOWN // Return UNKNOWN immediately when input string is empty or whitespace-only

        var gujaratiCount = 0 // Initialize counter for characters in the Gujarati Unicode block (0x0A80..0x0AFF)
        var bengaliCount = 0 // Initialize counter for characters in the Bengali/Bangla Unicode block (0x0980..0x09FF)
        var kannadaCount = 0 // Initialize counter for characters in the Kannada Unicode block (0x0C80..0x0CFF)
        var tamilCount = 0 // Initialize counter for characters in the Tamil Unicode block (0x0B80..0x0BFF)
        var teluguCount = 0 // Initialize counter for characters in the Telugu Unicode block (0x0C00..0x0C7F)
        var devanagariCount = 0 // Initialize counter for characters in the Devanagari and Devanagari Extended blocks
        var latinCount = 0 // Initialize counter for ASCII Latin alphabetic characters
        var hasMarathiL = false // Track presence of retroflex lateral approximant ळ (U+0933) distinctive to Marathi vs Hindi

        for (i in 0 until text.length) { // Iterate by index over every UTF-16 code unit in the input text without iterator allocation
            val code = text[i].code // Extract integer Unicode codepoint value of the current character in one CPU operation
            when { // Dispatch character classification using fast integer range comparisons
                code in 0x0900..0x097F || code in 0xA8E0..0xA8FF -> { // Match standard Devanagari (0900..097F) or Devanagari Extended (A8E0..A8FF)
                    devanagariCount++ // Increment Devanagari character counter
                    if (code == 0x0933) { // Check whether codepoint is Marathi retroflex letter ळ (U+0933)
                        hasMarathiL = true // Record definitive orthographic evidence of Marathi script usage
                    } // Close Marathi retroflex character check
                } // Close Devanagari range branch
                code in 0x0980..0x09FF -> bengaliCount++ // Match Bengali/Bangla Unicode block (0980..09FF) and increment counter
                code in 0x0A80..0x0AFF -> gujaratiCount++ // Match Gujarati Unicode block (0A80..0AFF) and increment counter
                code in 0x0B80..0x0BFF -> tamilCount++ // Match Tamil Unicode block (0B80..0BFF) and increment counter
                code in 0x0C00..0x0C7F -> teluguCount++ // Match Telugu Unicode block (0C00..0C7F) and increment counter
                code in 0x0C80..0x0CFF -> kannadaCount++ // Match Kannada Unicode block (0C80..0CFF) and increment counter
                code in 0x0041..0x005A || code in 0x0061..0x007A -> latinCount++ // Match uppercase (A-Z) or lowercase (a-z) ASCII Latin letters
            } // Close codepoint range classification when block
        } // Close character scanning loop

        // Determine dominant script proportionally using maximum character count across all 7 script families
        val maxIndic = maxOf(gujaratiCount, bengaliCount, kannadaCount, tamilCount, teluguCount, devanagariCount) // Find highest Indic script count

        if (maxIndic > 0 && maxIndic >= latinCount * 0.35f) { // Indic script is present and dominant over incidental Latin noise
            when (maxIndic) { // Branch on whichever Indic script had the highest frequency
                tamilCount -> if (tamilCount > 0) return DetectedLanguage.TAMIL // Return Tamil when Tamil script has highest count
                teluguCount -> if (teluguCount > 0) return DetectedLanguage.TELUGU // Return Telugu when Telugu script has highest count
                kannadaCount -> if (kannadaCount > 0) return DetectedLanguage.KANNADA // Return Kannada when Kannada script has highest count
                gujaratiCount -> if (gujaratiCount > 0) return DetectedLanguage.GUJARATI // Return Gujarati when Gujarati script has highest count
                bengaliCount -> if (bengaliCount > 0) return DetectedLanguage.BANGLA // Return Bangla when Bengali script has highest count
                devanagariCount -> { // Devanagari script is dominant; disambiguate Marathi vs Hindi
                    if (hasMarathiL) return DetectedLanguage.MARATHI // Immediately return Marathi when distinctive letter ळ (U+0933) appears

                    val words = WORD_SPLIT_REGEX.split(text) // Tokenize text using the pre-compiled static regex without recompiling pattern
                    var marathiScore = 0 // Initialize lexical hit score for Marathi marker words and suffixes
                    var hindiScore = 0 // Initialize lexical hit score for Hindi marker words

                    for (w in words) { // Iterate through each split word token directly without allocating a filtered list
                        if (w.isNotEmpty()) { // Skip empty boundary tokens generated by leading or trailing delimiters
                            if (MARATHI_MARKERS.contains(w)) marathiScore += 2 // Give double weight to full Marathi marker word matches
                            if (HINDI_MARKERS.contains(w)) hindiScore += 2 // Give double weight to full Hindi marker word matches
                            for (sfx in MARATHI_SUFFIXES) { // Check for distinctive Marathi inflectional suffixes
                                if (w.length > sfx.length && w.endsWith(sfx)) { // Match Marathi suffix on longer word
                                    marathiScore++ // Increment Marathi score for morphological suffix match
                                    break // Stop checking suffixes for this word
                                } // Close suffix match check
                            } // Close suffix loop
                        } // Close non-empty token guard
                    } // Close lexical scoring loop

                    return when { // Choose between Marathi and Hindi based on accumulated marker scores
                        marathiScore > hindiScore -> DetectedLanguage.MARATHI // Return Marathi when Marathi evidence outnumbers Hindi
                        hindiScore > marathiScore -> DetectedLanguage.HINDI // Return Hindi when Hindi evidence outnumbers Marathi
                        else -> DetectedLanguage.HINDI // Default ambiguous Devanagari text to Hindi
                    } // Close Devanagari disambiguation when expression
                } // Close Devanagari branch
            } // Close maxIndic when block
        } // Close Indic dominance branch

        if (latinCount > 0) { // Check if any Latin alphabetic characters were observed when no Indic script dominated
            return DetectedLanguage.ENGLISH // Classify Latin-script document text as English
        } // Close Latin fallback check

        return DetectedLanguage.UNKNOWN // Return UNKNOWN when text contains only digits, symbols, or unrecognized scripts
    } // Close detectFromScriptAndText function

    /**
     * Asynchronous language detection combining fast Unicode script evidence with
     * the cached Google ML Kit LanguageIdentifier client for high accuracy across all 8 languages.
     */
    suspend fun detectLanguage(text: String): DetectedLanguage = withContext(Dispatchers.Default) { // Run detection on Default CPU thread pool
        if (text.isBlank()) return@withContext DetectedLanguage.UNKNOWN // Short-circuit immediately with UNKNOWN for empty or blank text

        val scriptResult = detectFromScriptAndText(text) // Perform fast synchronous Unicode script and lexical check first
        if (scriptResult == DetectedLanguage.GUJARATI || // Short-circuit when script unambiguously identifies Gujarati
            scriptResult == DetectedLanguage.BANGLA || // Short-circuit when script unambiguously identifies Bangla
            scriptResult == DetectedLanguage.KANNADA || // Short-circuit when script unambiguously identifies Kannada
            scriptResult == DetectedLanguage.TAMIL || // Short-circuit when script unambiguously identifies Tamil
            scriptResult == DetectedLanguage.TELUGU || // Short-circuit when script unambiguously identifies Telugu
            (scriptResult == DetectedLanguage.MARATHI && text.contains('\u0933')) // Short-circuit when Marathi letter ळ confirms Marathi
        ) { // Open unambiguous script early-return block
            return@withContext scriptResult // Return definitive script-based language without invoking ML Kit neural inference
        } // Close unambiguous script early-return block

        val mlKitCode = suspendCancellableCoroutine<String?> { cont -> // Suspend coroutine while querying cached ML Kit LanguageIdentifier
            try { // Guard ML Kit invocation against runtime or initialization exceptions
                mlKitIdentifier.identifyLanguage(text) // Request asynchronous BCP-47 language identification on the shared singleton client
                    .addOnSuccessListener { code -> // Handle successful language tag completion from ML Kit
                        if (cont.isActive) cont.resume(code) // Resume active coroutine continuation with the returned BCP-47 code
                    } // Close ML Kit success callback lambda
                    .addOnFailureListener { // Handle ML Kit failure callback cleanly without crashing
                        if (cont.isActive) cont.resume(null) // Resume active coroutine continuation with null to trigger heuristic fallback
                    } // Close ML Kit failure callback lambda
            } catch (e: Exception) { // Catch any synchronous exception thrown when starting ML Kit identification
                if (cont.isActive) cont.resume(null) // Resume active coroutine continuation with null so fallback logic proceeds
            } // Close try-catch block inside coroutine bridge
        } // Close suspendCancellableCoroutine block

        when (mlKitCode) { // Map recognized ML Kit BCP-47 language tag to our DetectedLanguage enum
            "mr" -> return@withContext DetectedLanguage.MARATHI // Return MARATHI when ML Kit identifies language code mr
            "gu" -> return@withContext DetectedLanguage.GUJARATI // Return GUJARATI when ML Kit identifies language code gu
            "bn" -> return@withContext DetectedLanguage.BANGLA // Return BANGLA when ML Kit identifies language code bn
            "kn" -> return@withContext DetectedLanguage.KANNADA // Return KANNADA when ML Kit identifies language code kn
            "ta" -> return@withContext DetectedLanguage.TAMIL // Return TAMIL when ML Kit identifies language code ta
            "te" -> return@withContext DetectedLanguage.TELUGU // Return TELUGU when ML Kit identifies language code te
            "hi" -> return@withContext DetectedLanguage.HINDI // Return HINDI when ML Kit identifies language code hi
            "en" -> return@withContext DetectedLanguage.ENGLISH // Return ENGLISH when ML Kit identifies language code en
        } // Close mlKitCode mapping when block

        if (scriptResult != DetectedLanguage.UNKNOWN) { // Check if our synchronous script/lexical analyzer produced a concrete match
            return@withContext scriptResult // Fall back to the script and lexical analysis result when ML Kit returns und or another tag
        } // Close scriptResult fallback check

        for (i in 0 until text.length) { // Scan characters to check whether any ASCII Latin letters exist as final fallback
            val code = text[i].code // Read integer codepoint of character at current index
            if (code in 0x0041..0x005A || code in 0x0061..0x007A) { // Check if codepoint lies in A-Z or a-z Latin range
                return@withContext DetectedLanguage.ENGLISH // Return ENGLISH as final fallback when Latin letters are present
            } // Close Latin codepoint check
        } // Close final Latin character scan loop

        DetectedLanguage.UNKNOWN // Return UNKNOWN when neither ML Kit nor script heuristics found recognizable language text
    } // Close detectLanguage suspending function
} // Close LanguageDetector singleton object
