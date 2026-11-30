package com.example.scanocr.conversion // Declare conversion package for non-destructive DOCX run translation

import com.example.scanocr.SupportedTranslationLanguage // Target translation language font & code metadata
import com.example.scanocr.ocr.TranslationTextChunker // Sentence-aware ML Kit chunking helper
import org.apache.poi.xwpf.usermodel.XWPFDocument // Apache POI Word document root
import org.apache.poi.xwpf.usermodel.XWPFParagraph // Apache POI paragraph container
import org.apache.poi.xwpf.usermodel.XWPFRun // Apache POI run container
import org.apache.poi.xwpf.usermodel.XWPFTable // Apache POI table container (including nested tables)

/**
 * Non-destructive OOXML DOCX translator powered strictly by the caller's Google ML Kit
 * translation function (`translateChunk`) — ZERO AI models are ever invoked.
 *
 * Unlike naive implementations that delete `paragraph.runs`, this translator:
 * 1. Preserves all embedded images/drawings (`<w:drawing>`, `<w:pict>`), explicit page breaks,
 *    line breaks (`<w:br/>`), and tab stops (`<w:tab/>`) 100% intact.
 * 2. Preserves run-level formatting (bold, italic, underline, color, point size) across mixed runs.
 * 3. Merges adjacent identically-styled text runs between structural boundaries so Google ML Kit
 *    receives complete sentences instead of fragmented XML rsid runs.
 * 4. Traverses top-level paragraphs, nested tables recursively, headers, and footers.
 * 5. Writes proper OOXML complex-script typography (`w:rFonts w:cs`, `w:szCs`, `w:lang w:bidi`)
 *    matching the target script so translated Indian-language Word documents open cleanly.
 */
object DocxRunTranslator { // Non-destructive run-aware DOCX translator

    /**
     * Translates every textual span in [document] in-place while preserving structure, media,
     * breaks, tabs, and styling. Returns the list of translated body paragraphs for preview rendering.
     */
    suspend fun translateDocumentInPlace( // Non-destructive DOCX translation across body, tables, headers, and footers
        document: XWPFDocument,
        targetLanguage: SupportedTranslationLanguage,
        translateChunk: suspend (String) -> String
    ): List<String> {
        val previewParagraphs = mutableListOf<String>()

        // 1. Top-level body paragraphs
        for (paragraph in document.paragraphs) {
            val translated = translateParagraphNonDestructively(paragraph, targetLanguage, translateChunk)
            if (translated.isNotBlank()) {
                previewParagraphs.add(translated)
            }
        }

        // 2. All tables (including nested tables inside table cells)
        for (table in document.tables) {
            translateTableRecursive(table, targetLanguage, translateChunk, previewParagraphs)
        }

        // 3. Running headers and footers (covering both document.headerList and headerFooterPolicy)
        val allHeaders = LinkedHashSet<org.apache.poi.xwpf.usermodel.XWPFHeader>().apply {
            addAll(document.headerList)
            document.headerFooterPolicy?.let { pol ->
                pol.defaultHeader?.let { add(it) }
                pol.firstPageHeader?.let { add(it) }
                pol.evenPageHeader?.let { add(it) }
            }
        }
        for (header in allHeaders) {
            for (p in header.paragraphs) {
                translateParagraphNonDestructively(p, targetLanguage, translateChunk)
            }
            for (t in header.tables) {
                translateTableRecursive(t, targetLanguage, translateChunk, null)
            }
        }

        val allFooters = LinkedHashSet<org.apache.poi.xwpf.usermodel.XWPFFooter>().apply {
            addAll(document.footerList)
            document.headerFooterPolicy?.let { pol ->
                pol.defaultFooter?.let { add(it) }
                pol.firstPageFooter?.let { add(it) }
                pol.evenPageFooter?.let { add(it) }
            }
        }
        for (footer in allFooters) {
            for (p in footer.paragraphs) {
                translateParagraphNonDestructively(p, targetLanguage, translateChunk)
            }
            for (t in footer.tables) {
                translateTableRecursive(t, targetLanguage, translateChunk, null)
            }
        }

        return previewParagraphs
    } // Close translateDocumentInPlace

    private suspend fun translateTableRecursive( // Recursively translate table cells & any nested tables
        table: XWPFTable,
        targetLanguage: SupportedTranslationLanguage,
        translateChunk: suspend (String) -> String,
        previewCollector: MutableList<String>?
    ) {
        for (row in table.rows) {
            val rowPreviewCells = if (previewCollector != null) mutableListOf<String>() else null
            for (cell in row.tableCells) {
                for (paragraph in cell.paragraphs) {
                    val translated = translateParagraphNonDestructively(paragraph, targetLanguage, translateChunk)
                    if (translated.isNotBlank()) {
                        rowPreviewCells?.add(translated)
                    }
                }
                // Recurse into any nested tables inside this cell
                for (nested in cell.tables) {
                    translateTableRecursive(nested, targetLanguage, translateChunk, previewCollector)
                }
            }
            if (rowPreviewCells != null && rowPreviewCells.isNotEmpty()) {
                previewCollector?.add(rowPreviewCells.joinToString(" | "))
            }
        }
    } // Close translateTableRecursive

    private data class RunStyleSignature( // Lightweight equality key for merging adjacent same-style runs
        val isBold: Boolean,
        val isItalic: Boolean,
        val color: String?,
        val fontSizeHalfPt: Int
    )

    private fun styleOf(run: XWPFRun): RunStyleSignature {
        val sz = run.fontSizeAsDouble ?: 11.0
        return RunStyleSignature(
            isBold = run.isBold,
            isItalic = run.isItalic,
            color = run.color,
            fontSizeHalfPt = (sz * 2.0).toInt()
        )
    }

    private fun hasMediaOrDrawing(run: XWPFRun): Boolean { // True if run owns an embedded image, shape, or drawing
        return try {
            val ctr = run.ctr
            ctr.sizeOfDrawingArray() > 0 || ctr.sizeOfPictArray() > 0 || run.embeddedPictures.isNotEmpty()
        } catch (_: Exception) {
            false
        }
    }

    private fun hasStructuralBreakOrTab(run: XWPFRun): Boolean { // True if run contains explicit <w:br> or <w:tab>
        return try {
            val ctr = run.ctr
            ctr.sizeOfBrArray() > 0 || ctr.sizeOfTabArray() > 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Replaces only the `<w:t>` text nodes inside [run] while keeping any `<w:drawing>`, `<w:br>`,
     * `<w:tab>`, and `<w:rPr>` formatting elements completely untouched.
     */
    private fun replaceRunTextSafely(run: XWPFRun, newText: String) {
        val ctr = run.ctr
        val tCount = ctr.sizeOfTArray()
        if (tCount == 0) {
            if (newText.isNotEmpty()) {
                run.setText(newText, 0)
            }
            return
        }
        // Overwrite first <w:t> and clear any extra split <w:t> nodes inside the same run
        run.setText(newText, 0)
        for (i in 1 until tCount) {
            run.setText("", i)
        }
    } // Close replaceRunTextSafely

    /**
     * Translates a single [XWPFParagraph] without deleting any runs, preserving images, page breaks,
     * line breaks, tab stops, and per-run bold/italic/color/size styling.
     */
    suspend fun translateParagraphNonDestructively( // Core non-destructive run-span paragraph translator
        paragraph: XWPFParagraph,
        targetLanguage: SupportedTranslationLanguage,
        translateChunk: suspend (String) -> String
    ): String {
        val runs = paragraph.runs
        if (runs.isEmpty()) return ""

        // Partition runs into coherent contiguous text spans separated by drawings, breaks, tabs, or style shifts
        val spans = mutableListOf<MutableList<XWPFRun>>()
        var currentSpan: MutableList<XWPFRun>? = null
        var currentStyle: RunStyleSignature? = null

        for (run in runs) {
            val isMedia = hasMediaOrDrawing(run)
            val runText = run.text() ?: ""
            val hasBreakOrTab = hasStructuralBreakOrTab(run)

            if (isMedia && runText.isBlank()) {
                // Pure image/drawing run — never touch it; close any open text span
                currentSpan = null
                currentStyle = null
                continue
            }

            if (runText.isEmpty() && hasBreakOrTab) {
                // Pure page break, line break, or tab run — keep untouched; break text span here
                currentSpan = null
                currentStyle = null
                continue
            }

            if (runText.isEmpty()) continue

            val sig = styleOf(run)
            if (currentSpan == null || currentStyle != sig) {
                currentSpan = mutableListOf(run)
                currentStyle = sig
                spans.add(currentSpan)
            } else {
                currentSpan.add(run)
            }

            // If this run ends with a trailing <w:br/> or <w:tab/> (very common in Word!), terminate the span AFTER it
            if (hasBreakOrTab || isMedia) {
                currentSpan = null
                currentStyle = null
            }
        }

        if (spans.isEmpty()) return ""

        val previewPieces = mutableListOf<String>()
        for (span in spans) {
            val rawJoined = span.joinToString("") { it.text() ?: "" }
            if (!TranslationTextChunker.isTranslatableText(rawJoined)) {
                if (rawJoined.isNotBlank()) previewPieces.add(rawJoined.trim())
                continue
            }

            // Preserve leading/trailing spaces across adjacent styled runs (e.g., bold label + space + regular text)
            val leadWs = rawJoined.takeWhile { it == ' ' }
            val trailWs = rawJoined.takeLastWhile { it == ' ' }
            val core = rawJoined.trim()

            val translatedCore = TranslationTextChunker.translatePreservingLineBreaks(core) { chunk ->
                translateChunk(chunk)
            }
            val finalSpanText = leadWs + translatedCore + trailWs
            previewPieces.add(translatedCore)

            // Write translated text into the first run of the span and clear only <w:t> on trailing merged runs
            val primaryRun = span.first()
            val preservedSize = primaryRun.fontSizeAsDouble ?: 11.0
            val preservedBold = primaryRun.isBold
            val preservedColor = primaryRun.color

            replaceRunTextSafely(primaryRun, finalSpanText)
            OoxmlStyleHelper.applyRunTypography(
                run = primaryRun,
                text = finalSpanText,
                fontSizePt = preservedSize,
                isBold = preservedBold,
                colorHex = preservedColor,
                overrideFontSpec = targetLanguage.preferredFontFamily,
                overrideLangCode = targetLanguage.code
            )

            for (i in 1 until span.size) {
                replaceRunTextSafely(span[i], "")
            }
        }

        return previewPieces.joinToString(" ").trim()
    } // Close translateParagraphNonDestructively
} // Close DocxRunTranslator
