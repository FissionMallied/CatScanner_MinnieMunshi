package com.example.scanocr.ocr // Dedicated Tesseract 5 + Leptonica + DocLayout-YOLO OCR engine package

import android.content.Context // Application context for unpacking bundled tessdata assets
import android.graphics.Bitmap // Android Bitmap buffer
import android.graphics.Canvas // Quiet-zone framing and scaling
import android.graphics.Color // Quiet-zone white background fill
import android.graphics.Paint // Anti-aliased filtered scaling
import android.graphics.Rect // Pixel bounding boxes
import android.os.Environment // Optional user-supplied tessdata_best discovery in Downloads/ScanOCR_Models
import android.util.Log // Diagnostics logging
import com.example.scanocr.DetectedLanguage // Detected script/language enum
import com.example.scanocr.LanguageDetector // Script + lexical language identification
import com.example.scanocr.OcrResult // Structured OCR result model
import com.example.scanocr.TypographyEstimator // Real PDF-point typography & printable-frame calibration
import com.example.scanocr.conversion.CellMergeSpan // Merged cell span metadata
import com.example.scanocr.conversion.IndicDocLayoutEngine // Phase 3 DocLayout-YOLO ONNX layout engine
import com.example.scanocr.conversion.IndicOrthographicCorrector // Orthographic, PAN/GSTIN & Indian currency normalizer
import com.example.scanocr.conversion.LayoutBoundingBox // Neural layout region box
import com.example.scanocr.conversion.OpenCvTableAndFigureDetector // Physical ruled table grid detector
import com.example.scanocr.conversion.PageLayoutModel // Spatial overlap & figure helpers
import com.example.scanocr.conversion.RuledTableGrid // Physical ruled table coordinates
import com.example.scanocr.data.OcrBlockData // Spatial paragraph block model
import com.example.scanocr.data.OcrLineData // Spatial line model
import com.example.scanocr.data.OcrWordData // Word-level confidence & bounding box model
import com.example.scanocr.data.TextAlignmentType // Paragraph alignment enum
import com.googlecode.leptonica.android.AdaptiveMap // Leptonica morphological shadow flattening & contrast norm
import com.googlecode.leptonica.android.Binarize // Leptonica Otsu & Sauvola adaptive binarization
import com.googlecode.leptonica.android.Convert // Leptonica 8-bit grayscale conversion
import com.googlecode.leptonica.android.Enhance // Leptonica unsharp masking
import com.googlecode.leptonica.android.Pix // Native Leptonica image container
import com.googlecode.leptonica.android.ReadFile // Bitmap -> Leptonica Pix loader
import com.googlecode.leptonica.android.Skew // Native Leptonica differential-shear skew estimator
import com.googlecode.leptonica.android.WriteFile // Leptonica Pix -> Bitmap exporter
import com.googlecode.tesseract.android.ResultIterator // Hierarchical Block/Line/Word Tesseract iterator
import com.googlecode.tesseract.android.TessBaseAPI // Tesseract 5 LSTM C++ JNI wrapper (16 KB aligned)
import kotlinx.coroutines.Dispatchers // CPU/IO background dispatchers
import kotlinx.coroutines.sync.Mutex // Thread-safety guard around non-reentrant TessBaseAPI instances
import kotlinx.coroutines.sync.withLock // Coroutine-friendly lock scope
import kotlinx.coroutines.withContext // Dispatcher offload
import java.io.File // Filesystem tessdata root
import java.io.FileOutputStream // Unpacking asset traineddata to app storage
import kotlin.math.abs // Skew & tolerance comparisons
import kotlin.math.max // Clamping guards
import kotlin.math.min // Clamping guards

/**
 * Pure-JVM deterministic voting and validation logic shared by **Option 4 (Hybrid ML Kit +
 * Tesseract Targeted Verification)** and **Option 1+2 (Pure Tesseract + Leptonica + DocLayout-YOLO)**.
 * 100% unit-testable on host JVM without Android native libraries.
 */
object TesseractVotingMath { // Pure-JVM Tesseract crop voting & anti-truncation guards

    /**
     * Decides whether a Tesseract 5 LSTM line hypothesis ([tessText], [tessConf]) should replace
     * an existing Google ML Kit line ([mlText], [mlConf]) during **Option 4 Targeted Verification**.
     *
     * Guards strictly against:
     * - Character or digit truncation (e.g., dropping `'/'` in `"9/29"` or clipping a 15-char GSTIN)
     * - Script hallucination (replacing Devanagari text with random Latin punctuation or vice versa)
     * - Low-confidence noisy replacements (`tessConf < 0.62f`)
     */
    fun shouldAcceptTesseractLineUpgrade(
        mlText: String,
        mlConf: Float,
        tessText: String,
        tessConf: Float,
        isIndicPrimary: Boolean
    ): Boolean {
        val oldClean = mlText.trim()
        val newClean = tessText.trim()
        if (newClean.isEmpty() || newClean == oldClean) return false
        if (tessConf < 0.62f) return false

        val oldAlnum = oldClean.count { it.isLetterOrDigit() }
        val newAlnum = newClean.count { it.isLetterOrDigit() }
        if (newAlnum < 2) return false

        val oldDigits = oldClean.count { it.isDigit() }
        val newDigits = newClean.count { it.isDigit() }
        if (oldClean.contains('/') && !newClean.contains('/') && mlConf >= 0.55f) return false
        if (mlConf >= 0.58f) {
            if (oldAlnum >= 6 && newAlnum < oldAlnum - 1) return false
            if (oldDigits >= 3 && newDigits < oldDigits) return false
        }

        // Prevent cross-script garbage when original clearly has Devanagari words
        val oldDeva = oldClean.count { it.code in 0x0900..0x097F }
        val newDeva = newClean.count { it.code in 0x0900..0x097F }
        if (isIndicPrimary && oldDeva >= 4 && newDeva == 0 && mlConf >= 0.50f) return false

        // Reject excessive non-alphanumeric symbol garbage from noisy crops
        val newSymRatio = newClean.count { !it.isLetterOrDigit() && !it.isWhitespace() && it !in ".,:-/()₹%।&" }.toFloat() /
            newClean.length.coerceAtLeast(1).toFloat()
        if (newSymRatio > 0.25f) return false

        val oldScore = MlKitGeometryMath.scoreLineHypothesis(oldClean, mlConf)
        val newScore = MlKitGeometryMath.scoreLineHypothesis(newClean, tessConf)
        return newScore >= oldScore + 0.045f
    } // Close shouldAcceptTesseractLineUpgrade

    /**
     * Decides whether a Tesseract 5 numeric/ID/date/PAN/GSTIN verification result should patch
     * a suspect word token in **Stage 5B**.
     */
    fun shouldAcceptTesseractNumericToken(
        originalToken: String,
        originalConf: Float,
        tessRawText: String,
        tessConf: Float
    ): String? {
        if (tessConf < 0.68f) return null
        val extracted = NumericCitationVerifier.extractBestNumericToken(originalToken, tessRawText) ?: return null
        if (extracted == originalToken) return null
        // Require a genuine confidence margin over ML Kit's original word confidence
        return if (tessConf >= originalConf + 0.06f) extracted else null
    } // Close shouldAcceptTesseractNumericToken

    /**
     * Builds a safe Tesseract `tessedit_char_whitelist` tailored strictly to the character class of
     * [suspectToken] (digits/currency/dates vs uppercase statutory alphanumeric IDs like PAN/GSTIN).
     * Returns `null` when the token contains Indic characters or mixed free text.
     */
    fun buildNumericWhitelistForToken(suspectToken: String): String? {
        val t = suspectToken.trim()
        if (t.isEmpty() || t.any { it.code > 0x007F && it != '₹' }) return null
        val hasLetters = t.any { it.isLetter() }
        return if (hasLetters) {
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz-/:.,"
        } else {
            "0123456789.,-/:%₹"
        }
    } // Close buildNumericWhitelistForToken

    /**
     * Computes physical cell crop rectangles for a [RuledTableGrid], expanding merged [CellMergeSpan]
     * regions so merged cells are OCR'd once as a single intact box and covered sub-cells are skipped.
     */
    fun computeTableCellBoxes(grid: RuledTableGrid, insetPx: Int = 3): List<BoxBounds> {
        val ys = grid.horizontalYs.sorted()
        val xs = grid.verticalXs.sorted()
        if (ys.size < 2 || xs.size < 2) return emptyList()
        val numRows = ys.size - 1
        val numCols = xs.size - 1

        val mergeOrigin = HashMap<Pair<Int, Int>, CellMergeSpan>()
        val covered = HashSet<Pair<Int, Int>>()
        for (span in grid.cellMerges) {
            mergeOrigin[Pair(span.row, span.col)] = span
            for (dr in 0 until span.rowSpan) {
                for (dc in 0 until span.colSpan) {
                    if (dr == 0 && dc == 0) continue
                    covered.add(Pair(span.row + dr, span.col + dc))
                }
            }
        }

        val out = ArrayList<BoxBounds>(numRows * numCols)
        for (r in 0 until numRows) {
            for (c in 0 until numCols) {
                if (Pair(r, c) in covered) continue
                val span = mergeOrigin[Pair(r, c)]
                val rEnd = (r + (span?.rowSpan ?: 1)).coerceAtMost(numRows)
                val cEnd = (c + (span?.colSpan ?: 1)).coerceAtMost(numCols)
                val l = xs[c] + insetPx
                val t = ys[r] + insetPx
                val ri = xs[cEnd] - insetPx
                val bo = ys[rEnd] - insetPx
                if (ri - l >= 10 && bo - t >= 10) {
                    out.add(BoxBounds(l, t, ri, bo))
                }
            }
        }
        return out
    } // Close computeTableCellBoxes
} // Close TesseractVotingMath

/**
 * **Tesseract 5 LSTM + Leptonica + DocLayout-YOLO On-Device OCR Engine** (`tesseract4android:4.9.0`,
 * Android 15+ 16 KB ELF aligned).
 *
 * Powers BOTH:
 * 1. **Option 4 — Hybrid ML Kit + Tesseract Targeted Verification** (`verifyLineCrop`,
 *    `verifyNumericWordCrop`, `recognizeMissedZoneCrop`): re-verifies low-confidence lines,
 *    numeric/date/PAN/GSTIN/currency tokens, and faint missed zones inside `MlKitDocumentOcrEngine`.
 * 2. **Option 1 + Option 2 — Pure Tesseract + Leptonica + DocLayout-YOLO** (`recognizePagePureTesseract`):
 *    100% Tesseract OCR (zero Google ML Kit OCR calls!), combining Leptonica shadow flattening &
 *    skew estimation (`AdaptiveMap.backgroundNormMorph`, `Skew.findSkew`, `Enhance.unsharpMasking`),
 *    DocLayout-YOLO ONNX / ruled-grid layout-first segmentation, and **per-table-cell Tesseract OCR**
 *    (`PSM_SINGLE_BLOCK` / `PSM_SINGLE_LINE`) so multi-column invoices and court tables are never
 *    scrambled by raw full-page `PSM_AUTO`.
 */
class TesseractOcrEngine private constructor(private val appContext: Context) : AutoCloseable {

    companion object {
        private const val TAG = "TesseractOcr"
        private const val ASSET_TESSDATA_DIR = "tessdata"
        private val BUNDLED_LANGUAGES = listOf("eng", "hin")

        @Volatile
        private var sharedInstance: TesseractOcrEngine? = null

        fun getInstance(context: Context): TesseractOcrEngine {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: TesseractOcrEngine(context.applicationContext).also {
                    sharedInstance = it
                }
            }
        }
    }

    private val apiMutex = Mutex()
    private val cachedApis = HashMap<String, TessBaseAPI>()
    @Volatile
    private var preparedRootDir: File? = null

    /**
     * Unpacks bundled `assets/tessdata/{lang}.traineddata` into app-private `filesDir/tesseract/tessdata`
     * (and prefers any user-supplied larger `tessdata_best` file placed in `ScanOCR_Models/tessdata`).
     */
    private fun ensureTessdataRoot(): File? {
        preparedRootDir?.let { existing ->
            val eng = File(existing, "tessdata/eng.traineddata")
            if (eng.exists() && eng.length() > 100_000L) return existing
        }
        return try {
            val rootDir = File(appContext.filesDir, "tesseract")
            val tessDir = File(rootDir, "tessdata")
            if (!tessDir.exists()) tessDir.mkdirs()

            val externalBestDirs = listOfNotNull(
                File(appContext.filesDir, "models/tessdata"),
                appContext.getExternalFilesDir(null)?.let { File(it, "models/tessdata") },
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)?.let { File(it, "ScanOCR_Models/tessdata") }
            )

            for (lang in BUNDLED_LANGUAGES) {
                val fileName = "$lang.traineddata"
                val targetFile = File(tessDir, fileName)

                // Prefer user-installed tessdata_best if readable (guarded against Android 11+ Scoped Storage EACCES!)
                var installedFromExternal = false
                try {
                    val userBest = externalBestDirs.map { File(it, fileName) }
                        .firstOrNull { it.exists() && it.canRead() && it.length() > 500_000L }
                    if (userBest != null && (!targetFile.exists() || userBest.length() > targetFile.length())) {
                        val tmpBest = File(tessDir, "$fileName.tmp")
                        userBest.inputStream().use { input ->
                            FileOutputStream(tmpBest).use { output -> input.copyTo(output) }
                        }
                        if (tmpBest.exists() && tmpBest.length() > 500_000L) {
                            if (targetFile.exists()) targetFile.delete()
                            if (!tmpBest.renameTo(targetFile)) {
                                tmpBest.copyTo(targetFile, overwrite = true)
                                tmpBest.delete()
                            }
                            Log.i(TAG, "Installed external tessdata_best: $fileName (${targetFile.length()} B)")
                            installedFromExternal = true
                        } else {
                            tmpBest.delete()
                        }
                    }
                } catch (extErr: Throwable) {
                    Log.w(TAG, "Skipping unreadable external tessdata ($fileName): ${extErr.message}")
                }
                if (installedFromExternal) continue

                if (!targetFile.exists() || targetFile.length() < 100_000L) {
                    appContext.assets.open("$ASSET_TESSDATA_DIR/$fileName").use { input ->
                        FileOutputStream(targetFile).use { output -> input.copyTo(output) }
                    }
                    Log.i(TAG, "Unpacked bundled tessdata: $fileName (${targetFile.length()} B)")
                }
            }
            preparedRootDir = rootDir
            rootDir
        } catch (t: Throwable) {
            Log.w(TAG, "Failed preparing tessdata directory: ${t.message}")
            null
        }
    } // Close ensureTessdataRoot

    /**
     * Returns an initialized, cached [TessBaseAPI] for [langSpec] (`"eng"`, `"hin"`, or `"hin+eng"`).
     * Caller MUST hold [apiMutex].
     */
    private fun getOrInitApiLocked(langSpec: String): TessBaseAPI? {
        cachedApis[langSpec]?.let { return it }
        val rootDir = ensureTessdataRoot() ?: return null
        val requestedLangs = langSpec.split("+").filter { it.isNotBlank() }
        val availableLangs = requestedLangs.filter { lang ->
            val f = File(rootDir, "tessdata/$lang.traineddata")
            f.exists() && f.length() > 100_000L
        }
        val effectiveSpec = availableLangs.joinToString("+").ifBlank { return null }
        cachedApis[effectiveSpec]?.let { return it }

        val api = try {
            TessBaseAPI()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to instantiate native TessBaseAPI: ${t.message}", t)
            return null
        }
        val ok = try {
            api.init(rootDir.absolutePath, effectiveSpec, TessBaseAPI.OEM_LSTM_ONLY)
        } catch (t: Throwable) {
            Log.w(TAG, "TessBaseAPI.init($effectiveSpec) failed: ${t.message}")
            false
        }
        if (!ok) {
            try { api.recycle() } catch (_: Throwable) {}
            return null
        }
        api.setVariable("user_defined_dpi", "300")
        api.setVariable("preserve_interword_spaces", "1")
        cachedApis[effectiveSpec] = api
        Log.i(TAG, "Initialized Tesseract 5 LSTM engine for '$effectiveSpec'")
        return api
    } // Close getOrInitApiLocked

    // =========================================================================
    // Option 4: Targeted Crop Verification APIs (called by MlKitDocumentOcrEngine)
    // =========================================================================

    /**
     * Runs Tesseract 5 LSTM (`PSM_SINGLE_LINE`) on an already-conditioned 2x line crop to verify
     * or upgrade a low-confidence Google ML Kit line.
     */
    suspend fun verifyLineCrop(
        cropBitmap: Bitmap,
        isIndicPrimary: Boolean,
        allowBilingualFallback: Boolean = true
    ): Triple<String, Float, List<OcrWordData>>? = withContext(Dispatchers.Default) {
        if (cropBitmap.isRecycled || cropBitmap.width < 12 || cropBitmap.height < 8) return@withContext null
        val langSpec = when {
            isIndicPrimary && allowBilingualFallback -> "hin+eng"
            isIndicPrimary -> "hin"
            else -> "eng"
        }
        runSingleCropRecognition(
            cropBitmap = cropBitmap,
            langSpec = langSpec,
            psm = TessBaseAPI.PageSegMode.PSM_SINGLE_LINE,
            whitelist = null
        )
    } // Close verifyLineCrop

    /**
     * Runs Tesseract 5 LSTM with an optional strict character whitelist on a 96px zoomed numeric,
     * date, PAN, GSTIN, or currency crop for Stage 5B verification.
     */
    suspend fun verifyNumericWordCrop(
        cropBitmap: Bitmap,
        suspectToken: String,
        isIndicPrimary: Boolean
    ): Pair<String, Float>? = withContext(Dispatchers.Default) {
        if (cropBitmap.isRecycled || cropBitmap.width < 10 || cropBitmap.height < 8) return@withContext null
        val whitelist = TesseractVotingMath.buildNumericWhitelistForToken(suspectToken)
        val langSpec = if (whitelist != null || !isIndicPrimary) "eng" else "hin+eng"
        val res = runSingleCropRecognition(
            cropBitmap = cropBitmap,
            langSpec = langSpec,
            psm = TessBaseAPI.PageSegMode.PSM_SINGLE_LINE,
            whitelist = whitelist
        ) ?: return@withContext null
        Pair(res.first, res.second)
    } // Close verifyNumericWordCrop

    /**
     * Runs Tesseract 5 LSTM on an un-boxed faint missed-ink zone (Stage 5C recovery).
     */
    suspend fun recognizeMissedZoneCrop(
        cropBitmap: Bitmap,
        isIndicPrimary: Boolean
    ): Triple<String, Float, List<OcrWordData>>? = withContext(Dispatchers.Default) {
        if (cropBitmap.isRecycled || cropBitmap.width < 12 || cropBitmap.height < 8) return@withContext null
        val langSpec = if (isIndicPrimary) "hin+eng" else "eng"
        runSingleCropRecognition(
            cropBitmap = cropBitmap,
            langSpec = langSpec,
            psm = TessBaseAPI.PageSegMode.PSM_SINGLE_LINE,
            whitelist = null
        )
    } // Close recognizeMissedZoneCrop

    private suspend fun runSingleCropRecognition(
        cropBitmap: Bitmap,
        langSpec: String,
        psm: Int,
        whitelist: String?
    ): Triple<String, Float, List<OcrWordData>>? {
        val soft = ensureSoftwareArgb(cropBitmap)
        return try {
            apiMutex.withLock {
                val api = getOrInitApiLocked(langSpec) ?: return@withLock null
                try {
                    api.setPageSegMode(psm)
                    api.setVariable("tessedit_char_whitelist", whitelist ?: "")
                    api.setImage(soft)
                    val rawText = api.getUTF8Text()?.trim().orEmpty()
                    if (rawText.isEmpty()) return@withLock null
                    val words = extractWordsFromCurrentResultLocked(api, offsetX = 0, offsetY = 0)
                    val meanConf = if (words.isNotEmpty()) {
                        words.map { it.confidence }.average().toFloat()
                    } else {
                        (api.meanConfidence() / 100f).coerceIn(0f, 1f)
                    }
                    val joined = if (words.isNotEmpty()) {
                        words.joinToString(" ") { it.text }.trim()
                    } else {
                        rawText.replace(Regex("\\s+"), " ").trim()
                    }
                    if (joined.isEmpty()) null else Triple(joined, meanConf, words)
                } finally {
                    if (whitelist != null) {
                        try { api.setVariable("tessedit_char_whitelist", "") } catch (_: Throwable) {}
                    }
                    try { api.clear() } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Tesseract crop recognition failed: ${t.message}")
            null
        } finally {
            if (soft !== cropBitmap && !soft.isRecycled) soft.recycle()
        }
    } // Close runSingleCropRecognition

    // =========================================================================
    // Option 1 + Option 2: Pure Tesseract + Leptonica + DocLayout-YOLO Engine
    // =========================================================================

    /**
     * **Option 1 + Option 2 — Pure Tesseract + Leptonica + DocLayout-YOLO** (100% Tesseract OCR,
     * ZERO Google ML Kit OCR calls):
     * 1. Auto-crops dark desk/camera borders (preserving OpenCV conditioning) and runs **Leptonica**
     *    skew estimation (`Skew.findSkew` on Otsu binary Pix) + deskew.
     * 2. Runs **Leptonica** illumination normalization (`AdaptiveMap.backgroundNormMorph`) + gentle
     *    unsharp sharpening (`Enhance.unsharpMasking`).
     * 3. Detects physical ruled tables (`OpenCvTableAndFigureDetector.detectRuledTables`) and optional
     *    **DocLayout-YOLO ONNX** neural regions (`layoutEngine`) layout-first.
     * 4. Runs Tesseract 5 LSTM full-page recognition (`PSM_AUTO`, auto-selecting `"hin+eng"` vs `"eng"`),
     *    **AND** performs **Option 2 per-table-cell Tesseract recognition** (`PSM_SINGLE_BLOCK` /
     *    `PSM_SINGLE_LINE` on every populated physical table cell) so multi-column invoices and court
     *    tables keep crisp cell alignment without full-page `PSM_AUTO` column scrambling!
     */
    suspend fun recognizePagePureTesseract(
        rawBitmap: Bitmap,
        pageWidthPt: Float = if (rawBitmap.width > rawBitmap.height) 842f else 595f,
        layoutEngine: IndicDocLayoutEngine? = null,
        allowAlignment: Boolean = true
    ): MlKitPageRecognitionResult = withContext(Dispatchers.Default) {
        // 1. Optional alignment: paper-border crop + Leptonica Skew.findSkew deskew
        val paperBitmap = if (allowAlignment) {
            MlKitImageConditioner.autoCropPaperBorder(rawBitmap)
        } else {
            rawBitmap
        }
        val (workingBitmap, appliedDeskew) = if (allowAlignment) {
            estimateAndDeskewWithLeptonica(paperBitmap)
        } else {
            Pair(paperBitmap, 0f)
        }
        if (allowAlignment && paperBitmap !== rawBitmap && workingBitmap !== paperBitmap && !paperBitmap.isRecycled) {
            paperBitmap.recycle()
        }

        // 2. Leptonica illumination flattening + unsharp polish for Tesseract 5 LSTM
        val leptonicaBmp = prepareBitmapWithLeptonica(workingBitmap)
        var tesseractCellsAttempted = 0
        var tesseractCellsAccepted = 0

        try {
            // 3. Layout-first detection: physical ruled table grids (+ DocLayout-YOLO ONNX when ready)
            val ruledGrids = OpenCvTableAndFigureDetector.detectRuledTables(workingBitmap)
            val neuralBoxes: List<LayoutBoundingBox> = if (layoutEngine != null && layoutEngine.isModelReady) {
                try {
                    layoutEngine.detectLayout(workingBitmap, ocrBlocks = emptyList(), precomputedRuledGrids = ruledGrids)
                } catch (_: Throwable) {
                    emptyList()
                }
            } else {
                emptyList()
            }

            // 4. Full-page Tesseract 5 LSTM pass (hin+eng first to detect script; refine with pure eng on Latin pages)
            var fullPageBlocks = runFullPageTesseract(
                conditionedBmp = leptonicaBmp,
                langSpec = "hin+eng",
                pageWidthPt = pageWidthPt,
                targetW = workingBitmap.width,
                targetH = workingBitmap.height
            )
            val probeText = fullPageBlocks.joinToString(" ") { b -> b.lines.joinToString(" ") { it.text } }
            val devaChars = probeText.count { it.code in 0x0900..0x097F }
            val latinChars = probeText.count { it.code in 0x0041..0x005A || it.code in 0x0061..0x007A }
            val isIndicPrimary = devaChars >= 8 && devaChars >= latinChars * 0.30
            val activeLangSpec = if (isIndicPrimary) "hin+eng" else "eng"
            var passesRun = 1

            if (!isIndicPrimary && latinChars >= 12) {
                val engBlocks = runFullPageTesseract(
                    conditionedBmp = leptonicaBmp,
                    langSpec = "eng",
                    pageWidthPt = pageWidthPt,
                    targetW = workingBitmap.width,
                    targetH = workingBitmap.height
                )
                passesRun++
                if (engBlocks.isNotEmpty()) {
                    fullPageBlocks = engBlocks
                }
            }

            // 5. Option 2 — Layout-First Per-Table-Cell Tesseract Recognition!
            // Replaces scrambled full-page PSM_AUTO text inside ruled tables with clean per-cell OCR,
            // falling back to full-page lines for any cell where per-cell OCR returned blank/low-conf!
            val refinedGrids = PageLayoutModel.expandCurledTableRightEdges(ruledGrids, fullPageBlocks, workingBitmap.width)
            val cellBlocks = mutableListOf<OcrBlockData>()
            val replacedTableBounds = mutableListOf<BoxBounds>()
            for (grid in refinedGrids) {
                val gBounds = BoxBounds(grid.left, grid.top, grid.right, grid.bottom)
                val cellBoxes = TesseractVotingMath.computeTableCellBoxes(grid, insetPx = 7)
                if (cellBoxes.size < 2 || cellBoxes.size > 140) continue
                val gridCellResults = mutableListOf<OcrBlockData>()
                for (cellBox in cellBoxes) {
                    val existingCellLines = fullPageBlocks.flatMap { it.lines }.filter { ln ->
                        val lb = ln.boxBounds ?: return@filter false
                        lb.centerX in cellBox.left.toFloat()..cellBox.right.toFloat() &&
                            lb.centerY in cellBox.top.toFloat()..cellBox.bottom.toFloat()
                    }
                    val existingMeanConf = if (existingCellLines.isNotEmpty()) {
                        existingCellLines.map { it.confidence }.average().toFloat()
                    } else 0f

                    // Preserve crisp already-aligned high-confidence full-page lines inside clean cells;
                    // run per-cell Tesseract crop OCR whenever cell is empty, weak (<0.85), or spans multiple cols!
                    val existingSpansOutside = existingCellLines.any { ln ->
                        val lb = ln.boxBounds!!
                        lb.left < cellBox.left - 18 || lb.right > cellBox.right + 18
                    }
                    if (existingCellLines.isNotEmpty() && !existingSpansOutside && existingMeanConf >= 0.84f) {
                        val bRect = Rect(
                            existingCellLines.minOf { it.boundingBox?.left ?: cellBox.left },
                            existingCellLines.minOf { it.boundingBox?.top ?: cellBox.top },
                            existingCellLines.maxOf { it.boundingBox?.right ?: cellBox.right },
                            existingCellLines.maxOf { it.boundingBox?.bottom ?: cellBox.bottom }
                        )
                        gridCellResults.add(
                            OcrBlockData(
                                lines = existingCellLines,
                                boundingBox = bRect,
                                alignment = TextAlignmentType.LEFT,
                                isHeading = false,
                                fontSizePt = 10,
                                relativeTopPercent = bRect.top / workingBitmap.height.coerceAtLeast(1).toFloat(),
                                relativeLeftPercent = bRect.left / workingBitmap.width.coerceAtLeast(1).toFloat(),
                                relativeWidthPercent = bRect.width() / workingBitmap.width.coerceAtLeast(1).toFloat()
                            )
                        )
                        continue
                    }

                    if (!hasSufficientCellInk(leptonicaBmp, cellBox)) continue
                    tesseractCellsAttempted++
                    val recognizedCell = recognizeRegionCropWithTesseract(
                        sourceBmp = leptonicaBmp,
                        region = cellBox,
                        langSpec = activeLangSpec,
                        pageWidthPt = pageWidthPt,
                        pageW = workingBitmap.width,
                        pageH = workingBitmap.height,
                        engineSource = OcrEngineSource.TESSERACT_TABLE_CELL
                    )
                    val cellConf = recognizedCell?.lines?.map { it.confidence }?.average()?.toFloat() ?: 0f
                    if (recognizedCell != null && (existingCellLines.isEmpty() || existingSpansOutside || cellConf >= existingMeanConf)) {
                        tesseractCellsAccepted++
                        gridCellResults.add(recognizedCell)
                    } else if (existingCellLines.isNotEmpty()) {
                        val bRect = Rect(
                            existingCellLines.minOf { it.boundingBox?.left ?: cellBox.left },
                            existingCellLines.minOf { it.boundingBox?.top ?: cellBox.top },
                            existingCellLines.maxOf { it.boundingBox?.right ?: cellBox.right },
                            existingCellLines.maxOf { it.boundingBox?.bottom ?: cellBox.bottom }
                        )
                        gridCellResults.add(
                            OcrBlockData(
                                lines = existingCellLines,
                                boundingBox = bRect,
                                alignment = TextAlignmentType.LEFT,
                                isHeading = false,
                                fontSizePt = 10,
                                relativeTopPercent = bRect.top / workingBitmap.height.coerceAtLeast(1).toFloat(),
                                relativeLeftPercent = bRect.left / workingBitmap.width.coerceAtLeast(1).toFloat(),
                                relativeWidthPercent = bRect.width() / workingBitmap.width.coerceAtLeast(1).toFloat()
                            )
                        )
                    }
                }
                if (gridCellResults.isNotEmpty()) {
                    cellBlocks.addAll(gridCellResults)
                    replacedTableBounds.add(gBounds)
                }
            }

            // Keep non-table full-page blocks + inject clean per-cell table blocks
            val combinedBlocks = if (replacedTableBounds.isNotEmpty()) {
                val outsideTable = fullPageBlocks.mapNotNull { blk ->
                    val keptLines = blk.lines.filter { ln ->
                        val lb = ln.boxBounds ?: return@filter true
                        replacedTableBounds.none { tb ->
                            lb.centerX in tb.left.toFloat()..tb.right.toFloat() &&
                                lb.centerY in tb.top.toFloat()..tb.bottom.toFloat()
                        }
                    }
                    if (keptLines.isEmpty()) null else blk.copy(lines = keptLines)
                }
                (outsideTable + cellBlocks).sortedWith(compareBy<OcrBlockData> { it.boxBounds?.top ?: 0 }.thenBy { it.boxBounds?.left ?: 0 })
            } else {
                fullPageBlocks
            }.toMutableList()

            // 6. DocLayout-YOLO region recovery: if neural layout detected a text/heading region that
            // full-page PSM_AUTO missed completely, crop that neural box and recognize with Tesseract!
            if (neuralBoxes.isNotEmpty()) {
                val existingLineBounds = combinedBlocks.flatMap { it.lines }.mapNotNull { it.boxBounds }
                for (nb in neuralBoxes) {
                    if (nb.category.isTableClass || PageLayoutModel.isVisualFigureCategory(nb.category)) continue
                    val nBox = nb.toBoxBounds()
                    val alreadyHasText = existingLineBounds.any { eb ->
                        PageLayoutModel.intersectionOverMinArea(eb, nBox) >= 0.25f
                    }
                    if (!alreadyHasText && hasSufficientCellInk(leptonicaBmp, nBox)) {
                        tesseractCellsAttempted++
                        val rec = recognizeRegionCropWithTesseract(
                            sourceBmp = leptonicaBmp,
                            region = nBox,
                            langSpec = activeLangSpec,
                            pageWidthPt = pageWidthPt,
                            pageW = workingBitmap.width,
                            pageH = workingBitmap.height,
                            engineSource = OcrEngineSource.TESSERACT_FULL_PAGE
                        )
                        if (rec != null) {
                            tesseractCellsAccepted++
                            combinedBlocks.add(rec)
                        }
                    }
                }
            }

            // 7. Deduplicate, reconcile PAN/GSTIN & Indian currency/GST, calibrate alignment & ink styling
            val deduped = IndicOrthographicCorrector.normalizeIndianInvoiceCurrencyAndTax(
                IndicOrthographicCorrector.reconcileDocumentPanAndGstin(
                    MlKitMultiPassVoter.deduplicateOverlappingLines(combinedBlocks)
                )
            )
            val calibrated = calibrateTypographyAndAlignment(deduped, workingBitmap.width, workingBitmap.height, pageWidthPt)
            val bodyRects = calibrated.filter { !it.isHeading }.mapNotNull { it.boundingBox }
            val medianDensity = MlKitImageConditioner.computeMedianBodyInkDensity(workingBitmap, bodyRects)
            val styledBlocks = calibrated.map { blk ->
                val (inkHex, isBold) = MlKitImageConditioner.sampleInkColorAndBoldness(workingBitmap, blk.boundingBox, medianDensity)
                blk.copy(inkColorHex = inkHex, isBoldDetected = isBold)
            }

            val fullText = styledBlocks.joinToString("\n\n") { blk ->
                blk.lines.joinToString("\n") { it.text.trim() }
            }.trim().ifBlank { null }

            val detectedLang = if (!fullText.isNullOrBlank()) {
                LanguageDetector.detectLanguage(fullText)
            } else {
                DetectedLanguage.UNKNOWN
            }

            val finalLines = styledBlocks.flatMap { it.lines }
            val meanConf = if (finalLines.isNotEmpty()) finalLines.map { it.confidence }.average().toFloat() else 0f
            val trace = OcrPipelineTrace(
                mlKitLineCount = finalLines.size,
                meanConfidence = meanConf,
                deskewDegreesApplied = appliedDeskew,
                mlKitVariantsRun = passesRun,
                tesseractCropsAttempted = tesseractCellsAttempted,
                tesseractLinesUpgraded = tesseractCellsAccepted
            )
            Log.i(
                TAG,
                "TesseractArch: langSpec=$activeLangSpec, lines=${finalLines.size}, meanConf=${String.format(java.util.Locale.US, "%.2f", meanConf)}, " +
                    "deskew=${String.format(java.util.Locale.US, "%.1f", appliedDeskew)}deg, " +
                    "grids=${refinedGrids.size}, cells=$tesseractCellsAccepted/$tesseractCellsAttempted, " +
                    "yoloBoxes=${neuralBoxes.size}, detected=${detectedLang.displayName}"
            )

            MlKitPageRecognitionResult(
                ocrResult = OcrResult(
                    fullText = fullText,
                    blocks = styledBlocks,
                    imageWidth = workingBitmap.width,
                    imageHeight = workingBitmap.height,
                    trace = trace,
                    ruledGrids = ruledGrids
                ),
                detectedLanguage = detectedLang,
                alignedBitmap = workingBitmap,
                appliedDeskewDegrees = appliedDeskew
            )
        } finally {
            if (leptonicaBmp !== workingBitmap && !leptonicaBmp.isRecycled) leptonicaBmp.recycle()
        }
    } // Close recognizePagePureTesseract

    // =========================================================================
    // Leptonica Image Conditioning Helpers (Bundled in tesseract4android:4.9.0)
    // =========================================================================

    /**
     * Uses native **Leptonica** (`Convert.convertTo8` -> `Binarize.otsuAdaptiveThreshold` ->
     * `Skew.findSkew`) to measure page tilt and deskew cleanly when skew is in `[0.8°, 15.0°]`.
     */
    private fun estimateAndDeskewWithLeptonica(bitmap: Bitmap): Pair<Bitmap, Float> {
        if (bitmap.width < 120 || bitmap.height < 120) return Pair(bitmap, 0f)
        val soft = ensureSoftwareArgb(bitmap)
        var rawPix: Pix? = null
        var grayPix: Pix? = null
        var binPix: Pix? = null
        return try {
            rawPix = ReadFile.readBitmap(soft)
            if (rawPix == null) return Pair(bitmap, 0f)
            grayPix = Convert.convertTo8(rawPix)
            binPix = Binarize.otsuAdaptiveThreshold(grayPix)
            val skewDeg = Skew.findSkew(binPix)
            if (skewDeg.isFinite() && abs(skewDeg) in 0.8f..15.0f) {
                val deskewed = MlKitImageConditioner.deskewBitmap(soft, skewDeg)
                Pair(deskewed, skewDeg)
            } else {
                Pair(bitmap, 0f)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Leptonica skew estimation skipped: ${t.message}")
            Pair(bitmap, 0f)
        } finally {
            try { binPix?.recycle() } catch (_: Throwable) {}
            try { grayPix?.recycle() } catch (_: Throwable) {}
            try { rawPix?.recycle() } catch (_: Throwable) {}
            if (soft !== bitmap && !soft.isRecycled) soft.recycle()
        }
    } // Close estimateAndDeskewWithLeptonica

    /**
     * Conditions a full page bitmap strictly via native **Leptonica**:
     * - Measures interior brightness uniformity; skips `backgroundNormMorph` on already-uniform clean
     *   digital/flatbed pages so crisp font edges are never haloed.
     * - On shadowed camera scans, applies `AdaptiveMap.backgroundNormMorph` + subtle `Enhance.unsharpMasking`.
     */
    fun prepareBitmapWithLeptonica(bitmap: Bitmap): Bitmap {
        if (bitmap.width < 64 || bitmap.height < 64) return bitmap
        val soft = ensureSoftwareArgb(bitmap)
        var rawPix: Pix? = null
        var grayPix: Pix? = null
        var normPix: Pix? = null
        var sharpPix: Pix? = null
        return try {
            rawPix = ReadFile.readBitmap(soft) ?: return bitmap
            grayPix = Convert.convertTo8(rawPix)
            if (isUniformBrightBackground(soft)) {
                return WriteFile.writeBitmap(grayPix) ?: bitmap
            }
            normPix = try {
                AdaptiveMap.backgroundNormMorph(grayPix)
            } catch (_: Throwable) {
                null
            }
            val baseForSharp = normPix ?: grayPix
            sharpPix = try {
                Enhance.unsharpMasking(baseForSharp, 3, 0.25f)
            } catch (_: Throwable) {
                null
            }
            WriteFile.writeBitmap(sharpPix ?: baseForSharp) ?: bitmap
        } catch (t: Throwable) {
            Log.w(TAG, "Leptonica conditioning fallback: ${t.message}")
            bitmap
        } finally {
            try { sharpPix?.recycle() } catch (_: Throwable) {}
            try { normPix?.recycle() } catch (_: Throwable) {}
            try { grayPix?.recycle() } catch (_: Throwable) {}
            try { rawPix?.recycle() } catch (_: Throwable) {}
            if (soft !== bitmap && !soft.isRecycled) soft.recycle()
        }
    } // Close prepareBitmapWithLeptonica

    private fun isUniformBrightBackground(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        val row = IntArray(w)
        var brightSum = 0.0
        var brightSqSum = 0.0
        var brightCnt = 0
        val stepY = max(4, h / 32)
        val stepX = max(4, w / 32)
        var y = (h * 0.1f).toInt()
        val yEnd = (h * 0.9f).toInt()
        val xStart = (w * 0.1f).toInt()
        val xEnd = (w * 0.9f).toInt()
        while (y < yEnd) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            var x = xStart
            while (x < xEnd) {
                val px = row[x]
                val luma = (((px shr 16) and 0xFF) * 299 + ((px shr 8) and 0xFF) * 587 + (px and 0xFF) * 114) / 1000
                if (luma >= 185) {
                    brightSum += luma
                    brightSqSum += luma.toDouble() * luma.toDouble()
                    brightCnt++
                }
                x += stepX
            }
            y += stepY
        }
        if (brightCnt < 20) return false
        val mean = brightSum / brightCnt
        val variance = (brightSqSum / brightCnt - mean * mean).coerceAtLeast(0.0)
        return mean >= 238.0 && kotlin.math.sqrt(variance) < 9.0
    }

    // =========================================================================
    // Full-Page & Per-Region Tesseract ResultIterator Extractors
    // =========================================================================

    private suspend fun runFullPageTesseract(
        conditionedBmp: Bitmap,
        langSpec: String,
        pageWidthPt: Float,
        targetW: Int,
        targetH: Int
    ): List<OcrBlockData> {
        val soft = ensureSoftwareArgb(conditionedBmp)
        val sx = targetW.toFloat() / soft.width.coerceAtLeast(1).toFloat()
        val sy = targetH.toFloat() / soft.height.coerceAtLeast(1).toFloat()
        return try {
            apiMutex.withLock {
                val api = getOrInitApiLocked(langSpec) ?: return@withLock emptyList()
                try {
                    api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
                    api.setVariable("tessedit_char_whitelist", "")
                    api.setImage(soft)
                    // Trigger LSTM recognition before walking ResultIterator
                    val full = api.getUTF8Text()
                    if (full.isNullOrBlank()) return@withLock emptyList()
                    extractHierarchicalBlocksLocked(
                        api = api,
                        offsetX = 0,
                        offsetY = 0,
                        scaleX = sx,
                        scaleY = sy,
                        pageW = targetW,
                        pageH = targetH,
                        engineSource = OcrEngineSource.TESSERACT_FULL_PAGE
                    )
                } finally {
                    try { api.clear() } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Full-page Tesseract failed ($langSpec): ${t.message}")
            emptyList()
        } finally {
            if (soft !== conditionedBmp && !soft.isRecycled) soft.recycle()
        }
    } // Close runFullPageTesseract

    private suspend fun recognizeRegionCropWithTesseract(
        sourceBmp: Bitmap,
        region: BoxBounds,
        langSpec: String,
        pageWidthPt: Float,
        pageW: Int,
        pageH: Int,
        engineSource: String
    ): OcrBlockData? {
        val l = region.left.coerceIn(0, sourceBmp.width - 1)
        val t = region.top.coerceIn(0, sourceBmp.height - 1)
        val r = region.right.coerceIn(l + 1, sourceBmp.width)
        val b = region.bottom.coerceIn(t + 1, sourceBmp.height)
        val cw = r - l
        val ch = b - t
        if (cw < 10 || ch < 10) return null

        var rawCrop: Bitmap? = null
        var scaled: Bitmap? = null
        var framed: Bitmap? = null
        return try {
            rawCrop = Bitmap.createBitmap(sourceBmp, l, t, cw, ch)
            val scale = when {
                ch < 48 -> (84f / ch.toFloat()).coerceIn(1.0f, 3.0f)
                ch < 90 -> 1.5f
                else -> 1.0f
            }.let { s ->
                if (cw * s > 1400f) (1400f / cw.toFloat()).coerceAtLeast(1.0f) else s
            }
            scaled = if (scale > 1.05f) {
                Bitmap.createScaledBitmap(rawCrop, max(1, (cw * scale).toInt()), max(1, (ch * scale).toInt()), true)
            } else {
                rawCrop
            }
            val pad = 16
            framed = Bitmap.createBitmap(scaled.width + pad * 2, scaled.height + pad * 2, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(framed)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(scaled, pad.toFloat(), pad.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))

            val psm = if (ch <= 100) TessBaseAPI.PageSegMode.PSM_SINGLE_LINE else TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK
            val blocks = apiMutex.withLock {
                val api = getOrInitApiLocked(langSpec) ?: return@withLock emptyList()
                try {
                    api.setPageSegMode(psm)
                    api.setVariable("tessedit_char_whitelist", "")
                    api.setImage(framed)
                    val text = api.getUTF8Text()
                    if (text.isNullOrBlank()) return@withLock emptyList()
                    extractHierarchicalBlocksLocked(
                        api = api,
                        offsetX = l,
                        offsetY = t,
                        scaleX = 1f / scale,
                        scaleY = 1f / scale,
                        padOffset = pad,
                        pageW = pageW,
                        pageH = pageH,
                        engineSource = engineSource
                    )
                } finally {
                    try { api.clear() } catch (_: Throwable) {}
                }
            }
            val allLines = blocks.flatMap { it.lines }
            if (allLines.isEmpty()) return null
            val bBox = Rect(
                allLines.minOf { it.boundingBox?.left ?: l }.coerceIn(0, pageW - 1),
                allLines.minOf { it.boundingBox?.top ?: t }.coerceIn(0, pageH - 1),
                allLines.maxOf { it.boundingBox?.right ?: r }.coerceIn(1, pageW),
                allLines.maxOf { it.boundingBox?.bottom ?: b }.coerceIn(1, pageH)
            )
            OcrBlockData(
                lines = allLines,
                boundingBox = bBox,
                alignment = TextAlignmentType.LEFT,
                isHeading = false,
                fontSizePt = 10,
                relativeTopPercent = bBox.top / pageH.coerceAtLeast(1).toFloat(),
                relativeLeftPercent = bBox.left / pageW.coerceAtLeast(1).toFloat(),
                relativeWidthPercent = bBox.width() / pageW.coerceAtLeast(1).toFloat()
            )
        } catch (e: Throwable) {
            Log.w(TAG, "Tesseract region crop failed: ${e.message}")
            null
        } finally {
            if (framed != null && !framed.isRecycled) framed.recycle()
            if (scaled != null && scaled !== rawCrop && !scaled.isRecycled) scaled.recycle()
            if (rawCrop != null && !rawCrop.isRecycled) rawCrop.recycle()
        }
    } // Close recognizeRegionCropWithTesseract

    private fun extractHierarchicalBlocksLocked(
        api: TessBaseAPI,
        offsetX: Int,
        offsetY: Int,
        scaleX: Float,
        scaleY: Float,
        padOffset: Int = 0,
        pageW: Int,
        pageH: Int,
        engineSource: String
    ): List<OcrBlockData> {
        val iter: ResultIterator = api.resultIterator ?: return emptyList()
        val blocks = mutableListOf<OcrBlockData>()
        try {
            iter.begin()
            fun mapRect(raw: Rect?): Rect? {
                if (raw == null) return null
                val l = (offsetX + ((raw.left - padOffset) * scaleX).toInt()).coerceIn(0, pageW - 1)
                val t = (offsetY + ((raw.top - padOffset) * scaleY).toInt()).coerceIn(0, pageH - 1)
                val r = (offsetX + ((raw.right - padOffset) * scaleX).toInt()).coerceIn(l + 1, pageW)
                val b = (offsetY + ((raw.bottom - padOffset) * scaleY).toInt()).coerceIn(t + 1, pageH)
                return Rect(l, t, r, b)
            }

            do {
                val rawBlockBox = try { iter.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_BLOCK) } catch (_: Throwable) { null }
                val lines = mutableListOf<OcrLineData>()
                var hasMoreLines = true
                while (hasMoreLines) {
                    val isLastLineInBlock = try {
                        iter.isAtFinalElement(TessBaseAPI.PageIteratorLevel.RIL_BLOCK, TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
                    } catch (_: Throwable) {
                        true
                    }
                    val rawLineBox = try { iter.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE) } catch (_: Throwable) { null }
                    val lineBox = mapRect(rawLineBox)
                    val lineConfRaw = try { iter.confidence(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE) / 100f } catch (_: Throwable) { 0.70f }
                    val lineConf = if (lineConfRaw.isFinite()) lineConfRaw.coerceIn(0.05f, 1.0f) else 0.70f

                    val words = mutableListOf<OcrWordData>()
                    var hasMoreWords = true
                    while (hasMoreWords) {
                        val isLastWordInLine = try {
                            iter.isAtFinalElement(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE, TessBaseAPI.PageIteratorLevel.RIL_WORD)
                        } catch (_: Throwable) {
                            true
                        }
                        val wTxt = try { iter.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)?.trim().orEmpty() } catch (_: Throwable) { "" }
                        val wBox = mapRect(try { iter.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD) } catch (_: Throwable) { null })
                        val wConfRaw = try { iter.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD) / 100f } catch (_: Throwable) { lineConf }
                        val wConf = if (wConfRaw.isFinite()) wConfRaw.coerceIn(0.05f, 1.0f) else lineConf
                        if (wTxt.isNotEmpty() && wBox != null && wBox.width() >= 2 && wBox.height() >= 4) {
                            words.add(OcrWordData(wTxt, wBox, wConf))
                        }
                        hasMoreWords = !isLastWordInLine && iter.next(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                    }

                    if (words.isNotEmpty() && lineBox != null && lineBox.height() >= 6) {
                        val (correctedText, correctedWords) = IndicOrthographicCorrector.correctWords(words, lineConf)
                        val clean = correctedText.trim()
                        if (clean.isNotEmpty() && clean.any { it.isLetterOrDigit() }) {
                            val lastChar = clean[clean.length - 1]
                            val endsWithPunc = lastChar in ".?!।॥:;,"
                            lines.add(
                                OcrLineData(
                                    text = clean,
                                    boundingBox = lineBox,
                                    endsWithPunctuation = endsWithPunc,
                                    confidence = lineConf,
                                    engineSource = engineSource,
                                    glyphHeightPx = lineBox.height().toFloat(),
                                    words = correctedWords,
                                    isOrthographicallyPolished = true
                                )
                            )
                        }
                    }

                    hasMoreLines = !isLastLineInBlock && iter.next(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
                }

                if (lines.isNotEmpty()) {
                    val bBox = mapRect(rawBlockBox) ?: Rect(
                        lines.minOf { it.boundingBox?.left ?: 0 },
                        lines.minOf { it.boundingBox?.top ?: 0 },
                        lines.maxOf { it.boundingBox?.right ?: pageW },
                        lines.maxOf { it.boundingBox?.bottom ?: pageH }
                    )
                    blocks.add(
                        OcrBlockData(
                            lines = lines,
                            boundingBox = bBox,
                            alignment = TextAlignmentType.LEFT,
                            isHeading = false,
                            fontSizePt = 11,
                            relativeTopPercent = bBox.top / pageH.coerceAtLeast(1).toFloat(),
                            relativeLeftPercent = bBox.left / pageW.coerceAtLeast(1).toFloat(),
                            relativeWidthPercent = bBox.width() / pageW.coerceAtLeast(1).toFloat()
                        )
                    )
                }
            } while (iter.next(TessBaseAPI.PageIteratorLevel.RIL_BLOCK))
        } catch (t: Throwable) {
            Log.w(TAG, "ResultIterator walk error: ${t.message}")
        } finally {
            try { iter.delete() } catch (_: Throwable) {}
        }
        return blocks
    } // Close extractHierarchicalBlocksLocked

    private fun extractWordsFromCurrentResultLocked(api: TessBaseAPI, offsetX: Int, offsetY: Int): List<OcrWordData> {
        val iter = api.resultIterator ?: return emptyList()
        val words = mutableListOf<OcrWordData>()
        try {
            iter.begin()
            do {
                val txt = try { iter.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)?.trim().orEmpty() } catch (_: Throwable) { "" }
                val rawBox = try { iter.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD) } catch (_: Throwable) { null }
                val confRaw = try { iter.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD) / 100f } catch (_: Throwable) { 0.72f }
                val conf = if (confRaw.isFinite()) confRaw.coerceIn(0.05f, 1.0f) else 0.72f
                if (txt.isNotEmpty()) {
                    val shifted = rawBox?.let { Rect(it.left + offsetX, it.top + offsetY, it.right + offsetX, it.bottom + offsetY) }
                    words.add(OcrWordData(txt, shifted, conf))
                }
            } while (iter.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
        } catch (_: Throwable) {
        } finally {
            try { iter.delete() } catch (_: Throwable) {}
        }
        return words
    } // Close extractWordsFromCurrentResultLocked

    private fun calibrateTypographyAndAlignment(
        blocks: List<OcrBlockData>,
        pageW: Int,
        pageH: Int,
        pageWidthPt: Float
    ): List<OcrBlockData> {
        if (blocks.isEmpty()) return blocks
        val heights = ArrayList<Float>()
        val lefts = ArrayList<Int>()
        val rights = ArrayList<Int>()
        val fullTextBuilder = StringBuilder()
        for (blk in blocks) {
            for (ln in blk.lines) {
                val b = ln.boxBounds
                if (b != null) {
                    lefts.add(b.left)
                    rights.add(b.right)
                    val gh = if (ln.glyphHeightPx > 3f) ln.glyphHeightPx else b.height.toFloat()
                    if (gh > 3f) heights.add(gh)
                }
                fullTextBuilder.append(ln.text).append(' ')
            }
        }
        heights.sort()
        val medianH = if (heights.isNotEmpty()) heights[heights.size / 2] else 24f
        val frame = TypographyEstimator.computePrintableFrame(lefts, rights, pageW)
        val rawStr = fullTextBuilder.toString()
        val nonBlank = rawStr.count { !it.isWhitespace() }.coerceAtLeast(1)
        val devaShare = rawStr.count { it.code in 0x0900..0x097F }.toFloat() / nonBlank.toFloat()
        val bodyPt = TypographyEstimator.estimateBodyPt(medianH, pageW, devaShare, pageWidthPt)

        return blocks.map { blk ->
            val bBox = blk.boxBounds
            val bLeft = bBox?.left ?: 0
            val bRight = bBox?.right ?: pageW
            val avgH = blk.lines.map { if (it.glyphHeightPx > 3f) it.glyphHeightPx else (it.boxBounds?.height?.toFloat() ?: medianH) }
                .average().toFloat().takeIf { it.isFinite() } ?: medianH
            val isJustified = blk.lines.size >= 3 && run {
                val bodyLines = blk.lines.subList(0, blk.lines.size - 1).mapNotNull { it.boxBounds }
                bodyLines.size >= 2 && bodyLines.all { lb ->
                    abs(lb.left - bLeft) < frame.frameWidth * 0.06f && abs(lb.right - bRight) < frame.frameWidth * 0.07f
                }
            }
            val align = MlKitGeometryMath.classifyAlignmentRelativeToFrame(bLeft, bRight, frame, isJustified)
            val isHeading = (avgH > medianH * 1.24f) || (align == TextAlignmentType.CENTER && blk.lines.size <= 2)
            val fontSize = TypographyEstimator.blockPt(bodyPt, avgH, medianH)
            blk.copy(
                alignment = align,
                isHeading = isHeading,
                fontSizePt = fontSize,
                lines = if (isHeading) blk.lines.map { it.copy(isTitleOrHeading = true) } else blk.lines
            )
        }
    } // Close calibrateTypographyAndAlignment

    private fun hasSufficientCellInk(bmp: Bitmap, region: BoxBounds): Boolean {
        val l = region.left.coerceIn(0, bmp.width - 1)
        val t = region.top.coerceIn(0, bmp.height - 1)
        val r = region.right.coerceIn(l + 1, bmp.width)
        val b = region.bottom.coerceIn(t + 1, bmp.height)
        val w = r - l
        val h = b - t
        if (w < 8 || h < 8) return false
        val stepX = max(1, w / 48)
        val stepY = max(1, h / 24)
        val row = IntArray(w)
        var total = 0
        var dark = 0
        var y = t
        while (y < b) {
            bmp.getPixels(row, 0, w, l, y, w, 1)
            var x = 0
            while (x < w) {
                val px = row[x]
                val luma = (((px shr 16) and 0xFF) * 299 + ((px shr 8) and 0xFF) * 587 + (px and 0xFF) * 114) / 1000
                total++
                if (luma < 175) dark++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && (dark.toFloat() / total.toFloat()) >= 0.005f
    } // Close hasSufficientCellInk

    private fun ensureSoftwareArgb(bitmap: Bitmap): Bitmap {
        return if (bitmap.config != Bitmap.Config.ARGB_8888) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
        } else {
            bitmap
        }
    }

    override fun close() {
        synchronized(cachedApis) {
            for (api in cachedApis.values) {
                try { api.recycle() } catch (_: Throwable) {}
            }
            cachedApis.clear()
        }
    }
} // Close TesseractOcrEngine
