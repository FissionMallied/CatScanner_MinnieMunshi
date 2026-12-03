package com.example.scanocr // Define root package for multi-lingual document translation services

import android.content.Context // Import Android Context for cache directory access and MediaScanner indexing
import android.graphics.Bitmap // Import Bitmap for rendering lightweight 1x PDF inspection pages and 2x translation pages
import android.graphics.Canvas // Import Canvas to pre-fill solid white backgrounds on rendered PDF page bitmaps
import android.graphics.Color // Import Color.WHITE constant for high-contrast PDF page rasterization
import android.graphics.pdf.PdfRenderer // Import Android native PdfRenderer to rasterize PDF pages into bitmaps
import android.media.MediaScannerConnection // Import MediaScannerConnection to index newly generated translated DOCX files
import android.os.ParcelFileDescriptor // Import ParcelFileDescriptor for read-only native PDF file access
import com.example.scanocr.conversion.DocxRunTranslator // Non-destructive run-aware DOCX translator preserving drawings, breaks, tabs, and styles
import com.example.scanocr.data.OcrBlockData // Import OcrBlockData representing spatial paragraph layout blocks
import com.example.scanocr.data.OcrLineData // Import OcrLineData representing individual translated text lines
import com.example.scanocr.data.ScannedPageData // Import ScannedPageData representing translated pages returned for visual review
import com.example.scanocr.ocr.DocumentOcrCoordinator // Unified single-pass OCR + DocLayout-YOLO layout coordinator (translation remains 100% ML Kit!)
import com.example.scanocr.ocr.PdfRenderSizer // Crisp high-DPI PDF rasterization sizing for accurate Devanagari OCR
import com.example.scanocr.ocr.TranslationTextChunker // Sentence-aware ML Kit chunking & multi-page language voting
import com.google.mlkit.common.model.DownloadConditions // Import DownloadConditions to configure ML Kit translation model downloads
import com.google.mlkit.nl.translate.TranslateLanguage // Import TranslateLanguage constants for Marathi, Hindi, Tamil, and other language codes
import com.google.mlkit.nl.translate.Translation // Import ML Kit Translation entry point for creating Translator clients
import com.google.mlkit.nl.translate.Translator // Import ML Kit Translator client interface for executing neural text translation
import com.google.mlkit.nl.translate.TranslatorOptions // Import TranslatorOptions builder specifying source and target language codes
import com.itextpdf.kernel.pdf.PdfDocument // Import iText PdfDocument to read embedded OcrLanguage metadata without rendering bitmaps
import com.itextpdf.kernel.pdf.PdfReader // Import iText PdfReader to parse PDF document info dictionaries rapidly
import kotlinx.coroutines.CancellationException // Preserve user-initiated task cancellation cleanly
import kotlinx.coroutines.Dispatchers // Import Dispatchers to execute file I/O, OCR, and translation off the main thread
import kotlinx.coroutines.ensureActive // Check cancellation between pages and translation chunks
import kotlinx.coroutines.suspendCancellableCoroutine // Import suspendCancellableCoroutine to bridge ML Kit Task callbacks to coroutines
import kotlinx.coroutines.withContext // Import withContext to confine blocking operations safely to Dispatchers.IO
import org.apache.poi.xwpf.usermodel.XWPFDocument // Import XWPFDocument to read and rewrite structured Word .docx paragraphs and tables
import java.io.BufferedOutputStream // Import BufferedOutputStream to accelerate DOCX and JPEG cache writes with 64 KB buffers
import java.io.File // Import File for document path manipulation, sibling DOCX discovery, and cache output
import java.io.FileInputStream // Import FileInputStream for reading existing .docx files into Apache POI
import java.io.FileOutputStream // Import FileOutputStream for writing translated .docx files and preview cache JPEGs
import java.util.concurrent.ConcurrentHashMap // Import ConcurrentHashMap for thread-safe caching of Translator clients and language statuses
import kotlin.coroutines.resume // Import resume extension to complete suspended coroutine continuations

/**
 * Supported target languages for document translation.
 * Includes Indian languages: Marathi, Hindi, Gujarati, Bangla, Kannada, Tamil, Telugu, and English.
 */
enum class SupportedTranslationLanguage( // Enumerate all target languages supported for Google ML Kit neural translation
    val code: String, // ML Kit / BCP-47 language code corresponding to this language
    val displayName: String, // English display name shown in UI menus and status messages
    val nativeName: String, // Native script autonym shown alongside the English display name
    val fileSuffix: String, // Uppercase two-letter suffix appended to translated output filenames
    val preferredFontFamily: String // Font stack guaranteeing proper complex-script shaping in generated Word documents
) { // Begin SupportedTranslationLanguage enum entries
    MARATHI( // Marathi language configuration (Devanagari script)
        code = TranslateLanguage.MARATHI, // ML Kit Marathi code ("mr")
        displayName = "Marathi", // English label for Marathi
        nativeName = "\u092E\u0930\u093E\u0920\u0940", // Native Devanagari label "मराठी"
        fileSuffix = "MR", // Filename suffix _Translated_MR
        preferredFontFamily = "Nirmala UI, Mangal, Arial Unicode MS" // Devanagari-capable Word font stack
    ), // End MARATHI entry
    HINDI( // Hindi language configuration (Devanagari script)
        code = TranslateLanguage.HINDI, // ML Kit Hindi code ("hi")
        displayName = "Hindi", // English label for Hindi
        nativeName = "\u0939\u093F\u0928\u094D\u0926\u0940", // Native Devanagari label "हिन्दी"
        fileSuffix = "HI", // Filename suffix _Translated_HI
        preferredFontFamily = "Nirmala UI, Mangal, Arial Unicode MS" // Devanagari-capable Word font stack
    ), // End HINDI entry
    GUJARATI( // Gujarati language configuration (Gujarati script)
        code = TranslateLanguage.GUJARATI, // ML Kit Gujarati code ("gu")
        displayName = "Gujarati", // English label for Gujarati
        nativeName = "\u0A97\u0AC1\u0A9C\u0AB0\u0ABE\u0AA4\u0AC0", // Native Gujarati label "ગુજરાતી"
        fileSuffix = "GU", // Filename suffix _Translated_GU
        preferredFontFamily = "Nirmala UI, Shruti, Arial Unicode MS" // Gujarati-capable Word font stack
    ), // End GUJARATI entry
    BANGLA( // Bangla / Bengali language configuration (Eastern Nagari script)
        code = TranslateLanguage.BENGALI, // ML Kit Bengali code ("bn")
        displayName = "Bangla", // English label for Bangla
        nativeName = "\u09AC\u09BE\u0982\u09B2\u09BE", // Native Bangla label "বাংলা"
        fileSuffix = "BN", // Filename suffix _Translated_BN
        preferredFontFamily = "Nirmala UI, Vrinda, Arial Unicode MS" // Bangla-capable Word font stack
    ), // End BANGLA entry
    KANNADA( // Kannada language configuration (Kannada script)
        code = TranslateLanguage.KANNADA, // ML Kit Kannada code ("kn")
        displayName = "Kannada", // English label for Kannada
        nativeName = "\u0C95\u0CA8\u0CCD\u0CA8\u0CA1", // Native Kannada label "ಕನ್ನಡ"
        fileSuffix = "KN", // Filename suffix _Translated_KN
        preferredFontFamily = "Nirmala UI, Tunga, Arial Unicode MS" // Kannada-capable Word font stack
    ), // End KANNADA entry
    TAMIL( // Tamil language configuration (Tamil script)
        code = TranslateLanguage.TAMIL, // ML Kit Tamil code ("ta")
        displayName = "Tamil", // English label for Tamil
        nativeName = "\u0BA4\u0BAE\u0BBF\u0BB4\u0BCD", // Native Tamil label "தமிழ்"
        fileSuffix = "TA", // Filename suffix _Translated_TA
        preferredFontFamily = "Nirmala UI, Latha, Arial Unicode MS" // Tamil-capable Word font stack
    ), // End TAMIL entry
    TELUGU( // Telugu language configuration (Telugu script)
        code = TranslateLanguage.TELUGU, // ML Kit Telugu code ("te")
        displayName = "Telugu", // English label for Telugu
        nativeName = "\u0C24\u0C46\u0C32\u0C41\u0C17\u0C41", // Native Telugu label "తెలుగు"
        fileSuffix = "TE", // Filename suffix _Translated_TE
        preferredFontFamily = "Nirmala UI, Gautami, Arial Unicode MS" // Telugu-capable Word font stack
    ), // End TELUGU entry
    ENGLISH( // English language configuration (Latin script)
        code = TranslateLanguage.ENGLISH, // ML Kit English code ("en")
        displayName = "English", // English label for English
        nativeName = "English", // Native Latin label "English"
        fileSuffix = "EN", // Filename suffix _Translated_EN
        preferredFontFamily = "Calibri, Arial" // Clean Latin Word font stack
    ); // End ENGLISH entry and enum constant list

    val label: String // Combined UI label displaying English name alongside native script name
        get() = "$displayName ($nativeName)" // Format as "DisplayName (NativeName)"

    companion object { // Companion lookup utilities for resolving enum constants by code or file suffix
        fun fromCode(code: String?): SupportedTranslationLanguage { // Look up SupportedTranslationLanguage matching a language code
            return entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: ENGLISH // Match case-insensitively or default to ENGLISH
        } // End fromCode lookup

        fun fromSuffix(suffix: String?): SupportedTranslationLanguage? { // Look up SupportedTranslationLanguage matching a 2-letter file suffix
            return entries.firstOrNull { it.fileSuffix.equals(suffix, ignoreCase = true) } // Return matching language or null if unrecognized
        } // End fromSuffix lookup
    } // End SupportedTranslationLanguage companion object
} // End SupportedTranslationLanguage enum

/**
 * Coarse script classification status used by quick Hindi-vs-English document checks.
 */
enum class DocumentLanguageStatus { // Represent coarse script inspection result for saved or imported documents
    HINDI, // Document contains Devanagari script characters (Hindi / Marathi)
    ENGLISH, // Document contains Latin script characters without Devanagari
    EMPTY_OR_UNKNOWN // Document contains no recognizable text or could not be inspected
} // End DocumentLanguageStatus enum

/**
 * Sealed result hierarchy returned by document translation workflows.
 */
sealed class TranslationOutcome { // Represent terminal outcomes of a document translation operation
    data class Success( // Outcome returned when translation succeeded and produced a saved .docx file
        val file: File, // Newly written translated .docx File in Documents/ScanOCR
        val targetLanguage: SupportedTranslationLanguage, // Target language into which the document was translated
        val pages: List<ScannedPageData> = emptyList() // Preview pages populated with translated text for immediate UI viewing
    ) : TranslationOutcome() // Inherit from TranslationOutcome

    data class AlreadyEnglish( // Outcome returned when source document is already in English and target is English
        val message: String = "Text already in English. Kindly just read it." // Friendly user message avoiding redundant OCR/translation
    ) : TranslationOutcome() // Inherit from TranslationOutcome

    data class Error( // Outcome returned when model download, OCR, or document generation fails
        val message: String // Descriptive error message explaining the failure reason
    ) : TranslationOutcome() // Inherit from TranslationOutcome
} // End TranslationOutcome sealed class

/**
 * TranslationService handles document and text translation exclusively via Google ML Kit
 * across Marathi, Hindi, Gujarati, Bangla, Kannada, Tamil, Telugu, and English.
 * On-device AI models are strictly reserved for OCR, ensuring 100% Google ML Kit translation accuracy.
 */
class TranslationService(private val context: Context) { // Construct TranslationService bound to an Android Context

    companion object { // Hold pre-compiled filename sanitization regex and shared buffer/dimension constants
        private val SANITIZE_REGEX = Regex("[^a-zA-Z0-9._-]") // Pre-compiled regex replacing unsafe filename characters once at class load
        private const val IO_BUFFER_SIZE = 131_072 // Use 128 KB buffer size for faster BufferedOutputStream disk writes
        private const val MAX_INSPECTION_DIMENSION = 1400 // Cap page-0 language inspection bitmaps at 1400px (1x scale) for fast low-memory checks
        private const val PREVIEW_JPEG_QUALITY = 90 // Encode translated preview cache bitmaps as crisp 90%-quality JPEGs
    } // End companion object

    private val translatorPool = ConcurrentHashMap<String, Translator>() // Thread-safe pool reusing ML Kit Translator instances per language pair
    private val languageCache = ConcurrentHashMap<String, DocumentLanguageStatus>() // Thread-safe cache storing inspected DocumentLanguageStatus by file path

    private val ocrService by lazy { // Shared app-scoped ML Kit OcrService singleton for lightweight inspection
        OcrService.getInstance(context.applicationContext)
    } // End lazy ocrService delegate

    private val ocrCoordinator by lazy { // Unified single-pass OCR + DocLayout-YOLO coordinator (NEVER used for translation!)
        DocumentOcrCoordinator(context.applicationContext)
    } // End lazy ocrCoordinator delegate

    private var pdfServiceInitialized = false // Track whether lazy PdfGenerationService was instantiated
    private val pdfService by lazy { // Reuse a single lazy PdfGenerationService instance across all translation operations
        pdfServiceInitialized = true // Record PdfGenerationService initialization for safe disposal in close()
        PdfGenerationService(context) // Create reusable PdfGenerationService bound to Context
    } // End lazy pdfService delegate

    private var importServiceInitialized = false // Track whether lazy DocumentImportService was instantiated
    private val importService by lazy { // Reuse a single lazy DocumentImportService instance for rendering translated preview pages
        importServiceInitialized = true // Record DocumentImportService initialization for safe disposal in close()
        DocumentImportService(context) // Create reusable DocumentImportService bound to Context
    } // End lazy importService delegate

    /**
     * Retrieve or lazily create a cached ML Kit Translator client for raw source->target language codes.
     */
    private fun getTranslatorByCodes( // Fetch pooled Translator instance by raw language code strings
        sourceLanguage: String, // Source BCP-47 language code string
        targetLanguageCode: String // Target BCP-47 language code string
    ): Translator { // Return ready-to-use ML Kit Translator client
        val key = "$sourceLanguage->$targetLanguageCode" // Build unique composite cache key
        return translatorPool.computeIfAbsent(key) { // Atomically create and cache Translator only if absent
            val options = TranslatorOptions.Builder() // Start building ML Kit TranslatorOptions
                .setSourceLanguage(sourceLanguage) // Configure source language code
                .setTargetLanguage(targetLanguageCode) // Configure target language code
                .build() // Build immutable TranslatorOptions object
            Translation.getClient(options) // Instantiate ML Kit Translator client for the language pair
        } // End computeIfAbsent block
    } // End getTranslatorByCodes helper

    /**
     * Retrieve or lazily create a cached ML Kit Translator client for the given source->target language pair.
     */
    private fun getTranslator( // Fetch pooled ML Kit Translator instance keyed by source and target language codes
        sourceLanguage: String, // ML Kit source language code (e.g., TranslateLanguage.HINDI, TranslateLanguage.MARATHI)
        targetLanguage: SupportedTranslationLanguage // Selected target translation language enum entry
    ): Translator { // Return ready-to-use ML Kit Translator client
        return getTranslatorByCodes(sourceLanguage, targetLanguage.code) // Delegate to code-based Translator pool
    } // End getTranslator helper

    /**
     * Download the Google ML Kit translation model for the specified language pair if needed.
     * Supports direct translation pairs and English-bridging for Indian language pairs.
     */
    suspend fun ensureModelDownloaded( // Ensure ML Kit neural translation weights exist locally before running ML Kit translation
        sourceLanguage: String, // ML Kit source language code
        targetLanguage: SupportedTranslationLanguage // Target translation language enum
    ): Boolean = withContext(Dispatchers.IO) { // Await model verification or download on Dispatchers.IO
        if (sourceLanguage.equals(targetLanguage.code, ignoreCase = true)) return@withContext true // Skip download if source and target are the same language
        val directSuccess = ensureSingleModelDownloaded(sourceLanguage, targetLanguage.code) // Attempt direct model verification or download
        if (directSuccess) return@withContext true // Return true if direct model pair is ready on device
        if (sourceLanguage != TranslateLanguage.ENGLISH && targetLanguage.code != TranslateLanguage.ENGLISH) { // Bridge through English for Indian language pairs
            val srcToEn = ensureSingleModelDownloaded(sourceLanguage, TranslateLanguage.ENGLISH) // Verify source to English model
            val enToTgt = ensureSingleModelDownloaded(TranslateLanguage.ENGLISH, targetLanguage.code) // Verify English to target model
            return@withContext srcToEn && enToTgt // Return true if both English-bridge models are available
        } // End English bridge download check
        false // Return false if model could not be downloaded
    } // End ensureModelDownloaded method

    /**
     * Helper verifying or downloading a single directional ML Kit model pair.
     */
    private suspend fun ensureSingleModelDownloaded( // Verify or download ML Kit translation model by BCP-47 language codes
        sourceLanguage: String, // Source BCP-47 language code string
        targetLanguageCode: String // Target BCP-47 language code string
    ): Boolean = withContext(Dispatchers.IO) { // Execute model download on Dispatchers.IO
        suspendCancellableCoroutine { continuation -> // Bridge asynchronous ML Kit download Task to cancellable coroutine
            val conditions = DownloadConditions.Builder().build() // Allow model download over any active network connection
            getTranslatorByCodes(sourceLanguage, targetLanguageCode).downloadModelIfNeeded(conditions) // Trigger ML Kit model check/download
                .addOnSuccessListener { // Resume true once model is present on disk
                    if (continuation.isActive) continuation.resume(true) // Signal successful model readiness
                } // End onSuccessListener
                .addOnFailureListener { e -> // Resume false if network download fails and model is not cached locally
                    e.printStackTrace() // Log model download failure stack trace
                    if (continuation.isActive) continuation.resume(false) // Signal model unavailability
                } // End onFailureListener
        } // End suspendCancellableCoroutine
    } // End ensureSingleModelDownloaded helper

    /**
     * Translate text to target language exclusively using Google ML Kit on-device neural translation.
     * AI/LLM models are NEVER used for translation.
     * Automatically splits long paragraphs at sentence boundaries (`।`, `॥`, `.`, `?`, `!`, `;`)
     * while preserving explicit line breaks and leaving pure-numeric/date tokens verbatim.
     * Accurately bridges through English (source -> English -> target) when needed for Indian pairs.
     */
    suspend fun translateText( // Translate text strictly via Google ML Kit with deterministic glossary, masking & chunking (ZERO AI!)
        text: String, // Source Unicode text to translate
        targetLanguage: SupportedTranslationLanguage, // Desired target language configuration
        sourceLanguage: String = TranslateLanguage.HINDI // Source ML Kit language code (defaults to Hindi)
    ): String = withContext(Dispatchers.IO) { // Execute neural inference on Dispatchers.IO
        if (text.isBlank()) return@withContext text // Return whitespace/empty strings immediately without invoking inference
        if (sourceLanguage.equals(targetLanguage.code, ignoreCase = true)) return@withContext text // Return original text when source and target languages match

        val maxChunk = com.example.scanocr.ocr.TranslationGlossaryAndMasker.recommendedChunkChars(
            sourceLanguage,
            targetLanguage.code
        )
        TranslationTextChunker.translatePreservingLineBreaks(text, maxChunkChars = maxChunk) { chunk ->
            coroutineContext.ensureActive()
            val masked = com.example.scanocr.ocr.TranslationGlossaryAndMasker.prepareForMlKitTranslation(
                rawText = chunk,
                sourceLangCode = sourceLanguage,
                targetLangCode = targetLanguage.code
            )
            val rawMlTranslated = if (!TranslationTextChunker.isTranslatableText(masked.maskedText)) {
                masked.maskedText
            } else {
                translateSingleChunkWithMlKit(masked.maskedText, targetLanguage, sourceLanguage)
            }
            com.example.scanocr.ocr.TranslationGlossaryAndMasker.restoreAfterMlKitTranslation(
                translatedText = rawMlTranslated,
                input = masked,
                targetLangCode = targetLanguage.code
            )
        }
    } // End translateText method

    private suspend fun translateSingleChunkWithMlKit( // Single-chunk ML Kit translation (direct or English-bridged; zero AI)
        chunk: String,
        targetLanguage: SupportedTranslationLanguage,
        sourceLanguage: String
    ): String {
        val directTranslated = translateDirect(chunk, sourceLanguage, targetLanguage.code)
        if (!directTranslated.isNullOrBlank()) return directTranslated

        if (sourceLanguage != TranslateLanguage.ENGLISH && targetLanguage.code != TranslateLanguage.ENGLISH) {
            val enIntermediate = translateDirect(chunk, sourceLanguage, TranslateLanguage.ENGLISH)
            if (!enIntermediate.isNullOrBlank()) {
                val tgtFinal = translateDirect(enIntermediate, TranslateLanguage.ENGLISH, targetLanguage.code)
                if (!tgtFinal.isNullOrBlank()) {
                    return tgtFinal
                }
            }
        }
        return chunk
    } // End translateSingleChunkWithMlKit

    /**
     * Execute a single direct ML Kit translation step on Dispatchers.IO.
     */
    private suspend fun translateDirect( // Perform single-hop ML Kit neural translation between two language codes
        text: String, // Text segment to translate
        sourceLanguage: String, // Source BCP-47 language code
        targetLanguageCode: String // Target BCP-47 language code
    ): String? = withContext(Dispatchers.IO) { // Run translation bridging on Dispatchers.IO
        suspendCancellableCoroutine { continuation -> // Bridge Google ML Kit Translator.translate Task to coroutine
            getTranslatorByCodes(sourceLanguage, targetLanguageCode).translate(text) // Execute ML Kit on-device neural translation
                .addOnSuccessListener { translated -> // Receive translated string from ML Kit
                    if (continuation.isActive) { // Verify coroutine is still active before resuming
                        continuation.resume(translated) // Return translated text
                    } // End active continuation check
                } // End onSuccessListener
                .addOnFailureListener { e -> // Handle translation failure gracefully
                    e.printStackTrace() // Log ML Kit translation error
                    if (continuation.isActive) { // Verify coroutine is still active before resuming
                        continuation.resume(null) // Return null so fallback/bridging can be attempted
                    } // End active continuation check
                } // End onFailureListener
        } // End suspendCancellableCoroutine
    } // End translateDirect helper

    /**
     * Check if a text contains Devanagari (Hindi / Marathi) characters using fast Unicode codepoint ranges.
     */
    fun containsDevanagari(text: String): Boolean { // Perform O(n) zero-allocation codepoint range check for Devanagari characters
        for (ch in text) { // Scan each UTF-16 character in the input string
            if (ch.code in 0x0900..0x097F || ch.code in 0xA8E0..0xA8FF) { // Check Devanagari (U+0900..U+097F) and Devanagari Extended (U+A8E0..U+A8FF)
                return true // Short-circuit and return true on the first Devanagari character encountered
            } // End Devanagari codepoint check
        } // End character loop
        return false // Return false when no Devanagari codepoints exist in the string
    } // End containsDevanagari method

    /**
     * Inspect a document to determine if it is written in Hindi/Devanagari or English.
     */
    suspend fun inspectDocumentLanguage(file: File): DocumentLanguageStatus = withContext(Dispatchers.IO) { // Inspect and cache coarse script status of a PDF or DOCX
        val path = file.absolutePath // Use absolute file path as lookup key in languageCache
        languageCache[path]?.let { return@withContext it } // Return cached status immediately if file was already inspected

        if (file.name.contains("_Translated_EN", ignoreCase = true)) { // Fast-path files previously translated into English by filename suffix
            languageCache[path] = DocumentLanguageStatus.ENGLISH // Cache ENGLISH status for this file path
            return@withContext DocumentLanguageStatus.ENGLISH // Return ENGLISH immediately without disk parsing
        } // End _Translated_EN suffix fast path

        if (file.extension.equals("docx", ignoreCase = true)) { // Inspect Word .docx files directly via XML text runs
            val status = inspectDocxLanguage(file) // Count Devanagari vs Latin characters across paragraphs and tables
            languageCache[path] = status // Cache determined status for subsequent UI checks
            return@withContext status // Return DOCX script status
        } // End DOCX extension branch

        if (file.extension.equals("pdf", ignoreCase = true)) { // Inspect PDF files via metadata, sibling DOCX, or lightweight 1x page-0 render
            val status = inspectPdfLanguage(file) // Determine PDF script status without leaking bitmaps
            languageCache[path] = status // Cache determined status for subsequent UI checks
            return@withContext status // Return PDF script status
        } // End PDF extension branch

        DocumentLanguageStatus.EMPTY_OR_UNKNOWN // Return EMPTY_OR_UNKNOWN for unsupported file extensions
    } // End inspectDocumentLanguage method

    /**
     * Inspect a .docx file's paragraphs and tables using fast codepoint checks without leaking streams.
     */
    private fun inspectDocxLanguage(file: File): DocumentLanguageStatus { // Classify DOCX script status via fast Devanagari and ASCII range checks
        return try { // Guard file opening and Apache POI parsing against malformed DOCX errors
            FileInputStream(file).use { fis -> // Open DOCX FileInputStream with guaranteed closure
                XWPFDocument(fis).use { document -> // Parse XWPFDocument inside .use block so POI resources never leak
                    var devanagariCount = 0 // Count Devanagari codepoints encountered across document body
                    var englishCount = 0 // Count ASCII Latin letters encountered across document body

                    for (paragraph in document.paragraphs) { // Scan top-level paragraphs in the Word document
                        for (ch in paragraph.text) { // Inspect each character using fast integer codepoint bounds
                            if (ch.code in 0x0900..0x097F || ch.code in 0xA8E0..0xA8FF) { // Match Devanagari and Devanagari Extended codepoints
                                devanagariCount++ // Increment Devanagari character counter
                            } else if (ch in 'a'..'z' || ch in 'A'..'Z') { // Match ASCII Latin alphabetical letters
                                englishCount++ // Increment English Latin character counter
                            } // End character script check
                        } // End paragraph character loop
                    } // End top-level paragraphs loop

                    for (table in document.tables) { // Scan all tables in the Word document
                        for (row in table.rows) { // Iterate rows in current table
                            for (cell in row.tableCells) { // Iterate cells in current row
                                for (paragraph in cell.paragraphs) { // Iterate paragraphs inside table cell
                                    for (ch in paragraph.text) { // Inspect each cell character using fast codepoint bounds
                                        if (ch.code in 0x0900..0x097F || ch.code in 0xA8E0..0xA8FF) { // Match Devanagari and Devanagari Extended codepoints
                                            devanagariCount++ // Increment Devanagari character counter
                                        } else if (ch in 'a'..'z' || ch in 'A'..'Z') { // Match ASCII Latin alphabetical letters
                                            englishCount++ // Increment English Latin character counter
                                        } // End cell character script check
                                    } // End cell paragraph character loop
                                } // End cell paragraphs loop
                            } // End row cells loop
                        } // End table rows loop
                    } // End tables loop

                    when { // Classify overall DOCX script status from character counts
                        devanagariCount > 0 -> DocumentLanguageStatus.HINDI // Report HINDI when Devanagari script is present
                        englishCount > 0 -> DocumentLanguageStatus.ENGLISH // Report ENGLISH when Latin characters are present
                        else -> DocumentLanguageStatus.EMPTY_OR_UNKNOWN // Report EMPTY_OR_UNKNOWN when document contains no text
                    } // End script classification
                } // Automatically close XWPFDocument
            } // Automatically close FileInputStream
        } catch (e: Exception) { // Catch IOException or corrupt OOXML archive errors
            e.printStackTrace() // Log error stack trace
            DocumentLanguageStatus.EMPTY_OR_UNKNOWN // Return safe fallback status
        } // End try-catch block
    } // End inspectDocxLanguage helper

    /**
     * Render up to 3 representative PDF pages (start, middle, end) at capped crisp OCR scale
     * so an English stamp or cover page on page 0 never misclassifies a multi-page Indic PDF.
     * Caller MUST recycle every returned Bitmap inside a try/finally block!
     */
    private fun renderSamplePdfPagesForInspection(file: File): List<Bitmap> { // Sample start, middle, and last PDF pages safely
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        val bitmaps = mutableListOf<Bitmap>()
        return try {
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd)
            val pageCount = renderer.pageCount
            if (pageCount <= 0) return emptyList()

            val indices = TranslationTextChunker.pickInspectionPageIndices(pageCount)
            for (pageIdx in indices) {
                val page = renderer.openPage(pageIdx)
                try {
                    val (w, h) = PdfRenderSizer.computeOcrRenderSize(
                        page.width,
                        page.height,
                        maxLongSidePx = MAX_INSPECTION_DIMENSION,
                        maxPixels = 2_400_000
                    )
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bitmap)
                    canvas.drawColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmaps.add(bitmap)
                } finally {
                    page.close()
                }
            }
            bitmaps
        } catch (e: Exception) {
            e.printStackTrace()
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
            emptyList()
        } finally {
            try { renderer?.close() } catch (e: Exception) { e.printStackTrace() }
            try { pfd?.close() } catch (e: Exception) { e.printStackTrace() }
        }
    } // End renderSamplePdfPagesForInspection helper

    /**
     * Collect up to 60 paragraphs, tables, headers, and footers from a DOCX for accurate whole-document
     * script and language voting (prevents cover-page misclassification).
     */
    private fun extractDocxLanguageSample(document: XWPFDocument): String { // Whole-document DOCX text sample
        val sb = StringBuilder(2048)
        for (p in document.paragraphs.take(60)) {
            val t = p.text
            if (t.isNotBlank()) {
                sb.append(t).append(' ')
                if (sb.length >= 4000) break
            }
        }
        if (sb.length < 4000) {
            for (table in document.tables.take(6)) {
                for (row in table.rows.take(15)) {
                    for (cell in row.tableCells) {
                        val t = cell.text
                        if (!t.isNullOrBlank()) {
                            sb.append(t).append(' ')
                            if (sb.length >= 4000) break
                        }
                    }
                    if (sb.length >= 4000) break
                }
                if (sb.length >= 4000) break
            }
        }
        return sb.toString()
    } // End extractDocxLanguageSample helper

    /**
     * Inspect a PDF's language via iText OcrLanguage metadata, sibling .docx, or multi-page AUTO OCR
     * (start, middle, end pages) with guaranteed bitmap recycling so page-0 stamps never misclassify Hindi PDFs.
     */
    private suspend fun inspectPdfLanguage(file: File): DocumentLanguageStatus { // Three-tier PDF script status check
        try { // Step A: Check embedded iText OcrLanguage metadata in <1ms without rendering
            PdfReader(file).use { reader ->
                PdfDocument(reader).use { pdfDoc ->
                    val ocrLang = pdfDoc.documentInfo.getMoreInfo("OcrLanguage")
                    if (ocrLang.equals("HINDI", ignoreCase = true) || ocrLang.equals("MARATHI", ignoreCase = true)) {
                        return DocumentLanguageStatus.HINDI
                    }
                    if (ocrLang.equals("ENGLISH", ignoreCase = true)) {
                        return DocumentLanguageStatus.ENGLISH
                    }
                }
            }
        } catch (_: Exception) {
        }

        val parentDir = file.parentFile // Step B: Check companion .docx file in the same directory
        if (parentDir != null) {
            val siblingDocx = File(parentDir, "${file.nameWithoutExtension}.docx")
            if (siblingDocx.exists() && siblingDocx.isFile) {
                val siblingStatus = inspectDocxLanguage(siblingDocx)
                if (siblingStatus != DocumentLanguageStatus.EMPTY_OR_UNKNOWN) {
                    return siblingStatus
                }
            }
        }

        // Step C: Sample up to 3 pages across the PDF with dual-script AUTO OCR (never short-circuit on page-0 English stamps!)
        val bitmaps = renderSamplePdfPagesForInspection(file)
        if (bitmaps.isEmpty()) return DocumentLanguageStatus.EMPTY_OR_UNKNOWN
        return try {
            val samples = mutableListOf<String>()
            for (bmp in bitmaps) {
                val (res, _) = ocrService.recognizeTextDetailedAuto(bmp)
                val txt = res.fullText
                if (!txt.isNullOrBlank()) samples.add(txt)
            }
            val detected = TranslationTextChunker.detectDocumentLanguageFromSamples(samples)
            when (detected) {
                DetectedLanguage.HINDI, DetectedLanguage.MARATHI -> DocumentLanguageStatus.HINDI
                DetectedLanguage.ENGLISH -> DocumentLanguageStatus.ENGLISH
                DetectedLanguage.UNKNOWN -> DocumentLanguageStatus.EMPTY_OR_UNKNOWN
                else -> DocumentLanguageStatus.HINDI // Other Indic script — not English
            }
        } catch (e: Exception) {
            e.printStackTrace()
            DocumentLanguageStatus.EMPTY_OR_UNKNOWN
        } finally {
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    } // End inspectPdfLanguage helper

    /**
     * Clean any previous translation suffix from base name to avoid stacking suffixes,
     * and sanitize against directory traversal characters (OWASP MASVS-STORAGE-1).
     */
    fun cleanTranslatedSuffix(name: String): String { // Sanitize base filename and strip existing _Translated_<LANG> suffixes
        val baseOnly = File(name).name // Strip any directory path components to prevent directory traversal
        var result = baseOnly.replace(SANITIZE_REGEX, "_").replace("..", "_") // Sanitize characters using pre-compiled regex and collapse ..
        SupportedTranslationLanguage.entries.forEach { lang -> // Iterate through all supported translation language suffixes
            result = result.removeSuffix("_Translated_${lang.fileSuffix}") // Strip trailing _Translated_<XX> suffix if present
        } // End loop over supported language suffixes
        return result.removeSuffix("_Translated_EN") // Ensure _Translated_EN suffix is always stripped cleanly
    } // End cleanTranslatedSuffix method

    /**
     * Inspect document text sample to determine detected language across all supported Indian languages
     * (Marathi, Hindi, Gujarati, Bangla, Kannada, Tamil, Telugu) and English.
     * Checks filename suffix, PDF OcrLanguage metadata, and sibling .docx FIRST before 1x page-0 rendering!
     */
    suspend fun inspectDocumentDetectedLanguage(file: File): DetectedLanguage = withContext(Dispatchers.IO) { // Detect exact document language up to 50x faster
        if (file.name.contains("_Translated_EN", ignoreCase = true)) { // Fast-return ENGLISH for files bearing _Translated_EN suffix
            return@withContext DetectedLanguage.ENGLISH // Avoid opening or rendering known English translated output
        } // End _Translated_EN filename check

        val nameNoExt = file.nameWithoutExtension // Read filename without extension to check other _Translated_<XX> suffixes
        for (lang in SupportedTranslationLanguage.entries) { // Check if filename ends with any known _Translated_<XX> language tag
            if (nameNoExt.endsWith("_Translated_${lang.fileSuffix}", ignoreCase = true)) { // Match translated language suffix case-insensitively
                val matched = DetectedLanguage.fromCode(lang.code) // Map translation language code to DetectedLanguage enum
                if (matched != DetectedLanguage.UNKNOWN) { // Return matched DetectedLanguage when recognized
                    return@withContext matched // Fast-return detected language directly from filename suffix
                } // End valid code match check
            } // End suffix match check
        } // End translated suffix loop

        if (file.extension.equals("docx", ignoreCase = true)) { // Inspect .docx files across up to 60 paragraphs & tables
            try {
                FileInputStream(file).use { fis ->
                    XWPFDocument(fis).use { document ->
                        val sample = extractDocxLanguageSample(document)
                        if (sample.isNotBlank()) {
                            return@withContext LanguageDetector.detectLanguage(sample)
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        } else if (file.extension.equals("pdf", ignoreCase = true)) { // Inspect PDF files using metadata, sibling DOCX, or multi-page AUTO OCR
            var metadataLang: String? = null
            try {
                PdfReader(file).use { reader ->
                    PdfDocument(reader).use { pdfDoc ->
                        metadataLang = pdfDoc.documentInfo.getMoreInfo("OcrLanguage")
                    }
                }
            } catch (_: Exception) {
            }

            if (!metadataLang.isNullOrBlank() && !metadataLang.equals("UNKNOWN", ignoreCase = true)) {
                if (metadataLang.equals("ENGLISH", ignoreCase = true)) {
                    return@withContext DetectedLanguage.ENGLISH
                }
                if (!metadataLang.equals("HINDI", ignoreCase = true)) {
                    val matched = DetectedLanguage.entries.firstOrNull { entry ->
                        entry != DetectedLanguage.UNKNOWN && (entry.name.equals(metadataLang, ignoreCase = true) || entry.code.equals(metadataLang, ignoreCase = true))
                    }
                    if (matched != null) {
                        return@withContext matched
                    }
                }
            }

            val parentDir = file.parentFile
            if (parentDir != null) {
                val siblingDocx = File(parentDir, "${file.nameWithoutExtension}.docx")
                if (siblingDocx.exists() && siblingDocx.isFile) {
                    try {
                        FileInputStream(siblingDocx).use { fis ->
                            XWPFDocument(fis).use { document ->
                                val sample = extractDocxLanguageSample(document)
                                if (sample.isNotBlank()) {
                                    val siblingDetected = LanguageDetector.detectLanguage(sample)
                                    if (siblingDetected != DetectedLanguage.UNKNOWN) {
                                        return@withContext siblingDetected
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }

            if (metadataLang.equals("HINDI", ignoreCase = true)) {
                return@withContext DetectedLanguage.HINDI
            }

            // Step 3: Sample up to 3 pages (start, middle, end) with AUTO dual-script OCR to prevent page-0 misclassification
            val bitmaps = renderSamplePdfPagesForInspection(file)
            if (bitmaps.isNotEmpty()) {
                try {
                    val samples = mutableListOf<String>()
                    for (bmp in bitmaps) {
                        val (res, _) = ocrService.recognizeTextDetailedAuto(bmp)
                        val txt = res.fullText
                        if (!txt.isNullOrBlank()) samples.add(txt)
                    }
                    val combined = samples.joinToString("\n")
                    if (combined.isNotBlank()) {
                        val detected = LanguageDetector.detectLanguage(combined)
                        if (detected != DetectedLanguage.UNKNOWN) {
                            return@withContext detected
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                } finally {
                    bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                }
            }
        } // End DOCX vs PDF extension branching
        DetectedLanguage.UNKNOWN // Return UNKNOWN if language could not be determined
    } // End inspectDocumentDetectedLanguage method

    /**
     * Translate document into target language (Marathi, Hindi, Gujarati, Bangla, Kannada, Tamil, Telugu, or English).
     * Exclusively uses Google ML Kit on-device neural translation for all document translation workflows.
     * Translates English documents seamlessly into any target language or formats them cleanly if target is English.
     */
    suspend fun translateDocument( // Orchestrate language detection, model verification, and DOCX/PDF document translation
        documentFile: File, // Source .pdf or .docx File to translate
        targetLanguage: SupportedTranslationLanguage = SupportedTranslationLanguage.ENGLISH // Desired target language (defaults to English)
    ): TranslationOutcome = withContext(Dispatchers.IO) { // Run full translation pipeline on Dispatchers.IO
        try { // Guard translation workflow against unexpected I/O or runtime errors
            val detected = inspectDocumentDetectedLanguage(documentFile) // Fast-detect source document language
            val sourceLang = when (detected) { // Map every DetectedLanguage enum entry (including Marathi and Tamil) to ML Kit source code
                DetectedLanguage.HINDI -> TranslateLanguage.HINDI // Map Hindi to ML Kit "hi"
                DetectedLanguage.MARATHI -> TranslateLanguage.MARATHI // Map Marathi to ML Kit "mr"
                DetectedLanguage.GUJARATI -> TranslateLanguage.GUJARATI // Map Gujarati to ML Kit "gu"
                DetectedLanguage.BANGLA -> TranslateLanguage.BENGALI // Map Bangla to ML Kit "bn"
                DetectedLanguage.KANNADA -> TranslateLanguage.KANNADA // Map Kannada to ML Kit "kn"
                DetectedLanguage.TAMIL -> TranslateLanguage.TAMIL // Map Tamil to ML Kit "ta"
                DetectedLanguage.TELUGU -> TranslateLanguage.TELUGU // Map Telugu to ML Kit "te"
                DetectedLanguage.ENGLISH -> TranslateLanguage.ENGLISH // Map English to ML Kit "en"
                else -> TranslateLanguage.HINDI // Default UNKNOWN scripts to Hindi source language
            } // End sourceLang mapping

            val modelDownloaded = ensureModelDownloaded(sourceLang, targetLanguage) // Verify or download Google ML Kit source/target models
            if (!modelDownloaded) { // Return descriptive error when offline and ML Kit language model is not yet cached
                return@withContext TranslationOutcome.Error( // Build user-facing Error outcome
                    "Translation failed. Check internet connection for ${targetLanguage.displayName} model download." // Explain missing ML Kit model
                ) // End Error construction
            } // End modelDownloaded failure check

            val translatedResult = if (documentFile.extension.equals("docx", ignoreCase = true)) { // Dispatch .docx files to direct XML translation
                translateDocxFile(documentFile, targetLanguage, sourceLang) // Translate paragraphs and tables in-place into new .docx
            } else if (documentFile.extension.equals("pdf", ignoreCase = true)) { // Dispatch .pdf files to OCR + layout-preserved .docx translation
                translatePdfFile(documentFile, targetLanguage, sourceLang) // Render pages, OCR with proper script mode, translate blocks, and write .docx
            } else { // Reject unsupported file formats cleanly
                null // Yield null for unsupported file extensions
            } // End file type dispatch

            if (translatedResult != null) { // Wrap non-null (savedFile, previewPages) pair into TranslationOutcome.Success
                TranslationOutcome.Success(translatedResult.first, targetLanguage, translatedResult.second) // Return Success with file and pages
            } else { // Report generic failure if underlying file translator returned null
                TranslationOutcome.Error("Translation failed.") // Return Error outcome
            } // End translatedResult null check
        } catch (e: Exception) { // Catch any unexpected top-level exception while propagating cancellation
            if (e is CancellationException) throw e
            e.printStackTrace() // Log full exception stack trace
            TranslationOutcome.Error(e.message ?: "Translation error") // Return Error outcome containing exception message
        } // End try-catch block
    } // End translateDocument method

    /**
     * Translate an existing .docx file to target language preserving layout and font typography.
     * Uses 64 KB BufferedOutputStream and fast .jpg preview caching without leaking streams.
     * Returns Pair(targetFile, translatedPages).
     */
    private suspend fun translateDocxFile( // Translate paragraphs and table cells of a .docx file into a new saved .docx
        file: File, // Source .docx File on disk
        targetLanguage: SupportedTranslationLanguage, // Target language enum governing translation and font family
        sourceLanguage: String // Source ML Kit language code
    ): Pair<File, List<ScannedPageData>>? = withContext(Dispatchers.IO) { // Run POI manipulation and buffered disk writes on Dispatchers.IO
        try { // Guard DOCX reading, translation, and buffered writing against exceptions
            val translatedParagraphs = mutableListOf<String>() // Collect translated paragraph strings to render visual review page
            val documentsDir = pdfService.getDocumentsDirectory() // Reuse lazy pdfService to resolve Documents/ScanOCR directory
            val baseName = cleanTranslatedSuffix(file.nameWithoutExtension) // Sanitize base name and strip prior translation suffixes
            val targetFile = File(documentsDir, "${baseName}_Translated_${targetLanguage.fileSuffix}.docx") // Build output .docx File path
            val tempFile = PdfGenerationService.atomicTempFileFor(targetFile)

            try {
                FileInputStream(file).use { fis -> // Open source DOCX stream in .use block so descriptor never leaks
                    XWPFDocument(fis).use { document -> // Open XWPFDocument in .use block so POI package always closes cleanly
                        // Non-destructive run-aware ML Kit translation preserving drawings/figures, page breaks,
                        // line breaks, tabs, bold/italic/color, nested tables, headers, footers, and OOXML w:cs fonts.
                        val collected = DocxRunTranslator.translateDocumentInPlace(
                            document = document,
                            targetLanguage = targetLanguage
                        ) { chunk ->
                            coroutineContext.ensureActive()
                            translateText(chunk, targetLanguage, sourceLanguage) // Strictly Google ML Kit Translate (zero AI)
                        }
                        translatedParagraphs.addAll(collected)
                        coroutineContext.ensureActive()

                        BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_SIZE).use { bos -> // Wrap output FileOutputStream in 128 KB buffer
                            document.write(bos) // Write translated OpenXML Word package atomically into .tmp
                        }
                    } // Automatically close XWPFDocument
                } // Automatically close source FileInputStream
                coroutineContext.ensureActive()
                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
            } catch (t: Throwable) {
                try { if (tempFile.exists()) tempFile.delete() } catch (_: Throwable) {}
                throw t
            }

            MediaScannerConnection.scanFile( // Index newly written translated .docx in Android MediaStore
                context, // Provide Android Context
                arrayOf(targetFile.absolutePath), // Supply absolute path to translated .docx file
                arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document"), // Specify Word DOCX MIME type
                null // No post-scan callback needed
            ) // End MediaScannerConnection.scanFile call

            val fullTranslatedText = translatedParagraphs.joinToString("\n\n") // Join translated paragraphs for visual preview rendering
            val previewBitmap = importService.renderTextToDocumentBitmap(fullTranslatedText, targetFile.nameWithoutExtension) // Reuse lazy importService to draw A4 preview
            val cacheFile = File(context.cacheDir, "trans_docx_${System.currentTimeMillis()}.jpg") // Create .jpg cache file for fast preview persistence
            BufferedOutputStream(FileOutputStream(cacheFile), IO_BUFFER_SIZE).use { out -> // Wrap cache FileOutputStream in 64 KB BufferedOutputStream
                previewBitmap.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, out) // Save preview as 95%-quality JPEG (25x faster than PNG)
            } // Automatically flush and close buffered preview stream

            val origPreview = try { // Safely duplicate preview bitmap for review screen filter toggling
                previewBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: previewBitmap // Copy ARGB_8888 pixels or reuse previewBitmap
            } catch (_: Exception) { // Handle low-memory conditions gracefully
                previewBitmap // Reuse primary previewBitmap reference
            } // End defensive bitmap copy

            val lines = fullTranslatedText.lines().filter { it.isNotBlank() }.map { line -> // Wrap non-blank translated lines into OcrLineData items
                OcrLineData(text = line) // Create OcrLineData holding translated line text
            } // End translated lines mapping
            val translatedPage = ScannedPageData( // Construct ScannedPageData representing the translated document for immediate UI display
                bitmap = previewBitmap, // Attach rendered A4 preview bitmap
                originalBitmap = origPreview, // Attach baseline unfiltered bitmap copy
                imagePath = cacheFile.absolutePath, // Attach cached .jpg preview path
                pageNumber = 1, // Set 1-based page number
                ocrText = fullTranslatedText, // Attach full translated text
                ocrBlocks = listOf(OcrBlockData(lines = lines)), // Attach structured OCR block list
                detectedLanguage = targetLanguage.displayName // Label page with target translation language name
            ) // End ScannedPageData construction

            Pair(targetFile, listOf(translatedPage)) // Return saved translated .docx File paired with its preview page list
        } catch (e: Exception) { // Catch any IOException, POI error, or translation exception
            if (e is CancellationException) throw e
            e.printStackTrace() // Log error stack trace
            null // Return null indicating DOCX translation failure
        } // End try-catch block
    } // End translateDocxFile helper

    /**
     * Translate a saved .pdf file to target language .docx with layout preservation.
     * Correctly uses Devanagari OCR for both Hindi and Marathi PDFs, and AUTO OCR for all other scripts.
     * Returns Pair(targetFile, translatedPages).
     */
    private suspend fun translatePdfFile( // Render PDF pages, OCR with script-aware mode, translate blocks, and export structured .docx
        file: File, // Source .pdf File on disk
        targetLanguage: SupportedTranslationLanguage, // Target language enum for translation and DOCX export
        sourceLanguage: String // Source ML Kit language code determined during inspection
    ): Pair<File, List<ScannedPageData>>? = withContext(Dispatchers.IO) { // Execute rendering, OCR, translation, and DOCX export on Dispatchers.IO
        var pfd: ParcelFileDescriptor? = null // Hold ParcelFileDescriptor for guaranteed cleanup in finally block
        var renderer: PdfRenderer? = null // Hold PdfRenderer for guaranteed cleanup in finally block
        var graphicsSession: com.example.scanocr.conversion.PdfNativeGraphicsExtractor.PdfGraphicsSession? = null
        try { // Guard PDF rasterization, OCR, and DOCX generation against exceptions
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) // Open PDF file descriptor in read-only mode
            renderer = PdfRenderer(pfd) // Initialize Android native PdfRenderer
            val pageCount = renderer.pageCount // Read total number of pages to translate

            val useDiskStreaming = pageCount > DocumentImportService.STREAMING_PAGE_THRESHOLD // Upgrade #8: Disk-stream >12 page PDFs!
            graphicsSession = com.example.scanocr.conversion.PdfNativeGraphicsExtractor.openSession(file)
            val translatedPages = mutableListOf<ScannedPageData>()
            var resolvedSourceLang = sourceLanguage
            var rollingPageContext = "" // Upgrade #6: Cross-page sliding context from Page i -> Page i+1

            for (i in 0 until pageCount) { // Stream page-by-page to keep peak RAM bounded even on 100+ page PDFs
                coroutineContext.ensureActive()
                val page = renderer.openPage(i)
                val pageMeta = graphicsSession?.extractPageMetadata(i + 1)
                val rawPageWidthPt = pageMeta?.pageWidthPt ?: page.width.toFloat().coerceAtLeast(280f)
                val rawPageHeightPt = pageMeta?.pageHeightPt ?: page.height.toFloat().coerceAtLeast(280f)
                val rawRenderedBitmap = try {
                    val (width, height) = PdfRenderSizer.computeOcrRenderSize(page.width, page.height)
                    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    canvas.drawColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                } finally {
                    page.close()
                }

                // Step 1: Unified single-pass OCR + deskewed native figures + DocLayout-YOLO/OpenCV layout IR + cross-page context
                // (On-device Vision VLM is strictly for OCR in AI mode, NEVER for translation!)
                val coordRes = ocrCoordinator.recognizePageAligned(
                    rawBitmap = rawRenderedBitmap,
                    pageWidthPt = rawPageWidthPt,
                    pdfPageMeta = pageMeta,
                    pageNumber = i + 1,
                    previousPageContext = rollingPageContext
                )
                val alignedBitmap = coordRes.alignedBitmap
                if (alignedBitmap !== rawRenderedBitmap && !rawRenderedBitmap.isRecycled) {
                    rawRenderedBitmap.recycle()
                }
                if (coordRes.trailingContext.isNotBlank()) {
                    rollingPageContext = coordRes.trailingContext
                }
                val ocrResult = coordRes.ocrResult
                val nativeFigRects = coordRes.nativeFigureRects
                val pageLayoutModel = coordRes.layoutModel

                // Step 2: Confirm per-page / document source language from actual OCR output
                val pageText = ocrResult.fullText.orEmpty()
                val ocrDetectedLang = LanguageDetector.detectFromScriptAndText(pageText)
                val pageSourceLang = when (ocrDetectedLang) {
                    DetectedLanguage.HINDI -> TranslateLanguage.HINDI
                    DetectedLanguage.MARATHI -> TranslateLanguage.MARATHI
                    DetectedLanguage.GUJARATI -> TranslateLanguage.GUJARATI
                    DetectedLanguage.BANGLA -> TranslateLanguage.BENGALI
                    DetectedLanguage.KANNADA -> TranslateLanguage.KANNADA
                    DetectedLanguage.TAMIL -> TranslateLanguage.TAMIL
                    DetectedLanguage.TELUGU -> TranslateLanguage.TELUGU
                    DetectedLanguage.ENGLISH -> TranslateLanguage.ENGLISH
                    else -> resolvedSourceLang
                }
                if (!pageSourceLang.equals(resolvedSourceLang, ignoreCase = true) && ocrDetectedLang != DetectedLanguage.UNKNOWN) {
                    resolvedSourceLang = pageSourceLang
                    ensureModelDownloaded(resolvedSourceLang, targetLanguage)
                }

                // Step 3: LAYOUT-FIRST PDF TRANSLATION reusing the single-pass PageLayoutModel (ZERO duplicate OpenCV/ONNX passes!)
                val layoutTranslated = com.example.scanocr.ocr.TranslationGlossaryAndMasker.translatePagePreservingLayout(
                    ocrBlocks = ocrResult.blocks,
                    layoutBoxes = pageLayoutModel.layoutBoxes,
                    ruledGrids = pageLayoutModel.ruledGrids,
                    pageWidth = alignedBitmap.width,
                    pageSourceLangCode = pageSourceLang,
                    targetLangCode = targetLanguage.code
                ) { chunkText, effSrc ->
                    translateText(chunkText, targetLanguage, effSrc) // Strictly Google ML Kit Translate (ZERO AI!)
                }

                val translatedBlocks = layoutTranslated.translatedBlocks
                val translatedFullText = translatedBlocks.joinToString("\n\n") { b ->
                    b.lines.joinToString(" ") { it.text }
                }

                // Keep memory-efficient aligned bitmap matching OCR, figure & layout IR coordinate space
                val maxKeepDim = if (pageCount > 6) 1600 else 2800
                val longSide = maxOf(alignedBitmap.width, alignedBitmap.height)
                val keptBitmap = if (longSide > maxKeepDim) {
                    val s = maxKeepDim.toFloat() / longSide.toFloat()
                    val scaled = Bitmap.createScaledBitmap(
                        alignedBitmap,
                        (alignedBitmap.width * s).toInt().coerceAtLeast(1),
                        (alignedBitmap.height * s).toInt().coerceAtLeast(1),
                        true
                    )
                    if (scaled !== alignedBitmap && !alignedBitmap.isRecycled) alignedBitmap.recycle()
                    scaled
                } else {
                    alignedBitmap
                }
                val scaleX = if (ocrResult.imageWidth > 0) keptBitmap.width.toFloat() / ocrResult.imageWidth.toFloat() else 1f
                val scaleY = if (ocrResult.imageHeight > 0) keptBitmap.height.toFloat() / ocrResult.imageHeight.toFloat() else 1f
                val needsScale = keptBitmap.width != ocrResult.imageWidth && ocrResult.imageWidth > 0 && ocrResult.imageHeight > 0

                val scaledBlocks = if (needsScale) {
                    translatedBlocks.map { blk ->
                        val scaledRect = blk.boundingBox?.let { r ->
                            android.graphics.Rect((r.left * scaleX).toInt(), (r.top * scaleY).toInt(), (r.right * scaleX).toInt(), (r.bottom * scaleY).toInt())
                        }
                        val scaledLines = blk.lines.map { ln ->
                            ln.copy(boundingBox = ln.boundingBox?.let { r ->
                                android.graphics.Rect((r.left * scaleX).toInt(), (r.top * scaleY).toInt(), (r.right * scaleX).toInt(), (r.bottom * scaleY).toInt())
                            })
                        }
                        blk.copy(lines = scaledLines, boundingBox = scaledRect)
                    }
                } else {
                    translatedBlocks
                }
                val scaledNativeFigs = if (needsScale) {
                    nativeFigRects.map { r ->
                        android.graphics.Rect((r.left * scaleX).toInt(), (r.top * scaleY).toInt(), (r.right * scaleX).toInt(), (r.bottom * scaleY).toInt())
                    }
                } else {
                    nativeFigRects
                }
                val scaledLayout = if (needsScale) {
                    pageLayoutModel.scaledTo(keptBitmap.width, keptBitmap.height)
                } else {
                    pageLayoutModel
                }

                // Upgrade #8: For >12 page PDFs, persist page JPEG to cacheDir and recycle Bitmap immediately!
                var streamedPath: String? = null
                val finalPageBmp: Bitmap?
                if (useDiskStreaming) {
                    val cacheImg = File(context.cacheDir, "trans_pdf_p${i + 1}_${System.currentTimeMillis()}.jpg")
                    try {
                        BufferedOutputStream(FileOutputStream(cacheImg), IO_BUFFER_SIZE).use { bos ->
                            keptBitmap.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, bos)
                        }
                        streamedPath = cacheImg.absolutePath
                    } catch (_: Exception) {
                    }
                    if (streamedPath != null) {
                        if (!keptBitmap.isRecycled) keptBitmap.recycle()
                        finalPageBmp = null
                    } else {
                        finalPageBmp = keptBitmap
                    }
                } else {
                    finalPageBmp = keptBitmap
                }

                translatedPages.add(
                    ScannedPageData(
                        bitmap = finalPageBmp,
                        originalBitmap = finalPageBmp,
                        imagePath = streamedPath,
                        pageNumber = i + 1,
                        ocrText = translatedFullText,
                        ocrBlocks = scaledBlocks,
                        detectedLanguage = targetLanguage.displayName,
                        pageWidthPt = rawPageWidthPt,
                        pageHeightPt = rawPageHeightPt,
                        embeddedFigureRects = scaledNativeFigs.ifEmpty { null },
                        figureTranslatedLegends = layoutTranslated.figureTranslatedLegends.ifEmpty { null },
                        precomputedLayout = scaledLayout // Word reconstructor reuses single-pass layout directly!
                    )
                )
            }

            val documentsDir = pdfService.getDocumentsDirectory() // Reuse lazy pdfService to resolve Documents/ScanOCR directory
            val baseName = cleanTranslatedSuffix(file.nameWithoutExtension) // Sanitize base filename and remove prior _Translated suffixes
            val targetFile = File(documentsDir, "${baseName}_Translated_${targetLanguage.fileSuffix}.docx") // Construct output translated .docx path

            val success = pdfService.generateDocxToFile( // Reuse lazy pdfService to write multi-column layout-preserved .docx via 64 KB buffer
                translatedPages, // Pass translated pages with spatial blocks and page bitmaps
                targetFile, // Pass destination .docx File
                PdfGenerationService.DocumentFormat.A4 // Format output Word document as standard A4
            ) // End generateDocxToFile call

            if (success) { // Index file in MediaStore and return result pair when DOCX generation succeeded
                MediaScannerConnection.scanFile( // Notify Android MediaStore of newly saved translated .docx
                    context, // Provide Android Context
                    arrayOf(targetFile.absolutePath), // Pass saved .docx file path
                    arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document"), // Pass Word OpenXML MIME type
                    null // Omit scan completion callback
                ) // End MediaScannerConnection.scanFile call
                Pair(targetFile, translatedPages) // Return saved File and translated pages list
            } else { // Return null if DOCX writer reported failure
                null // Indicate unsuccessful PDF translation export
            } // End success check
        } catch (e: Exception) { // Catch any PDF rendering, OCR, translation, or I/O error
            if (e is CancellationException) throw e
            e.printStackTrace() // Log error stack trace
            null // Return null on failure
        } finally { // Always close native iText graphics session, PdfRenderer and ParcelFileDescriptor handles
            try { graphicsSession?.close() } catch (_: Throwable) {}
            try { // Close PdfRenderer safely
                renderer?.close() // Release native PdfRenderer resources
            } catch (e: Exception) { // Catch renderer close exceptions
                e.printStackTrace() // Log renderer close exception
            } // End renderer close try-catch
            try { // Close ParcelFileDescriptor independently
                pfd?.close() // Release OS file descriptor
            } catch (e: Exception) { // Catch descriptor close exceptions
                e.printStackTrace() // Log descriptor close exception
            } // End pfd close try-catch
        } // End outer try-catch-finally
    } // End translatePdfFile helper

    /**
     * Release all cached ML Kit Translators and lazily initialized helper services safely.
     */
    fun close() { // Cleanly dispose native ML Kit translators and any initialized OCR/PDF/Import services
        try { // Guard resource disposal against unexpected runtime exceptions
            translatorPool.values.forEach { translator -> // Iterate over every pooled ML Kit Translator client
                translator.close() // Close Translator to release native neural model memory
            } // End translator disposal loop
            translatorPool.clear() // Clear pooled Translator map entries
            languageCache.clear() // Clear cached document language inspection entries
            if (pdfServiceInitialized) { // Only close pdfService if it was actually instantiated
                pdfService.close() // Close PdfGenerationService resources
            } // End conditional pdfService cleanup
            if (importServiceInitialized) { // Only close importService if it was actually instantiated
                importService.close() // Close DocumentImportService resources
            } // End conditional importService cleanup
        } catch (e: Exception) { // Catch any exception thrown during service shutdown
            e.printStackTrace() // Log exception stack trace safely
        } // End try-catch block
    } // End close method
} // End TranslationService class
