package com.example.scanocr

import android.graphics.Rect
import com.example.scanocr.ai.AiInferenceService
import com.example.scanocr.ai.AiModelType
import com.example.scanocr.conversion.HindiLexicon
import com.example.scanocr.conversion.IndicOrthographicCorrector
import com.example.scanocr.data.OcrBlockData
import com.example.scanocr.data.OcrLineData
import com.example.scanocr.data.TextAlignmentType
import com.example.scanocr.ocr.BoxBounds
import com.example.scanocr.ocr.CropEscalationPlanner
import com.example.scanocr.ocr.DevanagariTextQuality
import com.example.scanocr.ocr.OcrEngineSource
import com.example.scanocr.ocr.OcrLineCandidate
import com.example.scanocr.ocr.PdfRenderSizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests verifying the Paddle-free, structure-preserving on-device Devanagari OCR pipeline:
 * - High-DPI PDF rasterization sizing
 * - Devanagari structural akshara quality checks (catches photocopy corruption)
 * - Compact (<2 GB) LiteRT-LM Vision model registry contracts (Qwen2-VL 2B, InternVL3.5 2B/1B, FastVLM 0.5B)
 * - Low-confidence strip grouping and VLM output validation (including Qwen3 <think> & <thought> stripping)
 * - In-place ML Kit block patching (upgrades weak lines without fragmenting paragraph structure)
 * - Confidence-gated Hindi & Marathi orthographic correction
 */
class DevanagariHybridOcrUnitTest {

    @Test
    fun testPdfRenderSizerScalesSmallScannedPdfToCrispOcrResolution() {
        val (w, h) = PdfRenderSizer.computeOcrRenderSize(288, 432)
        assertTrue("Long side should reach ~2800px, got $h", h in 2700..2900)
        assertTrue("Short side should preserve 2:3 aspect (~1867px), got $w", w in 1800..1950)
        assertTrue("Total pixels must stay within OOM budget", w.toLong() * h.toLong() <= PdfRenderSizer.DEFAULT_MAX_PIXELS)

        val (a4w, a4h) = PdfRenderSizer.computeOcrRenderSize(595, 842)
        assertTrue(a4h in 2750..2850)
        assertTrue(a4w in 1950..2020)

        val (bigW, bigH) = PdfRenderSizer.computeOcrRenderSize(2400, 2400)
        assertTrue(maxOf(bigW, bigH) <= PdfRenderSizer.DEFAULT_MAX_LONG_SIDE_PX)
        assertTrue(bigW.toLong() * bigH.toLong() <= PdfRenderSizer.DEFAULT_MAX_PIXELS)
    }

    @Test
    fun testDevanagariTextQualityFlagsPhotocopyCorruptionAndPreservesValidHindiMarathi() {
        assertEquals(1.0f, DevanagariTextQuality.score("माननीय उच्च न्यायालय इलाहाबाद के समक्ष।"), 0.001f)
        assertEquals(1.0f, DevanagariTextQuality.score("सन् 1900 ई0 के खसरा संख्या 19418"), 0.001f)
        assertEquals(1.0f, DevanagariTextQuality.score("मराठी माझी मायबोळी आहे ळ जिल्हाधिकारी"), 0.001f)

        assertFalse(DevanagariTextQuality.isWellFormedToken("Tजला"))
        assertFalse(DevanagariTextQuality.isWellFormedToken("भTीम"))
        assertFalse(DevanagariTextQuality.isWellFormedToken("पर्शखाा"))
        assertFalse(DevanagariTextQuality.isWellFormedToken("िनाक"))
        assertFalse(DevanagariTextQuality.isWellFormedToken("भ१"))
        assertTrue(DevanagariTextQuality.score("अपर Tजला TETकTरT") < 0.5f)
    }

    @Test
    fun testAllConfiguredVisionModelsAreStrictlyUnder2GbAndHaveUniqueFilenames() {
        val filenames = mutableSetOf<String>()
        for (m in AiModelType.entries) {
            assertTrue("${m.displayName} exceeds 2 GB budget: ${m.approxSizeMb} MB", m.approxSizeMb in 200..1999)
            assertTrue("${m.displayName} must point to HuggingFace litert-community", m.downloadUrl.startsWith("https://huggingface.co/litert-community/"))
            assertTrue("Duplicate default filename: ${m.defaultFilename}", filenames.add(m.defaultFilename))
        }
        // InternVL3.5 vision towers require CPU vision backend; Qwen2-VL & FastVLM support GPU vision
        assertFalse(AiModelType.QWEN2_VL_2B.preferCpuVisionBackend)
        assertFalse(AiModelType.FASTVLM_0_5B.preferCpuVisionBackend)
        assertTrue(AiModelType.INTERNVL3_5_2B.preferCpuVisionBackend)
        assertTrue(AiModelType.INTERNVL3_5_1B.preferCpuVisionBackend)
    }

    @Test
    fun testInPlaceVlmPatchPreservesMlKitBlockLayoutAndAlignment() {
        val sourceBlocks = listOf(
            OcrBlockData(
                lines = listOf(
                    OcrLineData("माननीय उच्च न्यायालय", Rect(200, 80, 900, 120), isTitleOrHeading = true, confidence = 0.96f)
                ),
                boundingBox = Rect(200, 80, 900, 120),
                alignment = TextAlignmentType.CENTER,
                isHeading = true,
                fontSizePt = 16
            ),
            OcrBlockData(
                lines = listOf(
                    OcrLineData("सेला स", Rect(100, 220, 720, 260), confidence = 0.41f),
                    OcrLineData("फदह करियाद", Rect(100, 270, 720, 310), confidence = 0.45f)
                ),
                boundingBox = Rect(100, 220, 720, 310),
                alignment = TextAlignmentType.JUSTIFY,
                isHeading = false,
                fontSizePt = 11
            )
        )

        val candidates = listOf(
            OcrLineCandidate("माननीय उच्च न्यायालय", 0.96f, BoxBounds(200, 80, 900, 120), OcrEngineSource.ML_KIT, true, 0, 0),
            OcrLineCandidate("सेवा में,", 0.93f, BoxBounds(100, 220, 720, 260), OcrEngineSource.VLM_VISION, false, 1, 0),
            OcrLineCandidate("श्रीमान जिलाधिकारी महोदय", 0.93f, BoxBounds(100, 270, 720, 310), OcrEngineSource.VLM_VISION, false, 1, 1)
        )

        val patched = AiInferenceService.patchEscalatedLinesInPlace(sourceBlocks, candidates)
        assertEquals("Block count must remain identical (zero text-box fragmentation)", 2, patched.size)
        assertEquals(TextAlignmentType.CENTER, patched[0].alignment)
        assertEquals(16, patched[0].fontSizePt)
        assertEquals("माननीय उच्च न्यायालय", patched[0].lines[0].text)

        assertEquals(TextAlignmentType.JUSTIFY, patched[1].alignment)
        assertEquals(11, patched[1].fontSizePt)
        assertEquals("सेवा में,", patched[1].lines[0].text)
        assertEquals(OcrEngineSource.VLM_VISION, patched[1].lines[0].engineSource)
        assertEquals("श्रीमान जिलाधिकारी महोदय", patched[1].lines[1].text)
    }

    @Test
    fun testCropEscalationPlannerGroupsAdjacentWeakLinesAndSkipsCleanPrint() {
        val lines = listOf(
            OcrLineCandidate("माननीय उच्च न्यायालय इलाहाबाद के समक्ष।", 0.95f, BoxBounds(100, 100, 900, 145), OcrEngineSource.ML_KIT),
            OcrLineCandidate("सेला स", 0.42f, BoxBounds(120, 220, 700, 265), OcrEngineSource.ML_KIT),
            OcrLineCandidate("फदह करियाद", 0.48f, BoxBounds(120, 280, 720, 325), OcrEngineSource.ML_KIT),
            OcrLineCandidate("विणण मी", 0.41f, BoxBounds(120, 340, 680, 385), OcrEngineSource.ML_KIT),
            OcrLineCandidate("अपर Tजला TETकTरT", 0.87f, BoxBounds(120, 700, 650, 745), OcrEngineSource.ML_KIT),
            OcrLineCandidate("अपर जिला धिकारी", 0.72f, BoxBounds(120, 1100, 650, 1145), OcrEngineSource.ML_KIT),
            OcrLineCandidate("?", 0.25f, BoxBounds(1500, 100, 1572, 175), OcrEngineSource.ML_KIT)
        )

        val strips = CropEscalationPlanner.planStrips(lines, pageWidth = 1866, pageHeight = 2800)
        assertEquals("Should produce 3 strips (handwriting cluster + corrupt print + moderate Devanagari line)", 3, strips.size)
        assertEquals(listOf(1, 2, 3), strips[0].lineIndices)
        assertTrue(strips[0].isLikelyHandwriting)
        assertNull("Very noisy ML Kit handwriting draft should be omitted so VLM trusts pixels", strips[0].draftHint)

        assertEquals(listOf(4), strips[1].lineIndices)
        assertFalse(strips[1].isLikelyHandwriting)
        assertNull("Corrupt Latin-contaminated Devanagari draft should be omitted so VLM trusts pixels", strips[1].draftHint)

        assertEquals(listOf(5), strips[2].lineIndices)
        assertFalse(strips[2].isLikelyHandwriting)
        assertNotNull("Legible moderate-confidence Devanagari print strip keeps draft hint", strips[2].draftHint)
    }

    @Test
    fun testVlmOutputSanitizerRejectsRefusalsThinkingTagsAndRepetitionLoops() {
        val thoughtWrapped = "<thought>Looking at handwritten Hindi...</thought>\n```\nसेवा में,\nश्रीमान अपर जिला अधिकारी\n```"
        assertEquals(
            "सेवा में,\nश्रीमान अपर जिला अधिकारी",
            CropEscalationPlanner.sanitizeAndValidateVlmOutput(thoughtWrapped, expectedLineCount = 2)
        )

        val qwenThinkWrapped = "<think>Decoding Devanagari line...</think>\nप्रतिशपथ पत्र"
        assertEquals(
            "प्रतिशपथ पत्र",
            CropEscalationPlanner.sanitizeAndValidateVlmOutput(qwenThinkWrapped, expectedLineCount = 1)
        )

        assertNull(CropEscalationPlanner.sanitizeAndValidateVlmOutput("I'm sorry, I cannot read this blurry handwriting.", 2))
        assertNull(CropEscalationPlanner.sanitizeAndValidateVlmOutput("है है है है है है है है", 1))
        assertNull(
            CropEscalationPlanner.sanitizeAndValidateVlmOutput(
                "१९५० से एक पच्चीस साल का १९५० से एक पच्चीस साल का १९५० से एक पच्चीस साल का",
                3
            )
        )
        assertEquals("प्रतिशपथ पत्र", AiInferenceService.sanitizeAiOutput("<think>reasoning</think>प्रतिशपथ पत्र"))
    }

    @Test
    fun testExpandedHindiMarathiLexiconAndConfidenceGatedCorrector() {
        assertTrue("Expanded lexicon should exceed 550 words", HindiLexicon.size() > 550)
        assertTrue(HindiLexicon.contains("प्रतिशपथ"))
        assertTrue(HindiLexicon.contains("अधिशासी"))
        assertTrue(HindiLexicon.contains("जिलाधिकारी"))
        assertTrue(HindiLexicon.contains("महाराष्ट्र"))
        assertTrue(HindiLexicon.contains("जिल्हाधिकारी"))

        val repaired = IndicOrthographicCorrector.correctText("भTग को", confidence = 0.70f)
        assertTrue("Expected 'भाग' in '$repaired'", repaired.contains("भाग"))

        val highConfPreserved = HindiLexicon.disambiguateWord("बिकास", confidence = 0.95f)
        assertEquals("बिकास", highConfPreserved)
    }
}
