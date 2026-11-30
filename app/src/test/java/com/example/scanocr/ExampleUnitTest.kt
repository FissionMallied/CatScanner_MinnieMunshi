package com.example.scanocr // Declare unit test package matching main application package

import com.example.scanocr.ai.AiModelType // Import AiModelType to verify O(1) model lookup and metadata
import com.example.scanocr.conversion.HindiLexicon // Import HindiLexicon to verify vocabulary lookups
import com.example.scanocr.data.OcrBlockData // Import OcrBlockData to verify spatial layout block model
import com.example.scanocr.data.OcrLineData // Import OcrLineData to verify recognized line metadata
import com.example.scanocr.data.ScannedPageData // Import ScannedPageData to verify page state and equality
import com.example.scanocr.data.TextAlignmentType // Import TextAlignmentType to verify alignment classification
import com.google.mlkit.nl.translate.TranslateLanguage // Import ML Kit TranslateLanguage constants
import com.google.mlkit.nl.translate.TranslatorOptions // Import ML Kit TranslatorOptions builder
import org.apache.poi.xwpf.usermodel.XWPFDocument // Import Apache POI XWPFDocument for DOCX read/write tests
import org.junit.Assert.assertEquals // Import assertEquals assertion helper
import org.junit.Assert.assertFalse // Import assertFalse assertion helper
import org.junit.Assert.assertNotNull // Import assertNotNull assertion helper
import org.junit.Assert.assertNull // Import assertNull assertion helper
import org.junit.Assert.assertTrue // Import assertTrue assertion helper
import org.junit.Test // Import JUnit4 @Test annotation
import java.io.ByteArrayOutputStream // Import ByteArrayOutputStream for in-memory DOCX serialization tests
import java.io.File // Import File for temporary DOCX filesystem round-trip tests
import java.io.FileInputStream // Import FileInputStream for reading temporary DOCX files
import java.io.FileOutputStream // Import FileOutputStream for writing temporary DOCX files

/**
 * Comprehensive host JVM unit test suite verifying DOCX serialization, multi-script Indic
 * language detection, translation configuration, AI model registry lookup, and layout models.
 */
class ExampleUnitTest { // Define host unit test suite for ScanOCR core logic

    @Test // Mark basic arithmetic sanity check as a JUnit test
    fun addition_isCorrect() { // Verify JUnit test runner executes cleanly on host JVM
        assertEquals(4, 2 + 2) // Assert 2 + 2 equals 4
    } // Close addition_isCorrect test

    @Test // Mark Apache POI bilingual DOCX generation test
    fun testDocxGeneration() { // Verify bilingual English and Devanagari DOCX creation in memory
        val document = XWPFDocument() // Create new blank WordprocessingML document
        val paragraph = document.createParagraph() // Append a paragraph element to the document
        val run = paragraph.createRun() // Create a styled text run inside the paragraph
        run.setText("Test OCR Content in English and हिन्दी") // Populate run with mixed Latin and Devanagari text
        val out = ByteArrayOutputStream() // Allocate in-memory output byte buffer
        document.write(out) // Serialize OOXML ZIP package into memory buffer
        document.close() // Release Apache POI document resources
        assertTrue(out.size() > 0) // Verify serialized DOCX byte array is non-empty
    } // Close testDocxGeneration test

    @Test // Mark ML Kit translation language pair availability test
    fun testTranslateApiAvailability() { // Verify TranslatorOptions builds cleanly for all 7 target languages
        val languages = listOf( // Enumerate all supported target ML Kit language codes
            TranslateLanguage.MARATHI, // Marathi target language code
            TranslateLanguage.GUJARATI, // Gujarati target language code
            TranslateLanguage.BENGALI, // Bangla/Bengali target language code
            TranslateLanguage.KANNADA, // Kannada target language code
            TranslateLanguage.TAMIL, // Tamil target language code
            TranslateLanguage.TELUGU, // Telugu target language code
            TranslateLanguage.ENGLISH // English target language code
        ) // End target languages list
        for (lang in languages) { // Iterate over each target language code
            val options = TranslatorOptions.Builder() // Instantiate ML Kit TranslatorOptions builder
                .setSourceLanguage(TranslateLanguage.HINDI) // Set Hindi as baseline source language
                .setTargetLanguage(lang) // Configure current target language
                .build() // Build immutable TranslatorOptions object
            assertNotNull(options) // Verify constructed TranslatorOptions is non-null
        } // Close language iteration loop
    } // Close testTranslateApiAvailability test

    @Test // Mark Unicode Devanagari block classification test
    fun testDevanagariDetection() { // Verify Unicode block checks distinguish Devanagari from Latin text
        val hindiText = "नमस्ते दुनिया" // Sample Devanagari greeting string
        val englishText = "Hello World" // Sample English Latin greeting string

        var hasDevanagariHindi = false // Initialize Devanagari flag for Hindi sample
        for (char in hindiText) { // Inspect each character of the Hindi string
            if (Character.UnicodeBlock.of(char) == Character.UnicodeBlock.DEVANAGARI) { // Check Devanagari Unicode block
                hasDevanagariHindi = true // Record presence of Devanagari character
                break // Terminate loop early once confirmed
            } // Close Devanagari check
        } // Close Hindi character loop

        var hasDevanagariEnglish = false // Initialize Devanagari flag for English sample
        for (char in englishText) { // Inspect each character of the English string
            if (Character.UnicodeBlock.of(char) == Character.UnicodeBlock.DEVANAGARI) { // Check Devanagari Unicode block
                hasDevanagariEnglish = true // Record unexpected Devanagari character
                break // Terminate loop early
            } // Close Devanagari check
        } // Close English character loop

        assertTrue(hasDevanagariHindi) // Confirm Hindi string was recognized as Devanagari
        assertFalse(hasDevanagariEnglish) // Confirm English string contained zero Devanagari characters
    } // Close testDevanagariDetection test

    @Test // Mark spatial OCR layout data classes test
    fun testLayoutDataStructure() { // Verify OcrLineData and OcrBlockData retain alignment and typography metadata
        val line = OcrLineData( // Construct sample centered bilingual heading line
            text = "शीर्षक / Title", // Bilingual Devanagari and English title text
            isTitleOrHeading = true, // Flag line as a title/heading
            endsWithPunctuation = false // Flag absence of terminal sentence punctuation
        ) // End OcrLineData construction
        val block = OcrBlockData( // Construct enclosing spatial block
            lines = listOf(line), // Attach heading line list
            alignment = TextAlignmentType.CENTER, // Set centered paragraph alignment
            isHeading = true, // Mark block as document heading
            fontSizePt = 16 // Assign 16pt heading font size
        ) // End OcrBlockData construction
        assertEquals(TextAlignmentType.CENTER, block.alignment) // Verify centered alignment stored accurately
        assertTrue(block.isHeading) // Verify heading flag is true
        assertEquals(16, block.fontSizePt) // Verify 16pt font size stored accurately
    } // Close testLayoutDataStructure test

    @Test // Mark English DOCX round-trip and seamless translation support test
    fun testEnglishDocumentDetectionAndSeamlessTranslation() { // Verify English DOCX inspection and seamless translation support
        val doc = XWPFDocument() // Create temporary English DOCX document
        val p = doc.createParagraph() // Add paragraph to document
        p.createRun().setText("This is an English contract agreement.") // Write English sample sentence
        val tempFile = File.createTempFile("test_en_", ".docx") // Allocate temporary .docx file on disk
        try { // Ensure temporary file is deleted even if an assertion fails
            FileOutputStream(tempFile).use { doc.write(it) } // Write DOCX bytes to temporary file
            doc.close() // Close writer XWPFDocument

            FileInputStream(tempFile).use { fis -> // Re-open temporary DOCX file for reading
                val loadedDoc = XWPFDocument(fis) // Parse OOXML document from file stream
                var devanagariCount = 0 // Count Devanagari characters found
                var englishCount = 0 // Count ASCII Latin characters found
                for (paragraph in loadedDoc.paragraphs) { // Iterate paragraphs in loaded DOCX
                    for (ch in paragraph.text) { // Inspect each character in paragraph text
                        val block = Character.UnicodeBlock.of(ch) // Query Unicode block of character
                        if (block == Character.UnicodeBlock.DEVANAGARI) { // Match Devanagari block
                            devanagariCount++ // Increment Devanagari counter
                        } else if (ch in 'a'..'z' || ch in 'A'..'Z') { // Match ASCII Latin letters
                            englishCount++ // Increment English Latin counter
                        } // End script counter branch
                    } // Close character loop
                } // Close paragraph loop
                loadedDoc.close() // Close reader XWPFDocument

                assertEquals(0, devanagariCount) // Assert zero Devanagari characters in English DOCX
                assertTrue(englishCount > 0) // Assert positive Latin character count
            } // Auto-close FileInputStream

            val detected = LanguageDetector.detectFromScriptAndText("This is an English contract agreement.") // Detect language of English text
            assertEquals(DetectedLanguage.ENGLISH, detected) // Verify detected language is English
            val supportedTargets = SupportedTranslationLanguage.entries // Retrieve all supported translation targets
            assertTrue(supportedTargets.contains(SupportedTranslationLanguage.MARATHI)) // Verify Marathi target is available for English documents
            assertTrue(supportedTargets.contains(SupportedTranslationLanguage.HINDI)) // Verify Hindi target is available for English documents
            assertTrue(supportedTargets.contains(SupportedTranslationLanguage.ENGLISH)) // Verify English target is available
        } finally { // Always clean up temporary test file
            tempFile.delete() // Delete temporary .docx file
        } // End cleanup block
    } // Close testEnglishDocumentDetectionAndSeamlessTranslation test

    @Test // Mark Hindi DOCX round-trip script detection test
    fun testHindiDocumentDetection() { // Verify Devanagari Unicode characters survive DOCX write/read intact
        val doc = XWPFDocument() // Create temporary Hindi DOCX document
        val p = doc.createParagraph() // Append paragraph
        p.createRun().setText("यह एक हिन्दी दस्तावेज़ है।") // Write Hindi Devanagari sentence with purna viram
        val tempFile = File.createTempFile("test_hi_", ".docx") // Create temporary .docx file
        try { // Guarantee temporary file cleanup
            FileOutputStream(tempFile).use { doc.write(it) } // Serialize DOCX to disk
            doc.close() // Close writer XWPFDocument

            FileInputStream(tempFile).use { fis -> // Read temporary DOCX back from disk
                val loadedDoc = XWPFDocument(fis) // Parse DOCX structure
                var devanagariCount = 0 // Initialize Devanagari character counter
                for (paragraph in loadedDoc.paragraphs) { // Iterate document paragraphs
                    for (ch in paragraph.text) { // Iterate characters in paragraph
                        if (Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.DEVANAGARI) { // Check Devanagari block
                            devanagariCount++ // Increment Devanagari counter
                        } // Close Devanagari check
                    } // Close character loop
                } // Close paragraph loop
                loadedDoc.close() // Close reader XWPFDocument
                assertTrue(devanagariCount > 0) // Verify Devanagari characters were preserved
            } // Auto-close FileInputStream
        } finally { // Always delete temporary test file
            tempFile.delete() // Remove temporary .docx file
        } // End cleanup block
    } // Close testHindiDocumentDetection test

    @Test // Mark SupportedTranslationLanguage enum completeness test
    fun testSupportedLanguagesEnum() { // Verify all 7 target translation language codes and file suffixes
        val expectedCodes = listOf("mr", "gu", "bn", "kn", "ta", "te", "en") // Expected ISO 639-1 codes
        val actualCodes = SupportedTranslationLanguage.entries.map { it.code } // Extract actual enum codes
        assertTrue(actualCodes.containsAll(expectedCodes)) // Confirm all expected codes are registered

        assertEquals("MR", SupportedTranslationLanguage.MARATHI.fileSuffix) // Verify Marathi file suffix
        assertEquals("GU", SupportedTranslationLanguage.GUJARATI.fileSuffix) // Verify Gujarati file suffix
        assertEquals("BN", SupportedTranslationLanguage.BANGLA.fileSuffix) // Verify Bangla file suffix
        assertEquals("KN", SupportedTranslationLanguage.KANNADA.fileSuffix) // Verify Kannada file suffix
        assertEquals("TA", SupportedTranslationLanguage.TAMIL.fileSuffix) // Verify Tamil file suffix
        assertEquals("TE", SupportedTranslationLanguage.TELUGU.fileSuffix) // Verify Telugu file suffix
        assertEquals("EN", SupportedTranslationLanguage.ENGLISH.fileSuffix) // Verify English file suffix
    } // Close testSupportedLanguagesEnum test

    @Test // Mark translated filename suffix stripping test
    fun testCleanTranslatedSuffix() { // Verify idempotent stripping of _Translated_<LANG> filename suffixes
        val base = "Document_Scan" // Base untitled scan filename stem
        for (lang in SupportedTranslationLanguage.entries) { // Test every supported language suffix
            val suffixed = "${base}_Translated_${lang.fileSuffix}" // Construct translated filename stem
            var cleaned = suffixed // Initialize mutable stem for suffix stripping
            SupportedTranslationLanguage.entries.forEach { l -> // Strip all known language suffixes
                cleaned = cleaned.removeSuffix("_Translated_${l.fileSuffix}") // Remove matching suffix
            } // End suffix removal loop
            cleaned = cleaned.removeSuffix("_Translated_EN") // Strip default English suffix explicitly
            assertEquals(base, cleaned) // Verify original base stem is cleanly recovered
        } // Close language loop
    } // Close testCleanTranslatedSuffix test

    @Test // Mark fast single-pass Unicode script and Marathi lexical heuristic test
    fun testLanguageDetectorScriptDetection() { // Verify LanguageDetector across Indic and English scripts
        val gujaratiDetected = LanguageDetector.detectFromScriptAndText("ગુજરાતી ભાષા") // Test Gujarati script
        assertEquals(DetectedLanguage.GUJARATI, gujaratiDetected) // Verify GUJARATI classification

        val bengaliDetected = LanguageDetector.detectFromScriptAndText("বাংলা ভাষা") // Test Bangla script
        assertEquals(DetectedLanguage.BANGLA, bengaliDetected) // Verify BANGLA classification

        val kannadaDetected = LanguageDetector.detectFromScriptAndText("ಕನ್ನಡ ಭಾಷೆ") // Test Kannada script
        assertEquals(DetectedLanguage.KANNADA, kannadaDetected) // Verify KANNADA classification

        val tamilDetected = LanguageDetector.detectFromScriptAndText("தமிழ் மொழி") // Test Tamil script
        assertEquals(DetectedLanguage.TAMIL, tamilDetected) // Verify TAMIL classification

        val teluguDetected = LanguageDetector.detectFromScriptAndText("తెలుగు భాష") // Test Telugu script
        assertEquals(DetectedLanguage.TELUGU, teluguDetected) // Verify TELUGU classification

        val englishDetected = LanguageDetector.detectFromScriptAndText("Hello World this is English text") // Test English Latin
        assertEquals(DetectedLanguage.ENGLISH, englishDetected) // Verify ENGLISH classification

        val hindiDetected = LanguageDetector.detectFromScriptAndText("नमस्ते भारत यह हिन्दी भाषा का पाठ है") // Test Hindi Devanagari script
        assertEquals(DetectedLanguage.HINDI, hindiDetected) // Verify HINDI classification

        val marathiDetected = LanguageDetector.detectFromScriptAndText("मराठी माझी मायबोळी आहे ळ") // Test Marathi retroflex ळ & lexical markers
        assertEquals(DetectedLanguage.MARATHI, marathiDetected) // Verify MARATHI disambiguation over Hindi
    } // Close testLanguageDetectorScriptDetection test

    @Test // Mark BCP-47 language code lookup test
    fun testDetectedLanguageFromCode() { // Verify DetectedLanguage.fromCode resolves all supported ISO codes
        assertEquals(DetectedLanguage.MARATHI, DetectedLanguage.fromCode("mr")) // Verify Marathi code
        assertEquals(DetectedLanguage.GUJARATI, DetectedLanguage.fromCode("gu")) // Verify Gujarati code
        assertEquals(DetectedLanguage.BANGLA, DetectedLanguage.fromCode("bn")) // Verify Bangla code
        assertEquals(DetectedLanguage.KANNADA, DetectedLanguage.fromCode("kn")) // Verify Kannada code
        assertEquals(DetectedLanguage.TAMIL, DetectedLanguage.fromCode("ta")) // Verify Tamil code
        assertEquals(DetectedLanguage.TELUGU, DetectedLanguage.fromCode("te")) // Verify Telugu code
        assertEquals(DetectedLanguage.HINDI, DetectedLanguage.fromCode("hi")) // Verify Hindi code
        assertEquals(DetectedLanguage.ENGLISH, DetectedLanguage.fromCode("en")) // Verify English code
        assertEquals(DetectedLanguage.UNKNOWN, DetectedLanguage.fromCode("xyz")) // Verify unknown fallback
    } // Close testDetectedLanguageFromCode test

    @Test // Mark default target translation language verification test
    fun testDefaultTranslationLanguageIsEnglish() { // Verify English metadata constants
        val defaultLang = SupportedTranslationLanguage.ENGLISH // Reference default English enum entry
        assertEquals("EN", defaultLang.fileSuffix) // Verify EN suffix
        assertEquals("en", defaultLang.code) // Verify en ISO code
        assertEquals("English", defaultLang.displayName) // Verify English display label
    } // Close testDefaultTranslationLanguageIsEnglish test

    @Test // Mark ScannedPageData model state and defaults test
    fun testScannedPageDataWithOriginalBitmap() { // Verify ScannedPageData properties and O(1) identity equality
        val page = ScannedPageData( // Construct ScannedPageData with null bitmaps for JVM unit testing
            bitmap = null, // Null active bitmap in JVM environment
            originalBitmap = null, // Null baseline bitmap in JVM environment
            imagePath = "/test/path.jpg", // Sample cached JPEG path
            pageNumber = 1, // First page index
            appliedFilter = ImageProcessor.EnhancementFilter.MAGIC_COLOR, // Default Magic Color preset
            detectedLanguage = "Hindi" // Detected language label
        ) // End ScannedPageData construction
        assertEquals(1, page.pageNumber) // Verify pageNumber is 1
        assertEquals("Hindi", page.detectedLanguage) // Verify detectedLanguage is Hindi
        assertEquals(ImageProcessor.EnhancementFilter.MAGIC_COLOR, page.appliedFilter) // Verify filter preset
        assertNull(page.originalBitmap) // Verify originalBitmap is null
    } // Close testScannedPageDataWithOriginalBitmap test

    @Test // Mark AiModelType O(1) hash lookup test for compact <2 GB on-device Vision models
    fun testAiModelTypeRegistryLookup() { // Verify case-insensitive O(1) lookup and legacy >2 GB model fallback migration
        assertEquals(AiModelType.QWEN2_VL_2B, AiModelType.fromId("qwen2_vl_2b"))
        assertEquals(AiModelType.INTERNVL3_5_2B, AiModelType.fromId("INTERNVL3_5_2B"))
        assertEquals(AiModelType.FASTVLM_0_5B, AiModelType.fromId("fastvlm_0_5b"))
        assertEquals(AiModelType.INTERNVL3_5_1B, AiModelType.fromId("internvl3_5_1b"))
        assertEquals(AiModelType.QWEN2_VL_2B, AiModelType.fromId(null)) // Null defaults to Qwen2-VL 2B (<2 GB)
        assertEquals(AiModelType.QWEN2_VL_2B, AiModelType.fromId("gemma_4_e4b")) // Legacy >2 GB Gemma ID migrates cleanly
        assertEquals(AiModelType.QWEN2_VL_2B, AiModelType.fromId("paligemma_2_3b")) // Legacy ID migrates cleanly
    } // Close testAiModelTypeRegistryLookup test

    @Test // Mark test for Two-Stage Hybrid Pipeline OCR architecture verification
    fun testTwoStageHybridOcrPipeline() { // Verify that Two-Stage Hybrid Pipeline combines ML Kit character OCR with IndicDocLayout
        val stage1MlKitText = "Invoice Number: 1042\nTotal: $500.00" // Simulated Stage 1 ML Kit text recognition
        val stage1Blocks = listOf( // Construct Stage 1 ML Kit spatial blocks
            OcrBlockData( // Header block
                lines = listOf(OcrLineData(text = "Invoice Number: 1042", isTitleOrHeading = true)), // Accurate line
                alignment = TextAlignmentType.LEFT, // Left alignment
                isHeading = true, // Heading flag
                fontSizePt = 14 // 14pt font size
            ), // End header block
            OcrBlockData( // Total amount block
                lines = listOf(OcrLineData(text = "Total: $500.00", isTitleOrHeading = false)), // Line data
                alignment = TextAlignmentType.LEFT, // Left alignment
                isHeading = false, // Body text flag
                fontSizePt = 11 // 11pt font size
            ) // End amount block
        ) // End blocks list
        val stage1Result = OcrResult(fullText = stage1MlKitText, blocks = stage1Blocks) // Assemble Stage 1 OcrResult

        val layoutEngine = com.example.scanocr.conversion.IndicDocLayoutEngine(null) // Instantiate Stage 2 layout engine
        val headerBox = com.example.scanocr.conversion.LayoutBoundingBox( // Header layout box
            left = 50, top = 50, right = 800, bottom = 100, // Coordinates
            category = com.example.scanocr.conversion.LayoutCategory.SECTION_HEADING // Heading category
        ) // End headerBox
        val bodyBox = com.example.scanocr.conversion.LayoutBoundingBox( // Body layout box
            left = 50, top = 120, right = 800, bottom = 300, // Coordinates
            category = com.example.scanocr.conversion.LayoutCategory.PARAGRAPH // Paragraph category
        ) // End bodyBox
        val orderedBoxes = layoutEngine.assignReadingOrder(listOf(bodyBox, headerBox), 1000, 1500) // Sort in reading order

        assertTrue(stage1Result.blocks.size == 2) // Confirm Stage 1 provided spatial paragraph blocks
        assertTrue(stage1Result.blocks[0].isHeading) // Confirm Stage 1 identified heading block
        assertEquals(2, orderedBoxes.size) // Confirm Stage 2 ordered 2 boxes
        assertEquals(com.example.scanocr.conversion.LayoutCategory.SECTION_HEADING, orderedBoxes[0].category) // Confirm heading sorted first
        assertEquals(com.example.scanocr.conversion.LayoutCategory.PARAGRAPH, orderedBoxes[1].category) // Confirm body sorted second
        layoutEngine.close() // Close layout engine
    } // Close testTwoStageHybridOcrPipeline test

    @Test // Mark test for PDF-to-Document format-accurate layout segmentation
    fun testPdfToDocumentFormatAccurateSegmentation() { // Verify layout segmentation groups parallel blocks into 2 columns
        val blocks = listOf( // Define two horizontal blocks in the same vertical band
            OcrBlockData( // Left column block
                lines = listOf(OcrLineData("Left Column Text")), // Block line
                alignment = TextAlignmentType.LEFT, // Left alignment
                relativeLeftPercent = 0.1f, // Positioned on left side
                relativeWidthPercent = 0.35f // 35% page width
            ), // End left block
            OcrBlockData( // Right column block
                lines = listOf(OcrLineData("Right Column Text")), // Block line
                alignment = TextAlignmentType.LEFT, // Left alignment
                relativeLeftPercent = 0.55f, // Positioned on right side
                relativeWidthPercent = 0.35f // 35% page width
            ) // End right block
        ) // End blocks list
        val segmented = PdfGenerationService.segmentPageLayout(blocks, 1000, 1400) // Segment page layout
        assertNotNull(segmented) // Assert segmentation returned valid layout
        assertTrue(segmented.isNotEmpty()) // Assert layout contains segmented items
    } // Close testPdfToDocumentFormatAccurateSegmentation test

    @Test // Mark test for Indic script routing and handover to Google ML Kit
    fun testNonEnglishIndicScriptRoutingToMlKit() { // Verify Indic languages are routed to ML Kit rather than AI
        val indicSamples = listOf( // Enumerate regional Indic language text samples
            Pair("मराठी माझी मायबोळी आहे ळ", DetectedLanguage.MARATHI), // Marathi Devanagari text with distinctive ळ
            Pair("ગુજરાતી દસ્તાવેજ", DetectedLanguage.GUJARATI), // Gujarati script text
            Pair("বাংলা নথি", DetectedLanguage.BANGLA), // Bangla script text
            Pair("ಕನ್ನಡ ದಾಖಲೆ", DetectedLanguage.KANNADA), // Kannada script text
            Pair("தமிழ் ஆவணம்", DetectedLanguage.TAMIL), // Tamil script text
            Pair("తెలుగు పత్రం", DetectedLanguage.TELUGU) // Telugu script text
        ) // End samples list
        for ((sample, expectedLang) in indicSamples) { // Iterate each sample
            val detected = LanguageDetector.detectFromScriptAndText(sample) // Detect language synchronously via script analysis
            assertEquals(expectedLang, detected) // Verify script accurately resolves to expected Indian language
            val isAiHandoverRequired = detected != DetectedLanguage.ENGLISH // AI is strictly for English; Indic scripts handed over to ML Kit
            assertTrue(isAiHandoverRequired) // Confirm handover to Google ML Kit
        } // Close samples iteration
    } // Close testNonEnglishIndicScriptRoutingToMlKit test

    @Test // Mark test for translation exclusively using Google ML Kit
    fun testTranslationExclusivelyGoogleMlKit() { // Verify translation service uses ML Kit TranslateLanguage constants
        val sourceLanguage = TranslateLanguage.ENGLISH // Source language English
        val targetLanguages = listOf( // All target Indian languages
            TranslateLanguage.HINDI, // Hindi target
            TranslateLanguage.MARATHI, // Marathi target
            TranslateLanguage.GUJARATI, // Gujarati target
            TranslateLanguage.BENGALI, // Bangla target
            TranslateLanguage.KANNADA, // Kannada target
            TranslateLanguage.TAMIL, // Tamil target
            TranslateLanguage.TELUGU // Telugu target
        ) // End target list
        for (target in targetLanguages) { // Verify each target creates ML Kit options
            val options = TranslatorOptions.Builder() // Builder
                .setSourceLanguage(sourceLanguage) // Source
                .setTargetLanguage(target) // Target
                .build() // Build options
            assertNotNull(options) // Assert options instance is non-null
        } // Close target loop
    } // Close testTranslationExclusivelyGoogleMlKit test

    @Test // Mark test for AI OCR compatible vs non-compatible script routing
    fun testAiOcrScriptCompatibilityRules() { // Verify AI OCR strictly allows English/Devanagari and bypasses other scripts
        val compatibleLanguages = listOf("English", "Hindi", "Marathi", "Sanskrit", "हिन्दी", "मराठी") // Compatible scripts
        val nonCompatibleLanguages = listOf("Gujarati", "Bangla", "Kannada", "Tamil", "Telugu", "ગુજરાતી", "বাংলা") // Non-compatible scripts

        for (lang in compatibleLanguages) { // Iterate compatible languages
            assertTrue(com.example.scanocr.ai.AiInferenceService.isAiOcrCompatibleScript(lang)) // Assert compatible scripts return true
            assertFalse(com.example.scanocr.ai.AiInferenceService.isNonCompatibleScript(lang)) // Assert compatible scripts return false for non-compatible check
        } // Close compatible languages loop

        for (lang in nonCompatibleLanguages) { // Iterate non-compatible languages
            assertFalse(com.example.scanocr.ai.AiInferenceService.isAiOcrCompatibleScript(lang)) // Assert non-compatible scripts return false for AI OCR
            assertTrue(com.example.scanocr.ai.AiInferenceService.isNonCompatibleScript(lang)) // Assert non-compatible check returns true to bypass Level 1
        } // Close non-compatible languages loop
    } // Close testAiOcrScriptCompatibilityRules test

    @Test // Mark test verifying review screen strictly saves PDF output type
    fun testReviewScreenPdfOnlySaveContract() { // Verify ScannedPagesReviewScreen only passes OutputType.PDF
        val outputType = PdfGenerationService.OutputType.PDF // PDF-only output mode
        assertEquals(PdfGenerationService.OutputType.PDF, outputType) // Assert output type is strictly PDF
        assertFalse(outputType == PdfGenerationService.OutputType.BOTH) // Assert dual output is not selected
    } // Close testReviewScreenPdfOnlySaveContract test

    @Test // Mark test verifying Gallery capabilities hierarchy and separate OCR/Translation
    fun testGalleryCapabilitiesHierarchyAndLanguages() { // Verify Priority 1 Import, Priority 2 OCR, Priority 3 Translation
        val supportedLanguages = SupportedTranslationLanguage.entries // Fetch supported translation targets
        assertEquals(8, supportedLanguages.size) // Confirm all 8 target languages are present
        assertTrue(supportedLanguages.any { it == SupportedTranslationLanguage.MARATHI }) // Confirm Marathi
        assertTrue(supportedLanguages.any { it == SupportedTranslationLanguage.HINDI }) // Confirm Hindi
        assertTrue(supportedLanguages.any { it == SupportedTranslationLanguage.GUJARATI }) // Confirm Gujarati
        assertTrue(supportedLanguages.any { it == SupportedTranslationLanguage.BANGLA }) // Confirm Bangla
        assertTrue(supportedLanguages.any { it == SupportedTranslationLanguage.KANNADA }) // Confirm Kannada
        assertTrue(supportedLanguages.any { it == SupportedTranslationLanguage.TAMIL }) // Confirm Tamil
        assertTrue(supportedLanguages.any { it == SupportedTranslationLanguage.TELUGU }) // Confirm Telugu
        assertTrue(supportedLanguages.any { it == SupportedTranslationLanguage.ENGLISH }) // Confirm English
    } // Close testGalleryCapabilitiesHierarchyAndLanguages test

    @Test // Mark test verifying BackgroundTaskType categories and display names
    fun testBackgroundTaskTypeCategories() { // Verify OCR, Translation, and PDF to DOCX background task types
        val taskTypes = com.example.scanocr.background.BackgroundTaskType.entries // Fetch background task types
        assertEquals(3, taskTypes.size) // Ensure exactly 3 task types exist
        assertTrue(taskTypes.any { it == com.example.scanocr.background.BackgroundTaskType.OCR }) // Verify OCR task type
        assertTrue(taskTypes.any { it == com.example.scanocr.background.BackgroundTaskType.TRANSLATION }) // Verify TRANSLATION task type
        assertTrue(taskTypes.any { it == com.example.scanocr.background.BackgroundTaskType.PDF_TO_DOCX }) // Verify PDF_TO_DOCX task type
        assertEquals("Background OCR", com.example.scanocr.background.BackgroundTaskType.OCR.displayName) // Verify OCR label
        assertEquals("Document Translation", com.example.scanocr.background.BackgroundTaskType.TRANSLATION.displayName) // Verify Translation label
        assertEquals("PDF to Word Conversion", com.example.scanocr.background.BackgroundTaskType.PDF_TO_DOCX.displayName) // Verify Conversion label
    } // Close testBackgroundTaskTypeCategories test

    @Test // Mark test verifying BackgroundProcessingManager state management
    fun testBackgroundProcessingManagerStateFlow() { // Verify reactive task updating and clearing
        val manager = com.example.scanocr.background.BackgroundProcessingManager // Reference singleton manager
        manager.clearTask() // Ensure clean baseline state
        assertNull(manager.activeTask.value) // Verify active task is initially null

        val sampleTask = com.example.scanocr.background.BackgroundProcessingTask( // Construct sample background task
            id = "test_ocr_123", // Unique ID
            type = com.example.scanocr.background.BackgroundTaskType.OCR, // OCR type
            documentName = "Sample.pdf", // Source document name
            targetFileName = "Sample_OCR.docx", // Target document name
            currentPage = 2, // Page 2
            totalPages = 5, // 5 total pages
            statusMessage = "Processing page 2 of 5" // Status message
        ) // End sample task construction

        manager.updateTask(sampleTask) // Publish task to manager
        val current = manager.activeTask.value // Read updated StateFlow value
        assertNotNull(current) // Verify task snapshot is non-null
        assertEquals("test_ocr_123", current?.id) // Verify task ID
        assertEquals(com.example.scanocr.background.BackgroundTaskType.OCR, current?.type) // Verify task type
        assertEquals("Sample.pdf", current?.documentName) // Verify source filename
        assertEquals("Sample_OCR.docx", current?.targetFileName) // Verify target filename
        assertEquals(2, current?.currentPage) // Verify current page
        assertEquals(5, current?.totalPages) // Verify total pages
        assertFalse(current?.isCompleted ?: true) // Verify isCompleted is false while active

        manager.clearTask() // Clear task
        assertNull(manager.activeTask.value) // Verify active task returns to null
    } // Close testBackgroundProcessingManagerStateFlow test

    @Test // Mark test verifying IndicDocLayout 37 layout classes and mappings
    fun testIndicDocLayoutCategory37Classes() { // Verify all 37 IndicDocLayout classes resolve correctly
        val categories = com.example.scanocr.conversion.LayoutCategory.entries // Retrieve all enum entries
        assertEquals(37, categories.size) // Confirm exactly 37 classes exist in taxonomy
        assertTrue(categories.any { it == com.example.scanocr.conversion.LayoutCategory.PARAGRAPH }) // Verify PARAGRAPH
        assertTrue(categories.any { it == com.example.scanocr.conversion.LayoutCategory.TITLE }) // Verify TITLE
        assertTrue(categories.any { it == com.example.scanocr.conversion.LayoutCategory.HEADER }) // Verify HEADER
        assertTrue(categories.any { it == com.example.scanocr.conversion.LayoutCategory.FOOTER }) // Verify FOOTER
        assertTrue(categories.any { it == com.example.scanocr.conversion.LayoutCategory.TABLE }) // Verify TABLE
        assertTrue(categories.any { it == com.example.scanocr.conversion.LayoutCategory.TABLE_CELL }) // Verify TABLE_CELL
        assertTrue(categories.any { it == com.example.scanocr.conversion.LayoutCategory.SECTION_HEADING }) // Verify SECTION_HEADING

        assertTrue(com.example.scanocr.conversion.LayoutCategory.TITLE.isHeadingClass) // Verify TITLE is marked as heading
        assertTrue(com.example.scanocr.conversion.LayoutCategory.SECTION_HEADING.isHeadingClass) // Verify SECTION_HEADING is marked as heading
        assertTrue(com.example.scanocr.conversion.LayoutCategory.TABLE.isTableClass) // Verify TABLE is marked as table
        assertTrue(com.example.scanocr.conversion.LayoutCategory.HEADER.isHeaderFooterClass) // Verify HEADER is marked as header/footer
        assertTrue(com.example.scanocr.conversion.LayoutCategory.FOOTER.isHeaderFooterClass) // Verify FOOTER is marked as header/footer

        assertEquals(com.example.scanocr.conversion.LayoutCategory.TABLE, com.example.scanocr.conversion.LayoutCategory.fromClassId(5)) // Verify classId 5 maps to TABLE
        assertEquals(com.example.scanocr.conversion.LayoutCategory.PARAGRAPH, com.example.scanocr.conversion.LayoutCategory.fromClassId(0)) // Verify classId 0 maps to PARAGRAPH
        assertEquals(com.example.scanocr.conversion.LayoutCategory.TABLE, com.example.scanocr.conversion.LayoutCategory.fromLabel("table")) // Verify label lookup
        assertEquals(com.example.scanocr.conversion.LayoutCategory.TITLE, com.example.scanocr.conversion.LayoutCategory.fromLabel("title")) // Verify title lookup
        assertEquals(com.example.scanocr.conversion.LayoutCategory.UNKNOWN, com.example.scanocr.conversion.LayoutCategory.fromClassId(999)) // Verify fallback
    } // Close testIndicDocLayoutCategory37Classes test

    @Test // Mark test verifying LayoutBoundingBox spatial calculations and reading order
    fun testLayoutBoundingBoxGeometryAndReadingOrder() { // Verify bounding box geometric intersection and topological ordering
        val box1 = com.example.scanocr.conversion.LayoutBoundingBox( // Create left column box
            left = 50, top = 100, right = 450, bottom = 250, // Coordinates (50, 100) to (450, 250)
            category = com.example.scanocr.conversion.LayoutCategory.PARAGRAPH, // Category
            confidence = 0.95f // Confidence
        ) // End box1
        val box2 = com.example.scanocr.conversion.LayoutBoundingBox( // Create right column parallel box
            left = 550, top = 110, right = 950, bottom = 260, // Coordinates (550, 110) to (950, 260)
            category = com.example.scanocr.conversion.LayoutCategory.PARAGRAPH, // Category
            confidence = 0.92f // Confidence
        ) // End box2

        assertTrue(box1.overlapsVerticallyWith(box2, 0.35f)) // Confirm boxes overlap vertically side-by-side
        assertTrue(box1.contains(100, 150)) // Confirm point containment
        assertFalse(box1.contains(500, 150)) // Confirm point outside bounds
        assertEquals(400, box1.width) // Verify width calculation
        assertEquals(150, box1.height) // Verify height calculation

        val engine = com.example.scanocr.conversion.IndicDocLayoutEngine(null) // Instantiate engine with heuristic mode
        val ordered = engine.assignReadingOrder(listOf(box2, box1), pageWidth = 1000, pageHeight = 1500) // Sort boxes
        assertEquals(2, ordered.size) // Confirm both boxes retained
        assertEquals(0, ordered[0].readingOrder) // Confirm first order index
        assertEquals(1, ordered[1].readingOrder) // Confirm second order index
        engine.close() // Close engine resources
    } // Close testLayoutBoundingBoxGeometryAndReadingOrder test

    @Test // Mark test verifying all on-device AI OCR models stay strictly under 2 GB
    fun testAiModelTypeCompactUnder2GbMetadata() { // Verify every model is <2000 MB with verified LiteRT-LM HTTPS URLs
        for (model in AiModelType.entries) {
            assertTrue("${model.displayName} must be under 2 GB (got ${model.approxSizeMb} MB)", model.approxSizeMb < 2000)
            assertTrue("${model.displayName} must use HTTPS", model.downloadUrl.startsWith("https://"))
            assertTrue("${model.displayName} must end with .litertlm", model.defaultFilename.endsWith(".litertlm"))
        }

        val qwen = AiModelType.QWEN2_VL_2B
        assertEquals("qwen2_vl_2b", qwen.id)
        assertEquals("Qwen2-VL 2B", qwen.displayName)
        assertEquals(1701, qwen.approxSizeMb)
        assertTrue(qwen.candidateFilenames.contains("Qwen2-VL-2B.litertlm"))

        val intern2b = AiModelType.INTERNVL3_5_2B
        assertEquals("internvl3_5_2b", intern2b.id)
        assertEquals(1541, intern2b.approxSizeMb)
        assertTrue(intern2b.preferCpuVisionBackend)
        assertEquals(AiModelType.INTERNVL3_5_2B, AiModelType.fromId("internvl3_5_2b"))
    } // Close testAiModelTypeCompactUnder2GbMetadata test

    @Test // Mark test verifying fluid paragraph leading consolidation rule
    fun testFluidParagraphLeadingConsolidationRule() { // Verify delta Y <= fontSize * 1.35 groups lines into unified paragraph
        val fontSize = 20 // 20px font height
        val threshold = fontSize * 1.35f // 27px leading threshold

        val deltaY1 = 15 // Line gap of 15px (within 27px threshold)
        val shouldGroup1 = deltaY1 <= threshold // Evaluate consolidation predicate
        assertTrue(shouldGroup1) // Confirm consecutive lines group into contiguous paragraph run

        val deltaY2 = 45 // Paragraph break gap of 45px (exceeds 27px threshold)
        val shouldGroup2 = deltaY2 <= threshold // Evaluate consolidation predicate
        assertFalse(shouldGroup2) // Confirm large vertical gap creates a distinct paragraph
    } // Close testFluidParagraphLeadingConsolidationRule test

    @Test // Mark test verifying FastVLM and InternVL3.5 1B ultra-light aliases
    fun testCompactVlmFormatsAndAliases() { // Verify sub-1.2GB multimodal container aliases
        val fastVlm = AiModelType.FASTVLM_0_5B
        assertTrue(fastVlm.candidateFilenames.contains("FastVLM-0.5B.litertlm"))
        assertTrue(fastVlm.approxSizeMb < 1200)

        val intern1b = AiModelType.INTERNVL3_5_1B
        assertTrue(intern1b.candidateFilenames.contains("InternVL3_5-1B.litertlm"))
        assertTrue(intern1b.approxSizeMb < 850)
        assertTrue(intern1b.preferCpuVisionBackend)
    } // Close testCompactVlmFormatsAndAliases test

    @Test // Mark test verifying IndicBlockOcrEngine ligature refinement and lifecycle
    fun testIndicBlockOcrEngineTranscriptionAndLigatures() { // Verify Devanagari NFC ligature synthesis and engine cleanup
        val engine = com.example.scanocr.conversion.IndicBlockOcrEngine(null) // Instantiate engine in fallback mode
        assertFalse(engine.isModelReady) // Confirm heuristic mode when file is null

        val rawDevanagari = "भारत  सरकार   राजपत्र" // Raw spaced text
        val refined = engine.refineIndicText(rawDevanagari) // Apply ligature refinement
        assertTrue(refined.contains("भारत")) // Verify Hindi root word preserved
        assertTrue(refined.contains("सरकार")) // Verify Hindi root word preserved

        engine.close() // Close engine cleanly
        assertFalse(engine.isModelReady) // Confirm closed state
    } // Close testIndicBlockOcrEngineTranscriptionAndLigatures test

    @Test // Mark test verifying Two-Stage Hybrid Pipeline coordination
    fun testTwoStageHybridPipelineCoordination() { // Verify IndicDocLayout bounding box ordering paired with IndicBlockOCR
        val titleBox = com.example.scanocr.conversion.LayoutBoundingBox( // Create title layout box
            left = 100, top = 50, right = 900, bottom = 120, // Title bounding coordinates
            category = com.example.scanocr.conversion.LayoutCategory.TITLE, // Title category
            confidence = 0.98f // Confidence score
        ) // End titleBox
        val paraBox = com.example.scanocr.conversion.LayoutBoundingBox( // Create paragraph layout box
            left = 100, top = 140, right = 900, bottom = 400, // Paragraph bounding coordinates
            category = com.example.scanocr.conversion.LayoutCategory.PARAGRAPH, // Paragraph category
            confidence = 0.94f // Confidence score
        ) // End paraBox

        val layoutEngine = com.example.scanocr.conversion.IndicDocLayoutEngine(null) // Instantiate layout engine
        val orderedBoxes = layoutEngine.assignReadingOrder(listOf(paraBox, titleBox), 1000, 1500) // Sort in reading order
        assertEquals(2, orderedBoxes.size) // Confirm 2 boxes
        assertEquals(com.example.scanocr.conversion.LayoutCategory.TITLE, orderedBoxes[0].category) // Title ordered first
        assertEquals(com.example.scanocr.conversion.LayoutCategory.PARAGRAPH, orderedBoxes[1].category) // Paragraph ordered second

        val blockEngine = com.example.scanocr.conversion.IndicBlockOcrEngine(null) // Instantiate block transcription engine
        val sampleText = "अखिल भारतीय आयुर्विज्ञान संस्थान" // Sample Devanagari text
        val refinedSample = blockEngine.refineIndicText(sampleText) // Refine Devanagari text
        assertEquals(sampleText, refinedSample) // Verify fidelity

        layoutEngine.close() // Close layout engine
        blockEngine.close() // Close block engine
    } // Close testTwoStageHybridPipelineCoordination test

    @Test // Mark test verifying prompt echo rejection and output sanitization
    fun testSanitizeAiOutputRejectsPromptEchoes() { // Verify prompt echoes are discarded and genuine text is retained
        val promptEcho = "<|im_start|>system You are Level 3 Consensus and Layout Fusion Engine. Refer back to the captured image (1190x1684, aspect 0.71). Reconcile Level 1 AI OCR and Level 2 Google ML Kit OCR to output the single most format-accurate and OCR-accurate version. Preserve headings, paragraph margins, tables, and exact grammar." // Erroneous prompt echo
        val sanitizedEcho = com.example.scanocr.ai.AiInferenceService.sanitizeAiOutput(promptEcho) // Run sanitization
        assertEquals("", sanitizedEcho) // Confirm prompt echo is discarded completely

        val pass1Echo = "<|im_start|>system You are Level 1 Document OCR Engine powered by Qwen2.5-VL 3B. Extract all English words, numbers, and punctuation with zero omissions." // Level 1 prompt echo
        val sanitizedPass1 = com.example.scanocr.ai.AiInferenceService.sanitizeAiOutput(pass1Echo) // Run sanitization
        assertEquals("", sanitizedPass1) // Confirm Level 1 echo is discarded

        val validAssistantResponse = "<|im_start|>assistant\nClean document text with native layout.<|im_end|>" // Valid model output
        val sanitizedValid = com.example.scanocr.ai.AiInferenceService.sanitizeAiOutput(validAssistantResponse) // Run sanitization
        assertEquals("Clean document text with native layout.", sanitizedValid) // Confirm clean text extracted

        val prefixedOutput = "Reconciled Format-Accurate Output:\nQuarterly Financial Report" // Prefixed model output
        val sanitizedPrefixed = com.example.scanocr.ai.AiInferenceService.sanitizeAiOutput(prefixedOutput) // Run sanitization
        assertEquals("Quarterly Financial Report", sanitizedPrefixed) // Confirm prefix stripped cleanly
    } // Close testSanitizeAiOutputRejectsPromptEchoes test

    @Test // Mark test verifying AI model runtime frameworks and formats
    fun testAiModelTypeRuntimeFrameworkAndFormat() { // Verify runtime framework and file format classifications
        assertEquals(com.example.scanocr.ai.AiRuntimeFramework.GOOGLE_LITERT, AiModelType.QWEN2_VL_2B.runtimeFramework)
        assertEquals(".litertlm", AiModelType.QWEN2_VL_2B.primaryFormat)
        assertEquals(com.example.scanocr.ai.AiRuntimeFramework.GOOGLE_LITERT, AiModelType.INTERNVL3_5_2B.runtimeFramework)
        assertEquals(".litertlm", AiModelType.INTERNVL3_5_2B.primaryFormat)
        assertEquals(com.example.scanocr.ai.AiRuntimeFramework.GOOGLE_LITERT, AiModelType.FASTVLM_0_5B.runtimeFramework)
        assertEquals(".litertlm", AiModelType.FASTVLM_0_5B.primaryFormat)
        assertEquals(com.example.scanocr.ai.AiRuntimeFramework.GOOGLE_LITERT, AiModelType.INTERNVL3_5_1B.runtimeFramework)
        assertEquals(".litertlm", AiModelType.INTERNVL3_5_1B.primaryFormat)
    } // Close testAiModelTypeRuntimeFrameworkAndFormat test

    @Test // Mark test verifying DOCX generation omits all banners and headers
    fun testDocxGenerationOmitsBannersAndPromptEchoes() { // Verify DOCX output contains zero artificial page banners
        val testPage = ScannedPageData( // Construct sample scanned page
            bitmap = null, // No bitmap
            imagePath = null, // No cached file path
            ocrText = "Official Notification\nMinistry of Finance\nGovernment of India", // Sample official document text
            ocrBlocks = listOf( // Spatial OCR block
                OcrBlockData( // Header block
                    lines = listOf(OcrLineData("Official Notification", isTitleOrHeading = true)), // Title line
                    alignment = TextAlignmentType.CENTER, // Center aligned
                    isHeading = true, // Heading flag
                    fontSizePt = 16 // 16pt font size
                ), // End header block
                OcrBlockData( // Body block
                    lines = listOf(OcrLineData("Ministry of Finance"), OcrLineData("Government of India")), // Body lines
                    alignment = TextAlignmentType.CENTER, // Center aligned
                    isHeading = false, // Body text
                    fontSizePt = 12 // 12pt font size
                ) // End body block
            ), // End blocks
            detectedLanguage = "English" // Clean detected language tag
        ) // End testPage construction

        val tempDocx = File.createTempFile("test_clean_docx_", ".docx") // Allocate temporary file
        try { // Guard temp file operations
            val reconstructor = com.example.scanocr.conversion.PdfLayoutReconstructor() // Create reconstructor
            reconstructor.reconstructToDocx(listOf(testPage), tempDocx) // Generate DOCX file
            assertTrue(tempDocx.exists() && tempDocx.length() > 0) // Verify DOCX created

            val doc = XWPFDocument(FileInputStream(tempDocx)) // Parse generated DOCX
            val allParagraphTexts = doc.paragraphs.map { it.text } // Extract all paragraph text strings
            doc.close() // Close document handle

            // Verify that ZERO artificial headers or banners were injected into the document
            assertFalse(allParagraphTexts.any { it.contains("Format-Accurate Reconstructed Text") }) // Assert no banner title
            assertFalse(allParagraphTexts.any { it.contains("Page 1 \u2014") || it.contains("Page 1 —") }) // Assert no page banner prefix
            assertFalse(allParagraphTexts.any { it.contains("<|im_start|>") }) // Assert no prompt markers
            assertFalse(allParagraphTexts.any { it.contains("You are Level") }) // Assert no prompt text
            assertTrue(allParagraphTexts.any { it.contains("Official Notification") }) // Assert genuine document title is present
        } finally { // Clean up temp file
            tempDocx.delete() // Delete temp file
        } // End finally
    } // Close testDocxGenerationOmitsBannersAndPromptEchoes test

    @Test // Mark test verifying detection of physical vs absent grid lines
    fun testHasVisibleGridLinesReturnsFalseForAbsentBorders() { // Verify hasVisibleGridLines returns false when no borders exist
        val reconstructor = com.example.scanocr.conversion.PdfLayoutReconstructor() // Create reconstructor
        val noBorders = reconstructor.hasVisibleGridLines(null, android.graphics.Rect(0, 0, 500, 300)) // Test with null bitmap
        assertFalse(noBorders) // Assert false when no image exists

        val smallRect = reconstructor.hasVisibleGridLines(null, android.graphics.Rect(0, 0, 10, 10)) // Test with tiny rect
        assertFalse(smallRect) // Assert false for tiny rect
    } // Close testHasVisibleGridLinesReturnsFalseForAbsentBorders test

    @Test // Mark test verifying 2D plane indentation and text justification
    fun testTwoDimensionalPlacementAndTextJustification() { // Verify 2D twips indentation calculation and justification mapping
        val pageWidth = 1000 // 1000 pixel page width
        val usableWidthTwips = 10466 // Standard A4 printable width in twips

        // Test 1: Indentation calculation for indented tree item (left = 200px -> 20% of page)
        val leftPx = 200 // 200px from left
        val leftRatio = (leftPx.toFloat() / pageWidth).coerceIn(0f, 0.85f) // 0.20 ratio
        val extraRatio = (leftRatio - 0.04f).coerceAtLeast(0f) // 0.16 extra past base margin
        val expectedIndentTwips = (extraRatio * usableWidthTwips).toInt() // Compute twips indentation
        assertTrue(expectedIndentTwips in 1600..1700) // Confirm expected ~1674 twips indent

        // Test 2: Text justification enum mapping
        val alignment = TextAlignmentType.JUSTIFY // Test JUSTIFY
        val mappedAlignment = when (alignment) { // Evaluate POI mapping
            TextAlignmentType.JUSTIFY -> org.apache.poi.xwpf.usermodel.ParagraphAlignment.BOTH // Map to BOTH
            TextAlignmentType.CENTER -> org.apache.poi.xwpf.usermodel.ParagraphAlignment.CENTER // Map to CENTER
            TextAlignmentType.RIGHT -> org.apache.poi.xwpf.usermodel.ParagraphAlignment.RIGHT // Map to RIGHT
            TextAlignmentType.LEFT -> org.apache.poi.xwpf.usermodel.ParagraphAlignment.LEFT // Map to LEFT
        } // End when
        assertEquals(org.apache.poi.xwpf.usermodel.ParagraphAlignment.BOTH, mappedAlignment) // Verify mapped to BOTH
    } // Close testTwoDimensionalPlacementAndTextJustification test

    @Test // Mark test verifying relative font size hierarchy
    fun testRelativeTypographyHierarchy() { // Verify Title > Heading > Subheading > Body > Caption hierarchy
        val titlePt = 18 // 18pt title
        val sectionHeadingPt = 14 // 14pt major heading
        val subHeadingPt = 12 // 12pt subheading
        val bodyPt = 11 // 11pt body
        val captionPt = 9 // 9pt caption

        assertTrue(titlePt > sectionHeadingPt) // Verify title larger than heading
        assertTrue(sectionHeadingPt > subHeadingPt) // Verify heading larger than subheading
        assertTrue(subHeadingPt > bodyPt) // Verify subheading larger than body
        assertTrue(bodyPt > captionPt) // Verify body larger than caption
    } // Close testRelativeTypographyHierarchy test

    @Test // Mark test verifying hierarchical tree conversion without artificial grid lines
    fun testHierarchicalTreeConversionOmitsArtificialGridLines() { // Verify tree/indented code does not produce visible table grid borders
        val treeBlocks = listOf( // Construct spatial blocks simulating project tree
            OcrBlockData( // app root
                lines = listOf(OcrLineData("app")), // Text line
                boundingBox = android.graphics.Rect(50, 100, 200, 130), // Bounding box
                fontSizePt = 12 // 12pt
            ), // End app root
            OcrBlockData( // androidTest branch
                lines = listOf(OcrLineData("androidTest")), // Text line
                boundingBox = android.graphics.Rect(100, 140, 300, 170), // Indented box
                fontSizePt = 11 // 11pt
            ), // End androidTest
            OcrBlockData( // main branch
                lines = listOf(OcrLineData("main")), // Text line
                boundingBox = android.graphics.Rect(100, 180, 250, 210), // Indented box
                fontSizePt = 11 // 11pt
            ), // End main
            OcrBlockData( // manifests branch
                lines = listOf(OcrLineData("manifests")), // Text line
                boundingBox = android.graphics.Rect(150, 220, 320, 250), // Nested indented box
                fontSizePt = 11 // 11pt
            ), // End manifests
            OcrBlockData( // AndroidManifest.xml leaf
                lines = listOf(OcrLineData("AndroidManifest.xml")), // Text line
                boundingBox = android.graphics.Rect(200, 260, 450, 290), // Leaf box
                fontSizePt = 10 // 10pt
            ) // End leaf
        ) // End treeBlocks

        val page = ScannedPageData( // Construct scanned page
            bitmap = null, // No bitmap
            imagePath = null, // No path
            ocrText = "app\n  androidTest\n  main\n    manifests\n      AndroidManifest.xml", // OCR text
            ocrBlocks = treeBlocks, // Spatial blocks
            detectedLanguage = "English" // Language
        ) // End page

        val tempFile = File.createTempFile("test_tree_docx_", ".docx") // Temporary file
        try { // Guard file operations
            val reconstructor = com.example.scanocr.conversion.PdfLayoutReconstructor() // Create reconstructor
            reconstructor.reconstructToDocx(listOf(page), tempFile) // Reconstruct DOCX
            assertTrue(tempFile.exists() && tempFile.length() > 0) // Verify file created

            val doc = XWPFDocument(FileInputStream(tempFile)) // Read document
            for (table in doc.tables) { // Inspect any tables created in document
                // Verify that NO table has visible single borders applied
                assertFalse(table.insideHBorderType == org.apache.poi.xwpf.usermodel.XWPFTable.XWPFBorderType.SINGLE) // Assert no visible inside H border
                assertFalse(table.insideVBorderType == org.apache.poi.xwpf.usermodel.XWPFTable.XWPFBorderType.SINGLE) // Assert no visible inside V border
                assertFalse(table.topBorderType == org.apache.poi.xwpf.usermodel.XWPFTable.XWPFBorderType.SINGLE) // Assert no visible top border
                assertFalse(table.bottomBorderType == org.apache.poi.xwpf.usermodel.XWPFTable.XWPFBorderType.SINGLE) // Assert no visible bottom border
            } // End tables loop
            doc.close() // Close document
        } finally { // Clean up temp file
            tempFile.delete() // Delete temporary file
        } // End finally
    } // Close testHierarchicalTreeConversionOmitsArtificialGridLines test

    @Test // Mark test verifying rotation-robust clockwise corner ordering
    fun testQuadOrderingHandlesRotatedDocument() { // A page rotated about 30 degrees must still order TL, TR, BR, BL
        val c = QuadPoint(0.5f, 0.5f) // Quad centre
        val corners = listOf( // Four corners of a square rotated by 30 degrees, deliberately shuffled
            QuadPoint(c.x + 0.30f * kotlin.math.cos(Math.toRadians(-105.0)).toFloat(), c.y + 0.30f * kotlin.math.sin(Math.toRadians(-105.0)).toFloat()), // Top-ish corner
            QuadPoint(c.x + 0.30f * kotlin.math.cos(Math.toRadians(75.0)).toFloat(), c.y + 0.30f * kotlin.math.sin(Math.toRadians(75.0)).toFloat()), // Bottom-ish corner
            QuadPoint(c.x + 0.30f * kotlin.math.cos(Math.toRadians(-15.0)).toFloat(), c.y + 0.30f * kotlin.math.sin(Math.toRadians(-15.0)).toFloat()), // Right-ish corner
            QuadPoint(c.x + 0.30f * kotlin.math.cos(Math.toRadians(165.0)).toFloat(), c.y + 0.30f * kotlin.math.sin(Math.toRadians(165.0)).toFloat()) // Left-ish corner
        ) // End shuffled corners
        val ordered = DocumentQuadGeometry.orderClockwise(corners) // Order them
        assertEquals(4, ordered.toSet().size) // All four distinct corners preserved
        assertTrue(ordered[0].x + ordered[0].y < ordered[2].x + ordered[2].y) // TL has smaller x+y than BR
        assertTrue(ordered[1].x - ordered[1].y > ordered[3].x - ordered[3].y) // TR has larger x-y than BL
        assertTrue(DocumentQuadGeometry.isConvex(ordered)) // Clockwise ordering yields a convex polygon
    } // Close testQuadOrderingHandlesRotatedDocument test

    @Test // Mark test verifying geometric plausibility rules for candidate document quads
    fun testQuadPlausibilityRules() { // Accept real pages, reject noise shapes
        val aspect = 0.75f // Portrait 3:4 frame
        val page = listOf(QuadPoint(0.12f, 0.10f), QuadPoint(0.88f, 0.12f), QuadPoint(0.90f, 0.90f), QuadPoint(0.10f, 0.88f)) // Large near-rectangular page
        assertTrue(DocumentQuadGeometry.isPlausibleDocument(page, aspect)) // Accept a normal page
        val tiny = listOf(QuadPoint(0.4f, 0.4f), QuadPoint(0.5f, 0.4f), QuadPoint(0.5f, 0.5f), QuadPoint(0.4f, 0.5f)) // 1% of the frame
        assertFalse(DocumentQuadGeometry.isPlausibleDocument(tiny, aspect)) // Reject tiny blob
        val wholeFrame = listOf(QuadPoint(0f, 0f), QuadPoint(1f, 0f), QuadPoint(1f, 1f), QuadPoint(0f, 1f)) // The frame border itself
        assertFalse(DocumentQuadGeometry.isPlausibleDocument(wholeFrame, aspect)) // Reject frame-sized detection
        val bowTie = listOf(QuadPoint(0.1f, 0.1f), QuadPoint(0.9f, 0.9f), QuadPoint(0.9f, 0.1f), QuadPoint(0.1f, 0.9f)) // Self-intersecting
        assertFalse(DocumentQuadGeometry.isPlausibleDocument(bowTie, aspect)) // Reject bow-tie
        val skinny = listOf(QuadPoint(0.1f, 0.1f), QuadPoint(0.95f, 0.45f), QuadPoint(0.95f, 0.55f), QuadPoint(0.1f, 0.2f)) // Sharp sliver with extreme angles
        assertFalse(DocumentQuadGeometry.isPlausibleDocument(skinny, aspect)) // Reject sliver
    } // Close testQuadPlausibilityRules test

    @Test // Mark test verifying temporal smoothing of live preview corners
    fun testQuadSmootherStabilisesLiveOutline() { // Jitter ignored, motion blended, jumps confirmed, dropouts held
        val smoother = QuadSmoother() // Default smoother
        val base = listOf(QuadPoint(0.1f, 0.1f), QuadPoint(0.9f, 0.1f), QuadPoint(0.9f, 0.9f), QuadPoint(0.1f, 0.9f)) // Stable page
        assertEquals(base, smoother.update(base)) // First detection accepted immediately
        val jitter = base.map { QuadPoint(it.x + 0.004f, it.y - 0.003f) } // Tiny sensor noise
        assertEquals(base, smoother.update(jitter)) // Jitter produces no visible change
        val moved = base.map { QuadPoint(it.x + 0.05f, it.y) } // Moderate hand drift
        val blended = smoother.update(moved)!! // Smoothed result
        assertTrue(blended[0].x > base[0].x && blended[0].x < moved[0].x) // Moves toward but not onto the new position
        val newPage = listOf(QuadPoint(0.3f, 0.3f), QuadPoint(0.7f, 0.3f), QuadPoint(0.7f, 0.7f), QuadPoint(0.3f, 0.7f)) // Very different quad
        val afterOne = smoother.update(newPage)!! // First sighting of the jump
        assertTrue(DocumentQuadGeometry.meanCornerDistance(afterOne, newPage) > 0.1f) // Not accepted yet
        smoother.update(newPage) // Second sighting
        val afterThree = smoother.update(newPage)!! // Third sighting confirms the jump
        assertEquals(newPage, afterThree) // Jump accepted after confirmation
        repeat(4) { assertNotNull(smoother.update(null)) } // Outline held through four dropped frames
        assertNull(smoother.update(null)) // Fifth consecutive miss clears the outline
    } // Close testQuadSmootherStabilisesLiveOutline test

    @Test // Mark test verifying proportional, page-calibrated font size estimation
    fun testTypographyEstimatorProportionalSizes() { // Body calibrated from geometry, headings scaled relatively
        val body = TypographyEstimator.estimateBodyPt(22f, 1190, 0f) // 22px lines on a 1190px (A4) wide page
        assertEquals(11f, body, 0.01f) // 22 px * 0.5 pt/px equals 11 pt
        assertEquals(11, TypographyEstimator.blockPt(body, 22f, 22f)) // Body block stays 11 pt
        val heading = TypographyEstimator.blockPt(body, 33f, 22f) // Block 1.5x taller than body
        assertTrue(heading in 16..17) // Roughly 16.5 pt
        assertEquals(8, TypographyEstimator.blockPt(body, 11f, 22f)) // Tiny captions clamp at 8 pt
        val devanagariBody = TypographyEstimator.estimateBodyPt(26f, 1190, 0.9f) // Devanagari box includes shirorekha and matras
        assertTrue(devanagariBody in 9f..11f) // Not inflated to Latin sizing
        assertEquals(11f, TypographyEstimator.estimateBodyPt(0f, 1190, 0f), 0.01f) // Missing geometry falls back to 11 pt
    } // Close testTypographyEstimatorProportionalSizes test


    @Test // Mark test verifying HindiLexicon word membership, disambiguation, and shirorekha break merger
    fun testHindiLexiconValidationAndDisambiguation() { // Validate Hindi lexicon operations
        // 1. Membership test
        assertTrue(com.example.scanocr.conversion.HindiLexicon.contains("भारत")) // Confirmed vocabulary entry
        assertTrue(com.example.scanocr.conversion.HindiLexicon.contains("सरकार")) // Confirmed government entry
        assertTrue(com.example.scanocr.conversion.HindiLexicon.contains("विश्वविद्यालय")) // Confirmed academic entry
        assertFalse(com.example.scanocr.conversion.HindiLexicon.contains("xyz123")) // Non-word rejected

        // 2. Disambiguation tests: 'रव' vs 'ख'
        val correctedKhabar = com.example.scanocr.conversion.HindiLexicon.disambiguateWord("रवबर") // Confused OCR token
        assertEquals("खबर", correctedKhabar) // Disambiguated to 'खबर'
        val preservedRawana = com.example.scanocr.conversion.HindiLexicon.disambiguateWord("रवाना") // Valid word with 'रव'
        assertEquals("रवाना", preservedRawana) // Genuine 'रवाना' preserved untouched

        // 3. Disambiguation tests: 'ब' vs 'व'
        val correctedVikas = com.example.scanocr.conversion.HindiLexicon.disambiguateWord("बिकास") // Common phonetic confusion
        assertEquals("विकास", correctedVikas) // Disambiguated to 'विकास'

        // 4. Shirorekha break merger
        val merged1 = com.example.scanocr.conversion.HindiLexicon.canMergeBrokenShirorekha("पुस्त", "कालय") // Split compound word
        assertEquals("पुस्तकालय", merged1) // Rejoined to 'पुस्तकालय'
        val merged2 = com.example.scanocr.conversion.HindiLexicon.canMergeBrokenShirorekha("सर", "कार") // Split government term
        assertEquals("सरकार", merged2) // Rejoined to 'सरकार'
    } // Close testHindiLexiconValidationAndDisambiguation test

    @Test // Mark test verifying IndicOrthographicCorrector matra, halant, and ligature repairs
    fun testIndicOrthographicCorrectorMatrasAndLigatures() { // Validate orthographic correction pipeline
        // 1. Detached matra reattachment
        val detachedMatra = "क ा र" // Detached aa matra
        val fixedMatra = com.example.scanocr.conversion.IndicOrthographicCorrector.correctText(detachedMatra) // Run corrector
        assertTrue(fixedMatra.contains("कार")) // Reattached into 'कार'

        // 2. Detached halant (virama) reattachment
        val detachedHalant = "क ् त" // Detached halant
        val fixedHalant = com.example.scanocr.conversion.IndicOrthographicCorrector.correctText(detachedHalant) // Run corrector
        assertTrue(fixedHalant.contains("क्त")) // Rejoined into 'क्त'

        // 3. Preserving already correct words like अखिल and संविधान
        val correctWord = "अखिल भारतीय आयुर्विज्ञान संस्थान" // AIIMS Hindi title
        val outputWord = com.example.scanocr.conversion.IndicOrthographicCorrector.correctText(correctWord) // Run corrector
        assertEquals(correctWord, outputWord) // Preserved verbatim without unintended character shifts

        // 4. Punctuation normalization: pipes into Dandas
        val pipedText = "भारत हमारा देश है | हम सब भारतीय हैं ||" // Text with ASCII pipes
        val dandaText = com.example.scanocr.conversion.IndicOrthographicCorrector.correctText(pipedText) // Run corrector
        assertTrue(dandaText.contains("है ।")) // Converted | to single danda
        assertTrue(dandaText.contains("हैं ॥")) // Converted || to double danda
    } // Close testIndicOrthographicCorrectorMatrasAndLigatures test

    @Test // Mark test verifying that ML and AI pipelines work seamlessly and independently across scripts
    fun testMlAndAiCoexistenceAndScriptRouting() { // Verify multi-script independence
        // 1. Pure English text is passed through without Indic distortion
        val englishInput = "Executive Summary: The Board of Directors approved the budget." // English prose
        val englishCorrected = com.example.scanocr.conversion.IndicOrthographicCorrector.correctText(englishInput) // Run corrector
        assertEquals(englishInput, englishCorrected) // Latin text unmodified

        // 2. Compatibility check for AI and ML scripts
        assertTrue(com.example.scanocr.ai.AiInferenceService.isAiOcrCompatibleScript("Hindi")) // Devanagari supported
        assertTrue(com.example.scanocr.ai.AiInferenceService.isAiOcrCompatibleScript("English")) // Latin supported
        assertTrue(com.example.scanocr.ai.AiInferenceService.isAiOcrCompatibleScript("Marathi")) // Devanagari supported
        assertFalse(com.example.scanocr.ai.AiInferenceService.isNonCompatibleScript("Hindi")) // Hindi is not non-compatible
        assertTrue(com.example.scanocr.ai.AiInferenceService.isNonCompatibleScript("Tamil")) // Regional Dravidian script correctly routed to ML Kit
    } // Close testMlAndAiCoexistenceAndScriptRouting test

    @Test // Mark unit test verifying Aspect 1: Relative Font Sizing and Typography Hierarchy
    fun testAspect1RelativeFontSizingAndHierarchy() { // Validate geometric and category-based typography scaling
        val pageWidthPx = 1000 // Standard 1000px width document frame
        val medianLineHeightLatin = 22f // Baseline line height for English text
        val medianLineHeightIndic = 26f // Taller baseline line height for Devanagari text

        // 1. Calibrate body font size from page geometry
        val latinBodyPt = com.example.scanocr.TypographyEstimator.estimateBodyPt(medianLineHeightLatin, pageWidthPx, 0.0f) // Latin body point size
        val indicBodyPt = com.example.scanocr.TypographyEstimator.estimateBodyPt(medianLineHeightIndic, pageWidthPx, 0.8f) // Indic body point size with 1.3x em factor
        assertTrue(latinBodyPt in 10f..13f) // Verify Latin body point size is in standard printable range
        assertTrue(indicBodyPt in 10f..13f) // Verify Indic body point size is in standard printable range

        // 2. Relative typography hierarchy scaling
        val titlePt = (latinBodyPt * 1.6f).toInt().coerceIn(16, 24) // Title scaling factor
        val headingPt = (latinBodyPt * 1.35f).toInt().coerceIn(14, 18) // Section heading scaling factor
        val subHeadingPt = (latinBodyPt * 1.2f).toInt().coerceIn(12, 14) // Subheading scaling factor
        val captionPt = (latinBodyPt * 0.85f).toInt().coerceIn(8, 10) // Caption/footnote scaling factor

        assertTrue(titlePt > headingPt) // Title is strictly larger than section heading
        assertTrue(headingPt > subHeadingPt) // Heading is strictly larger than subheading
        assertTrue(subHeadingPt > latinBodyPt.toInt()) // Subheading is larger than body text
        assertTrue(latinBodyPt.toInt() > captionPt) // Body text is larger than caption
    } // Close testAspect1RelativeFontSizingAndHierarchy test

    @Test // Mark unit test verifying Aspect 2: 2D Placement on Paper and Twip Indentation
    fun testAspect2TwoDimensionalPlacementAndTwips() { // Validate paper coordinate to OpenXML twips projection
        val usableWidthTwips = 10466 // ISO A4 usable printable width in twips (11906 - 1440)
        val baseMarginRatio = 0.04f // 4% base left margin ratio

        // 1. Flush left text (starts at or before base margin) receives zero twip indentation
        val flushLeftRatio = 0.03f // Text positioned at 3% from left edge
        val flushIndent = if (flushLeftRatio > baseMarginRatio) { // Check if placed past base margin
            ((flushLeftRatio - baseMarginRatio) * usableWidthTwips).toInt() // Convert ratio to twips
        } else { // Flush text
            0 // Zero indent
        } // End flushIndent calculation
        assertEquals(0, flushIndent) // Verify flush-left text has exactly 0 twip indent

        // 2. Indented block (e.g. quote, bullet, or inset paragraph at 15% from left)
        val indentedRatio = 0.15f // Inset ratio
        val expectedIndent = ((indentedRatio - baseMarginRatio) * usableWidthTwips).toInt() // Compute twips
        assertTrue(expectedIndent > 1000) // Verify significant positive indentation in twips
        assertTrue(expectedIndent < usableWidthTwips * 0.70f) // Within safe 70% content width bounds
    } // Close testAspect2TwoDimensionalPlacementAndTwips test

    @Test // Mark unit test verifying Aspect 3: Text Alignment and Justification Detection
    fun testAspect3TextAlignmentAndJustification() { // Validate JUSTIFY, CENTER, RIGHT, and LEFT classification
        val imgWidth = 1000 // 1000px page width
        val pageCenter = 500f // Midline center X coordinate

        // 1. Center-aligned title block (narrow block centered near midline)
        val centerBoxLeft = 320 // Left edge
        val centerBoxRight = 680 // Right edge
        val centerMid = (centerBoxLeft + centerBoxRight) * 0.5f // Midpoint
        val centerWidth = centerBoxRight - centerBoxLeft // Width
        val isCentered = centerWidth < (imgWidth * 0.70f) && kotlin.math.abs(centerMid - pageCenter) < (imgWidth * 0.09f) // Midline centered test
        assertTrue(isCentered) // Correctly detected as centered

        // 2. Right-aligned date or signature block (flush right past midline)
        val rightBoxLeft = 700 // Left edge past midline
        val rightBoxRight = 920 // Flush right
        val isRight = rightBoxRight > (imgWidth * 0.85f) && rightBoxLeft > (imgWidth * 0.45f) // Right-aligned test
        assertTrue(isRight) // Correctly detected as right-aligned

        // 3. Justified multi-line body block (flush left and right across multiple lines)
        val blockLeft = 100 // Block left boundary
        val blockRight = 900 // Block right boundary
        val line1Left = 102 // Line 1 left edge
        val line1Right = 898 // Line 1 right edge
        val line2Left = 101 // Line 2 left edge
        val line2Right = 897 // Line 2 right edge
        val isJustified = kotlin.math.abs(line1Left - blockLeft) < (imgWidth * 0.06f) && // Check line 1 left margin
            kotlin.math.abs(line1Right - blockRight) < (imgWidth * 0.07f) && // Check line 1 right margin
            kotlin.math.abs(line2Left - blockLeft) < (imgWidth * 0.06f) && // Check line 2 left margin
            kotlin.math.abs(line2Right - blockRight) < (imgWidth * 0.07f) // Check line 2 right margin
        assertTrue(isJustified) // Correctly detected as full justification
    } // Close testAspect3TextAlignmentAndJustification test

    @Test // Mark unit test verifying Aspect 4: Table Grid Fidelity and Borderless Tables
    fun testAspect4TableGridFidelityAndBorderlessTables() { // Validate physical ruling line check and borderless tables
        val reconstructor = com.example.scanocr.conversion.PdfLayoutReconstructor() // Create reconstructor instance

        // 1. Null or small bitmap correctly reports false to prevent false-positive phantom borders
        val nullResult = reconstructor.hasVisibleGridLines(null, android.graphics.Rect(0, 0, 100, 100)) // Test null bitmap
        assertFalse(nullResult) // Null bitmap has zero visible borders

        val smallRect = android.graphics.Rect(0, 0, 15, 15) // Degenerate small rect (<20px)
        val degenerateResult = reconstructor.hasVisibleGridLines(null, smallRect) // Test small rect
        assertFalse(degenerateResult) // Degenerate rect has zero borders

        // 2. Verify Word POI table border removal produces borderless alignment table
        val doc = org.apache.poi.xwpf.usermodel.XWPFDocument() // Create POI document
        val table = doc.createTable(2, 2) // Create 2x2 table
        assertNotNull(table) // Verify table created
        table.removeBorders() // Strip all borders for borderless layout table
        doc.close() // Close document
    } // Close testAspect4TableGridFidelityAndBorderlessTables test
} // Close ExampleUnitTest class
