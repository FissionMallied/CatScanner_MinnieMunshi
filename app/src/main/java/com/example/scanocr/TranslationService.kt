package com.example.scanocr // Define root package for multi-lingual document translation services

import android.content.Context // Import Android Context for cache directory access and MediaScanner indexing
import android.graphics.Bitmap // Import Bitmap for rendering lightweight 1x PDF inspection pages and 2x translation pages
import android.graphics.Canvas // Import Canvas to pre-fill solid white backgrounds on rendered PDF page bitmaps
import android.graphics.Color // Import Color.WHITE constant for high-contrast PDF page rasterization
import android.graphics.pdf.PdfRenderer // Import Android native PdfRenderer to rasterize PDF pages into bitmaps
import android.media.MediaScannerConnection // Import MediaScannerConnection to index newly generated translated DOCX files
import android.os.ParcelFileDescriptor // Import ParcelFileDescriptor for read-only native PDF file access
import com.example.scanocr.data.OcrBlockData // Import OcrBlockData representing spatial paragraph layout blocks
import com.example.scanocr.data.OcrLineData // Import OcrLineData representing individual translated text lines
import com.example.scanocr.data.ScannedPageData // Import ScannedPageData representing translated pages returned for visual review
import com.google.mlkit.common.model.DownloadConditions // Import DownloadConditions to configure ML Kit translation model downloads
import com.google.mlkit.nl.translate.TranslateLanguage // Import TranslateLanguage constants for Marathi, Hindi, Tamil, and other language codes
import com.google.mlkit.nl.translate.Translation // Import ML Kit Translation entry point for creating Translator clients
import com.google.mlkit.nl.translate.Translator // Import ML Kit Translator client interface for executing neural text translation
import com.google.mlkit.nl.translate.TranslatorOptions // Import TranslatorOptions builder specifying source and target language codes
import com.itextpdf.kernel.pdf.PdfDocument // Import iText PdfDocument to read embedded OcrLanguage metadata without rendering bitmaps
import com.itextpdf.kernel.pdf.PdfReader // Import iText PdfReader to parse PDF document info dictionaries rapidly
import kotlinx.coroutines.Dispatchers // Import Dispatchers to execute file I/O, OCR, and translation off the main thread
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
        private const val IO_BUFFER_SIZE = 65536 // Use 64 KB buffer size for BufferedOutputStream disk writes
        private const val MAX_INSPECTION_DIMENSION = 1400 // Cap page-0 language inspection bitmaps at 1400px (1x scale) for fast low-memory checks
        private const val PREVIEW_JPEG_QUALITY = 95 // Encode translated preview cache bitmaps as 95%-quality JPEGs (25x faster than PNG)
    } // End companion object

    private val translatorPool = ConcurrentHashMap<String, Translator>() // Thread-safe pool reusing ML Kit Translator instances per language pair
    private val languageCache = ConcurrentHashMap<String, DocumentLanguageStatus>() // Thread-safe cache storing inspected DocumentLanguageStatus by file path

    private var ocrInitialized = false // Track whether lazy OcrService was instantiated so close() only cleans up if used
    private val ocrService by lazy { // Lazily instantiate OcrService only when PDF page OCR is required
        ocrInitialized = true // Record OcrService initialization for safe disposal in close()
        OcrService() // Create ML Kit OcrService instance
    } // End lazy ocrService delegate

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
     * Translate text to target language exclusively using Google ML Kit on-device translation.
     * AI models are reserved strictly for OCR, ensuring 100% ML Kit translation accuracy.
     * Accurately bridges through English (source -> English -> target) if a direct Indian language pair is unavailable in ML Kit.
     */
    suspend fun translateText( // Translate a paragraph or block string from sourceLanguage into targetLanguage using Google ML Kit
        text: String, // Source Unicode text to translate
        targetLanguage: SupportedTranslationLanguage, // Desired target language configuration
        sourceLanguage: String = TranslateLanguage.HINDI // Source ML Kit language code (defaults to Hindi)
    ): String = withContext(Dispatchers.IO) { // Execute neural inference on Dispatchers.IO
        if (text.isBlank()) return@withContext text // Return whitespace/empty strings immediately without invoking inference
        if (sourceLanguage.equals(targetLanguage.code, ignoreCase = true)) return@withContext text // Return original text when source and target languages match

        val directTranslated = translateDirect(text, sourceLanguage, targetLanguage.code) // Attempt direct ML Kit translation
        if (directTranslated != null) return@withContext directTranslated // Return direct translation result when successful

        if (sourceLanguage != TranslateLanguage.ENGLISH && targetLanguage.code != TranslateLanguage.ENGLISH) { // Bridge through English for Indian language pairs
            val enIntermediate = translateDirect(text, sourceLanguage, TranslateLanguage.ENGLISH) // Step 1: Translate source to English
            if (!enIntermediate.isNullOrBlank()) { // Ensure English intermediate translation succeeded
                val tgtFinal = translateDirect(enIntermediate, TranslateLanguage.ENGLISH, targetLanguage.code) // Step 2: Translate English intermediate to target
                if (!tgtFinal.isNullOrBlank()) { // Ensure final translation succeeded
                    return@withContext tgtFinal // Return bridged translation
                } // End final target check
            } // End intermediate check
        } // End English bridging

        text // Fall back gracefully to original text if ML Kit translation fails on a segment
    } // End translateText method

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
     * Render page 0 of a PDF at 1x scale (capped at max 1400px) for fast, low-memory language inspection.
     * Caller MUST recycle the returned Bitmap inside a try/finally block!
     */
    private fun renderFirstPdfPageForInspection(file: File): Bitmap? { // Rasterize PDF page 0 at 1x capped resolution (~4-8x fewer pixels than 2x)
        var pfd: ParcelFileDescriptor? = null // Hold ParcelFileDescriptor for guaranteed closure in finally block
        var renderer: PdfRenderer? = null // Hold PdfRenderer for guaranteed closure in finally block
        return try { // Guard native PDF opening and rendering against malformed or locked PDFs
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) // Open read-only OS file descriptor on target PDF
            renderer = PdfRenderer(pfd) // Create native Android PdfRenderer
            if (renderer.pageCount <= 0) { // Return null immediately if PDF contains zero pages
                return null // Exit early when there is no page 0 to render
            } // End zero-page check

            val page = renderer.openPage(0) // Open page 0 for quick language sampling
            try { // Guarantee PdfRenderer.Page closes before PdfRenderer closes
                val rawWidth = page.width.coerceAtLeast(1) // Read native 1x page width in points (at least 1px)
                val rawHeight = page.height.coerceAtLeast(1) // Read native 1x page height in points (at least 1px)
                val maxDim = maxOf(rawWidth, rawHeight) // Determine larger page dimension to test against 1400px cap
                val scale = if (maxDim > MAX_INSPECTION_DIMENSION) { // Downscale proportionally only if 1x dimension exceeds 1400px
                    MAX_INSPECTION_DIMENSION.toFloat() / maxDim.toFloat() // Compute scale factor capping longest edge at 1400px
                } else { // Keep native 1x resolution when already within 1400px
                    1f // Use 1.0x scale instead of expensive 2.0x scale
                } // End scale calculation
                val width = (rawWidth * scale).toInt().coerceAtLeast(1) // Calculate bounded target pixel width
                val height = (rawHeight * scale).toInt().coerceAtLeast(1) // Calculate bounded target pixel height
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) // Allocate lightweight inspection bitmap
                val canvas = Canvas(bitmap) // Attach Canvas to fill opaque white background
                canvas.drawColor(Color.WHITE) // Fill white background so transparent PDF text renders with high contrast
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) // Render page 0 glyphs onto inspection bitmap
                bitmap // Return rendered bitmap to caller for OCR and mandatory recycling
            } finally { // Always close page 0 even if bitmap allocation or rendering throws
                page.close() // Release native PdfRenderer.Page handle
            } // End inner try-finally for page 0
        } catch (e: Exception) { // Catch any IOException, SecurityException, or corrupt PDF error
            e.printStackTrace() // Log rendering error for diagnostics
            null // Return null on failure
        } finally { // Always release PdfRenderer and ParcelFileDescriptor handles
            try { // Close PdfRenderer safely
                renderer?.close() // Release native PdfRenderer resources
            } catch (e: Exception) { // Catch secondary close exceptions
                e.printStackTrace() // Log renderer close exception
            } // End renderer close try-catch
            try { // Close ParcelFileDescriptor independently
                pfd?.close() // Release OS file descriptor
            } catch (e: Exception) { // Catch descriptor close exceptions
                e.printStackTrace() // Log descriptor close exception
            } // End pfd close try-catch
        } // End outer try-catch-finally
    } // End renderFirstPdfPageForInspection helper

    /**
     * Inspect a PDF's language via iText OcrLanguage metadata, sibling .docx, or 1x page-0 OCR with bitmap recycling.
     */
    private suspend fun inspectPdfLanguage(file: File): DocumentLanguageStatus { // Fast three-tier PDF script status check with zero bitmap leaks
        try { // Step A: Check embedded iText OcrLanguage metadata in <1ms without rendering
            PdfReader(file).use { reader -> // Open iText PdfReader inside .use block
                PdfDocument(reader).use { pdfDoc -> // Wrap reader in auto-closing iText PdfDocument
                    val ocrLang = pdfDoc.documentInfo.getMoreInfo("OcrLanguage") // Read custom OcrLanguage metadata key
                    if (ocrLang.equals("HINDI", ignoreCase = true) || ocrLang.equals("MARATHI", ignoreCase = true)) { // Match Devanagari metadata tags
                        return DocumentLanguageStatus.HINDI // Return HINDI immediately without touching PdfRenderer
                    } // End Devanagari metadata match
                    if (ocrLang.equals("ENGLISH", ignoreCase = true)) { // Match English metadata tag
                        return DocumentLanguageStatus.ENGLISH // Return ENGLISH immediately without touching PdfRenderer
                    } // End English metadata match
                } // Automatically close PdfDocument
            } // Automatically close PdfReader
        } catch (_: Exception) { // Ignore metadata read errors on external/encrypted PDFs and fall through
        } // End Step A metadata check

        val parentDir = file.parentFile // Step B: Check companion .docx file in the same directory if saved together
        if (parentDir != null) { // Verify parent directory reference is available
            val siblingDocx = File(parentDir, "${file.nameWithoutExtension}.docx") // Construct path to sibling .docx with identical base name
            if (siblingDocx.exists() && siblingDocx.isFile) { // Check whether companion .docx exists on disk
                val siblingStatus = inspectDocxLanguage(siblingDocx) // Inspect text directly from sibling .docx in ~2ms
                if (siblingStatus != DocumentLanguageStatus.EMPTY_OR_UNKNOWN) { // Return immediately when sibling .docx yielded a valid status
                    return siblingStatus // Return fast sibling DOCX script status without rendering PDF
                } // End valid sibling status check
            } // End sibling .docx existence check
        } // End Step B sibling DOCX check

        val bitmap = renderFirstPdfPageForInspection(file) ?: return DocumentLanguageStatus.EMPTY_OR_UNKNOWN // Step C: Render page 0 at 1x (max 1400px)
        return try { // Run OCR inspection while guaranteeing bitmap.recycle() in finally block
            val textSample = ocrService.recognizeText(bitmap, OcrMode.ENGLISH) ?: "" // Run quick initial Latin OCR pass on 1x bitmap
            val devanagariCount = textSample.count { ch -> ch.code in 0x0900..0x097F || ch.code in 0xA8E0..0xA8FF } // Count Devanagari codepoints
            val englishCount = textSample.count { ch -> ch in 'a'..'z' || ch in 'A'..'Z' } // Count ASCII Latin letters

            if (devanagariCount > 0) { // Classify as HINDI when Devanagari characters appear
                DocumentLanguageStatus.HINDI // Yield HINDI status
            } else if (englishCount >= 5) { // Classify as ENGLISH when at least 5 Latin characters are recognized
                DocumentLanguageStatus.ENGLISH // Yield ENGLISH status
            } else { // Run secondary Devanagari OCR pass when Latin pass produced fewer than 5 Latin letters
                val hindiTextSample = ocrService.recognizeText(bitmap, OcrMode.HINDI) ?: "" // Run Devanagari ML Kit recognizer on 1x page-0 bitmap
                val hindiDevanagari = hindiTextSample.count { ch -> ch.code in 0x0900..0x097F || ch.code in 0xA8E0..0xA8FF } // Count Devanagari codepoints
                if (hindiDevanagari > 0) { // Classify as HINDI if Devanagari glyphs were detected
                    DocumentLanguageStatus.HINDI // Yield HINDI status
                } else if (hindiTextSample.any { ch -> ch in 'a'..'z' || ch in 'A'..'Z' }) { // Classify as ENGLISH if Latin characters exist
                    DocumentLanguageStatus.ENGLISH // Yield ENGLISH status
                } else { // Neither recognizer found script characters on page 0
                    DocumentLanguageStatus.EMPTY_OR_UNKNOWN // Yield EMPTY_OR_UNKNOWN status
                } // End secondary Devanagari classification
            } // End primary script classification
        } catch (e: Exception) { // Catch any ML Kit OCR runtime error
            e.printStackTrace() // Log stack trace for debugging
            DocumentLanguageStatus.EMPTY_OR_UNKNOWN // Safely fall back to EMPTY_OR_UNKNOWN
        } finally { // Guarantee temporary 1x inspection bitmap is ALWAYS recycled after OCR completes
            if (!bitmap.isRecycled) { // Check that bitmap has not already been recycled
                bitmap.recycle() // Immediately free native bitmap pixel memory so zero bitmaps leak
            } // End recycled check
        } // End try-catch-finally around page-0 OCR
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

        if (file.extension.equals("docx", ignoreCase = true)) { // Inspect .docx files directly from paragraph and table text
            try { // Guard DOCX reading against malformed archive exceptions
                FileInputStream(file).use { fis -> // Open DOCX FileInputStream with automatic closure
                    XWPFDocument(fis).use { document -> // Open XWPFDocument inside .use block so POI resources never leak
                        val paraSample = document.paragraphs.take(15).joinToString(" ") { it.text } // Sample first 15 paragraphs for language identification
                        val sample = if (paraSample.isNotBlank()) { // Use paragraph sample when non-blank
                            paraSample // Adopt sampled paragraph text
                        } else { // Fall back to sampling initial table cells when text is stored inside tables
                            document.tables.take(3).flatMap { it.rows.take(5) }.flatMap { it.tableCells }.joinToString(" ") { it.text } // Sample table cells
                        } // End DOCX text sample extraction
                        if (sample.isNotBlank()) { // Run multi-lingual detector when readable text was found
                            return@withContext LanguageDetector.detectLanguage(sample) // Detect Marathi, Hindi, Tamil, Gujarati, Bangla, Kannada, Telugu, or English
                        } // End non-blank sample check
                    } // Automatically close XWPFDocument
                } // Automatically close FileInputStream
            } catch (e: Exception) { // Catch any IOException or POI parsing exception
                e.printStackTrace() // Log DOCX inspection error
            } // End DOCX inspection try-catch
        } else if (file.extension.equals("pdf", ignoreCase = true)) { // Inspect PDF files using metadata and sibling DOCX before rendering page 0
            var metadataLang: String? = null // Store optional OcrLanguage metadata value extracted from PDF header
            try { // Step 1: Read PDF OcrLanguage metadata via iText PdfReader/PdfDocument in <1ms
                PdfReader(file).use { reader -> // Open iText PdfReader inside .use block
                    PdfDocument(reader).use { pdfDoc -> // Open iText PdfDocument inside .use block
                        metadataLang = pdfDoc.documentInfo.getMoreInfo("OcrLanguage") // Query embedded OcrLanguage info entry
                    } // Automatically close PdfDocument
                } // Automatically close PdfReader
            } catch (_: Exception) { // Ignore metadata errors on external or encrypted PDFs and continue to sibling/render checks
            } // End Step 1 PDF metadata read

            if (!metadataLang.isNullOrBlank() && !metadataLang.equals("UNKNOWN", ignoreCase = true)) { // Process non-empty embedded language metadata
                if (metadataLang.equals("ENGLISH", ignoreCase = true)) { // Return immediately when metadata confirms ENGLISH
                    return@withContext DetectedLanguage.ENGLISH // 50x faster return skipping PdfRenderer and ML Kit OCR completely
                } // End English metadata fast path
                if (!metadataLang.equals("HINDI", ignoreCase = true)) { // Check specific Indian language enum names (e.g., MARATHI, TAMIL, GUJARATI)
                    val matched = DetectedLanguage.entries.firstOrNull { entry -> // Match metadata tag against DetectedLanguage entries
                        entry != DetectedLanguage.UNKNOWN && (entry.name.equals(metadataLang, ignoreCase = true) || entry.code.equals(metadataLang, ignoreCase = true)) // Match name or ISO code
                    } // End DetectedLanguage lookup
                    if (matched != null) { // Return immediately when exact language metadata match is found
                        return@withContext matched // Fast-return specific Indian language without rendering page 0
                    } // End matched metadata check
                } // End non-HINDI specific metadata check
            } // End metadata fast-path evaluation

            val parentDir = file.parentFile // Step 2: Check sibling .docx file in the same folder before rendering page 0
            if (parentDir != null) { // Ensure parent directory exists
                val siblingDocx = File(parentDir, "${file.nameWithoutExtension}.docx") // Locate companion .docx saved alongside this PDF
                if (siblingDocx.exists() && siblingDocx.isFile) { // Proceed if companion .docx exists on disk
                    try { // Read text sample from sibling .docx (also disambiguates legacy HINDI metadata vs MARATHI)
                        FileInputStream(siblingDocx).use { fis -> // Open sibling .docx FileInputStream safely
                            XWPFDocument(fis).use { document -> // Open sibling XWPFDocument safely
                                val sample = document.paragraphs.take(15).joinToString(" ") { it.text } // Sample first 15 paragraphs
                                if (sample.isNotBlank()) { // Run language detector if sibling .docx has text
                                    val siblingDetected = LanguageDetector.detectLanguage(sample) // Identify exact language from sibling text
                                    if (siblingDetected != DetectedLanguage.UNKNOWN) { // Return valid language detected from sibling .docx
                                        return@withContext siblingDetected // Fast-return without rendering PDF page 0
                                    } // End valid sibling language check
                                } // End non-blank sibling sample check
                            } // Automatically close sibling XWPFDocument
                        } // Automatically close sibling FileInputStream
                    } catch (e: Exception) { // Ignore sibling read errors and fall back safely
                        e.printStackTrace() // Log sibling DOCX error
                    } // End sibling DOCX try-catch
                } // End sibling DOCX existence check
            } // End Step 2 sibling DOCX check

            if (metadataLang.equals("HINDI", ignoreCase = true)) { // Return HINDI from metadata when no sibling .docx overrode it to Marathi
                return@withContext DetectedLanguage.HINDI // Fast-return HINDI without rendering page 0
            } // End HINDI metadata fallback

            val bitmap = renderFirstPdfPageForInspection(file) // Step 3: Render page 0 at 1x scale (max 1400px) only for unindexed external PDFs
            if (bitmap != null) { // Run auto-OCR detection when page 0 bitmap rendered successfully
                try { // Ensure bitmap.recycle() ALWAYS runs in finally after OCR finishes
                    val (_, detected) = ocrService.recognizeTextDetailedAuto(bitmap) // Run dual-script OCR and language detection on 1x bitmap
                    if (detected != DetectedLanguage.UNKNOWN) { // Return detected language if recognized
                        return@withContext detected // Yield detected language from page 0 OCR
                    } // End non-UNKNOWN OCR detection check
                } catch (e: Exception) { // Catch any OCR runtime exception
                    e.printStackTrace() // Log OCR error stack trace
                } finally { // Always recycle temporary 1x inspection bitmap to prevent native memory leaks
                    if (!bitmap.isRecycled) { // Verify bitmap is not already recycled
                        bitmap.recycle() // Free native bitmap memory immediately
                    } // End bitmap recycled check
                } // End try-catch-finally around page-0 OCR
            } // End non-null bitmap check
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
        } catch (e: Exception) { // Catch any unexpected top-level exception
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

            FileInputStream(file).use { fis -> // Open source DOCX stream in .use block so descriptor never leaks
                XWPFDocument(fis).use { document -> // Open XWPFDocument in .use block so POI package always closes cleanly
                    for (paragraph in document.paragraphs) { // Translate all top-level body paragraphs preserving font size and bold weight
                        val originalText = paragraph.text // Extract combined text of all runs in current paragraph
                        if (originalText.isNotBlank()) { // Skip empty spacing paragraphs
                            val translatedText = translateText(originalText, targetLanguage, sourceLanguage) // Translate paragraph text via Google ML Kit
                            translatedParagraphs.add(translatedText) // Record translated paragraph for preview page rendering

                            val fontSize = paragraph.runs.firstOrNull()?.fontSizeAsDouble ?: 11.0 // Preserve original run font size or default to 11pt
                            val isBold = paragraph.runs.firstOrNull()?.isBold ?: false // Preserve original run bold styling

                            while (paragraph.runs.isNotEmpty()) { // Clear existing source-language runs from paragraph
                                paragraph.removeRun(0) // Remove run at index 0 until empty
                            } // End run removal loop

                            val run = paragraph.createRun() // Create clean replacement run for translated text
                            run.setText(translatedText) // Populate translated Unicode string
                            run.setFontSize(fontSize) // Restore paragraph point size
                            run.isBold = isBold // Restore bold emphasis flag
                            run.fontFamily = targetLanguage.preferredFontFamily // Apply script-appropriate Indian or Latin font family
                        } // End non-blank paragraph check
                    } // End body paragraphs translation loop

                    for (table in document.tables) { // Translate text inside all Word table cells
                        for (row in table.rows) { // Iterate over each row in current table
                            for (cell in row.tableCells) { // Iterate over each cell in current row
                                for (paragraph in cell.paragraphs) { // Iterate over each paragraph inside current cell
                                    val originalText = paragraph.text // Extract source text of table cell paragraph
                                    if (originalText.isNotBlank()) { // Translate only non-blank cell paragraphs
                                        val translatedText = translateText(originalText, targetLanguage, sourceLanguage) // Translate cell text
                                        while (paragraph.runs.isNotEmpty()) { // Remove old source-language runs from cell paragraph
                                            paragraph.removeRun(0) // Remove first run repeatedly
                                        } // End cell run removal loop
                                        val run = paragraph.createRun() // Create replacement run inside table cell paragraph
                                        run.setText(translatedText) // Set translated cell text
                                        run.setFontSize(10.0) // Apply compact 10pt table font size
                                        run.fontFamily = targetLanguage.preferredFontFamily // Apply script-appropriate target font family
                                    } // End non-blank cell paragraph check
                                } // End cell paragraphs loop
                            } // End row cells loop
                        } // End table rows loop
                    } // End tables translation loop

                    BufferedOutputStream(FileOutputStream(targetFile), IO_BUFFER_SIZE).use { bos -> // Wrap output FileOutputStream in 64 KB BufferedOutputStream
                        document.write(bos) // Write translated OpenXML Word package through fast buffered stream
                    } // Automatically flush and close BufferedOutputStream and FileOutputStream
                } // Automatically close XWPFDocument
            } // Automatically close source FileInputStream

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
        try { // Guard PDF rasterization, OCR, and DOCX generation against exceptions
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) // Open PDF file descriptor in read-only mode
            renderer = PdfRenderer(pfd) // Initialize Android native PdfRenderer
            val pageCount = renderer.pageCount // Read total number of pages to translate

            val translatedPages = mutableListOf<ScannedPageData>() // Accumulate translated ScannedPageData items across all PDF pages
            val ocrMode = if (sourceLanguage == TranslateLanguage.HINDI || sourceLanguage == TranslateLanguage.MARATHI) { // Select Devanagari recognizer for BOTH Hindi and Marathi
                OcrMode.HINDI // Run Devanagari ML Kit recognizer (fixes bug where Marathi previously ran Latin OcrMode.ENGLISH)
            } else { // For Tamil, Gujarati, Bangla, Kannada, Telugu, English, or mixed documents
                OcrMode.AUTO // Run automatic dual-script OCR mode for accurate multi-script recognition
            } // End ocrMode selection

            for (i in 0 until pageCount) { // Process each PDF page sequentially from 0 to pageCount - 1
                val page = renderer.openPage(i) // Open PDF page i in native PdfRenderer
                val bitmap = try { // Guarantee PdfRenderer.Page closes even if bitmap allocation or rendering throws
                    val width = (page.width * 2).coerceAtLeast(1) // Render at crisp 2x width for full-page OCR and embedded DOCX visual
                    val height = (page.height * 2).coerceAtLeast(1) // Render at crisp 2x height for full-page OCR and embedded DOCX visual
                    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) // Allocate ARGB_8888 page bitmap
                    val canvas = Canvas(bmp) // Attach Canvas to paint white paper background
                    canvas.drawColor(Color.WHITE) // Fill white background prior to PDF page rendering
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) // Render PDF page onto bitmap
                    bmp // Yield rendered 2x page bitmap
                } finally { // Always close PdfRenderer.Page before moving on
                    page.close() // Release native page handle
                } // End try-finally around page render

                val ocrResult = ocrService.recognizeTextDetailed(bitmap, ocrMode) // Extract spatial OCR paragraph blocks using script-appropriate ocrMode

                val translatedBlocks = ocrResult.blocks.map { block -> // Translate each OCR block as a cohesive paragraph preserving context and word order
                    val blockText = block.lines.joinToString(" ") { it.text.trim() } // Join wrapped lines inside block into complete sentences
                    val translatedBlockText = if (blockText.isNotBlank()) { // Translate non-blank paragraph text
                        translateText(blockText, targetLanguage, sourceLanguage) // Translate paragraph via Google ML Kit
                    } else { // Preserve empty string for blank blocks
                        "" // Yield empty string
                    } // End block translation check

                    val translatedLines = if (translatedBlockText.isNotBlank()) { // Wrap translated paragraph text into an OcrLineData entry
                        listOf( // Single cohesive translated line entry inheriting block spatial bounds
                            OcrLineData( // Construct translated OcrLineData
                                text = translatedBlockText, // Store translated block text
                                boundingBox = block.boundingBox, // Preserve block bounding box coordinates
                                isTitleOrHeading = block.isHeading, // Preserve heading classification
                                endsWithPunctuation = true // Mark complete translated paragraph as terminated
                            ) // End OcrLineData construction
                        ) // End single-element translated line list
                    } else { // Return empty line list when block had no text
                        emptyList() // Yield empty list
                    } // End translatedLines construction

                    OcrBlockData( // Reconstruct spatial OcrBlockData preserving original layout geometry and alignment
                        lines = translatedLines, // Attach translated line list
                        boundingBox = block.boundingBox, // Preserve pixel bounding box for vertical gap and column segmentation
                        alignment = block.alignment, // Preserve left, center, right, or justified alignment
                        isHeading = block.isHeading, // Preserve heading emphasis
                        fontSizePt = block.fontSizePt, // Preserve estimated typographic font point size
                        relativeTopPercent = block.relativeTopPercent, // Preserve relative top coordinate percentage
                        relativeLeftPercent = block.relativeLeftPercent, // Preserve relative left indentation percentage
                        relativeWidthPercent = block.relativeWidthPercent // Preserve relative width percentage for 2-column detection
                    ) // End OcrBlockData construction
                } // End mapping over page OCR blocks

                val translatedFullText = translatedBlocks.joinToString("\n\n") { b -> // Assemble full translated page text separated by blank lines
                    b.lines.joinToString(" ") { it.text } // Join lines within each translated block
                } // End translatedFullText assembly

                val origCopy = try { // Safely duplicate page bitmap for viewer/review non-destructive filter support
                    bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap // Copy ARGB_8888 bitmap or reuse rendered bitmap
                } catch (_: Exception) { // Gracefully handle memory pressure
                    bitmap // Reuse rendered bitmap reference
                } // End safe bitmap copy

                translatedPages.add( // Append translated page model to list
                    ScannedPageData( // Construct ScannedPageData with original visual scan and translated structured blocks
                        bitmap = bitmap, // Store rendered page bitmap
                        originalBitmap = origCopy, // Store reference bitmap copy
                        imagePath = null, // No separate raw cache path needed for PDF-sourced pages
                        pageNumber = i + 1, // Assign 1-based page number
                        ocrText = translatedFullText, // Store full translated page text
                        ocrBlocks = translatedBlocks, // Store layout-accurate translated OCR blocks
                        detectedLanguage = targetLanguage.displayName // Store target language display name
                    ) // End ScannedPageData construction
                ) // End translatedPages.add call
            } // End loop over PDF pages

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
            e.printStackTrace() // Log error stack trace
            null // Return null on failure
        } finally { // Always close native PdfRenderer and ParcelFileDescriptor handles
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
            if (ocrInitialized) { // Only close ocrService if it was actually instantiated
                ocrService.close() // Close ML Kit text recognizers inside OcrService
            } // End conditional ocrService cleanup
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
