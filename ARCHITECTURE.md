# ScanOCR (`CatScanner_MinnieMunshi`) Architecture & Technical Specification 📐

This document specifies the system architecture, strict privacy and engine-separation invariants, component contracts, data pipelines, and verified design decisions powering the **ScanOCR** Android application.

---

## 🔒 Non-Negotiable Architectural Invariants

1. **100% On-Device / Zero Cloud OCR**: No image, crop, or text ever leaves the device for OCR, layout analysis, or translation.
2. **Three Selectable On-Device OCR Architectures & Strict Role Separation**:
   - **Option 4 — Hybrid Google ML Kit + Tesseract 5 Targeted Verification (`ProcessingEngine.ML_KIT`, Badge `⚡ ML+T`, Default)**: Google ML Kit (`Devanagari` + `Latin`) performs primary full-page recognition; **Tesseract 5 LSTM** (`tesseract4android:4.9.0`) verifies weak 2× line crops, zoomed numeric/PAN/GSTIN/date/currency tokens (with safe character whitelists), and faint missed-ink zones under strict anti-truncation voting guards (`TesseractVotingMath`).
   - **Option 1 + Option 2 — Pure Tesseract 5 + Leptonica + DocLayout-YOLO (`ProcessingEngine.TESSERACT`, Badge `◈ TESS`)**: **100% of text recognition runs on Tesseract 5 LSTM** with native **Leptonica** conditioning (`Skew.findSkew`, uniform-background-guarded `AdaptiveMap.backgroundNormMorph`, `Enhance.unsharpMasking`), **DocLayout-YOLO ONNX**, and layout-first per-table-cell OCR—**zero Google ML Kit OCR calls**.
   - **Compact `<2 GB` Vision AI Hybrid (`ProcessingEngine.AI`, Badge `✦ AI`)**: Adds layout-aware in-place Vision-Language Model escalation (`LiteRT-LM 0.19.1`) strictly for handwritten/severely degraded crops and missed handwritten ink zones on top of Option 4 Hybrid.
   - **Preserved OpenCV `4.12.0` Conditioning Boundary**: OpenCV is preserved strictly for optical image conditioning (camera quad tracking/warping, paper-border crop, Lab shadow flattening, blue-ink/Sauvola conditioning, horizontal/vertical ruled-line morphology) and physical table/figure geometry—**never for text recognition**. iText7 is used strictly for PDF `MediaBox` point sizes, native embedded graphic bounds, and sandwich PDF export.
3. **Zero AI Translation**: On-device Vision-Language Models (`LiteRT-LM`) and Tesseract 5 are dedicated strictly to OCR. **All translation runs exclusively via Google ML Kit Translate (`17.0.3`)** and **ML Kit Language ID (`17.0.6`)**, augmented by deterministic non-AI legal glossary/token masking (`TranslationGlossaryAndMasker`) and run-aware OOXML translation (`DocxRunTranslator`).
4. **Zero PaddleOCR & Compact `<2 GB` VLMs Only**: Only ungated `.litertlm` Vision models strictly under `2.0 GB` are registered; deprecated MediaPipe `tasks-genai` (`.task`) is absent.
5. **16 KB ELF Page Size Compliance**: All **15 / 15** bundled `arm64-v8a` native `.so` libraries enforce `align 2**14` (16,384 bytes) `PT_LOAD` alignment.

---

## 🏛️ System Component Architecture

```mermaid
graph TB
    subgraph UI_Layer ["Jetpack Compose UI (Material 3)"]
        ScanScreen[ScanScreen.kt<br/>CameraX Viewfinder + Shared OcrService]
        ReviewScreen[ScannedPagesReviewScreen.kt<br/>Interactive Quad Crop & 6 Filters]
        ViewerScreen[FormatAccurateDocumentViewerScreen.kt<br/>Multi-Format Preview & Search]
        GalleryScreen[GalleryScreen.kt<br/>Document Storage & Export]
        ModelDialog[AiModelSetupDialog.kt & EngineToggleIcon.kt<br/>3-Mode Selector + <2 GB VLM + DocLayout-YOLO Hub]
    end

    subgraph Orchestration ["Unified Orchestration Layer"]
        CameraVM[CameraViewModel.kt<br/>Capture & Save-Time Batch OCR]
        ImportSvc[DocumentImportService.kt<br/>High-DPI PDF / DOCX / Image Import]
        Coord[DocumentOcrCoordinator.kt<br/>Single 3-Mode Entry Point for ML+T / TESS / AI + Layout IR]
        BackgroundMgr[BackgroundProcessingManager.kt<br/>Foreground Non-Blocking Service]
    end

    subgraph OCR_And_Layout ["Core OCR, Conditioning, Vision & Single-Pass Layout Engines"]
        CV[ImageProcessor.kt & MlKitImageConditioner.kt<br/>Preserved OpenCV 4.12.0 Conditioning & Ink Detection]
        MLArch[OcrService.kt & MlKitOcrArchitecture.kt<br/>Option 4: 6-Stage ML Kit + Tesseract Targeted Verification]
        TessEng[TesseractOcrEngine.kt & TesseractVotingMath<br/>Option 1+2: Tesseract 5 LSTM + Leptonica + Per-Cell OCR]
        LayoutIR[PageLayoutModel.kt & IndicDocLayoutEngine.kt<br/>Phase 3 DocLayout-YOLO ONNX 1.22.0 + OpenCV 4-Signal]
        VLM[AiInferenceService.kt & CropEscalationPlanner.kt<br/><2 GB LiteRT-LM 0.19.1 Layout-Aware Escalation]
        Lex[HindiLexicon.kt & IndicOrthographicCorrector.kt<br/>10,351-Word Lexicon + SymSpell + Legal Bigrams + PAN/GSTIN]
    end

    subgraph Translation_Layer ["Decoupled Offline Translation (100% ML Kit)"]
        MLTranslate[TranslationService.kt<br/>Google ML Kit Translate 17.0.3]
        Glossary[TranslationGlossaryAndMasker.kt<br/>Deterministic Legal Glossary & Cell-by-Cell Layout]
        RunTr[DocxRunTranslator.kt<br/>Non-Destructive Run-Aware DOCX Translator]
    end

    subgraph Reconstruction ["Modular Document Reconstruction"]
        PDFGen[PdfGenerationService.kt<br/>iText7 Searchable Sandwich PDF]
        DOCXOrch[PdfLayoutReconstructor.kt<br/>Borderless 2-Col Bands, Mixed Orientation & Fluid Prose]
        TableW[DocxTableWriter.kt<br/>Ruled/Merged OOXML Tables]
        FigW[DocxFigureWriter.kt<br/>Lossless PNG Maps & Side-by-Side Stamps]
    end

    UI_Layer --> Orchestration
    Orchestration --> Coord
    Coord --> CV
    Coord --> MLArch
    Coord --> TessEng
    Coord --> LayoutIR
    Coord --> VLM
    MLArch --> TessEng
    MLArch --> Lex
    TessEng --> Lex
    VLM --> Lex
    Orchestration --> Translation_Layer
    Coord --> Reconstruction
    Translation_Layer --> Reconstruction
```

---

## 🔄 1. Live Camera, Edge Detection & High-DPI PDF Ingestion

1. **Zero-Allocation CameraX Viewfinder**: `ScanScreen` streams `YUV_420_888` Y-plane luminance buffers directly into `ImageProcessor` (`OpenCV 4.12.0`), stabilizing document corners with `QuadSmoother` and sharing the app-scoped `OcrService.getInstance(context)` singleton for preview script hints.
2. **Perspective Rectification & 6 Non-Destructive Filters**: Full-resolution captures undergo 4-point homography warping and support Original, Magic Color (Lab CLAHE), Enhanced (precomputed 256-entry S-curve LUT), Black & White (adaptive Gaussian threshold), Grayscale, and Vivid Color.
3. **High-DPI PDF Sizing (`PdfRenderSizer`)**: Scales PDFs (including low-point phone scans like `288×432 pt`) up to ~2800 px long edge (capped at 9.5M pixels) so thin Devanagari vowel matras, nuktas, and fine invoice numerals remain sharp.
4. **Native PDF Metadata (`PdfNativeGraphicsExtractor`)**: Extracts exact physical `pageWidthPt` / `pageHeightPt` and native XObject/vector figure bounds via iText7, projecting figure rects through `-appliedDeskewDegrees` via `PdfPageGraphicsMetadata.toDeskewedPixelRects(...)`.

---

## 🧠 2. Unified 3-Mode Single-Pass OCR & Layout Pipeline (`DocumentOcrCoordinator`)

All scanning, import, export, and PDF translation workflows route through [`DocumentOcrCoordinator`](app/src/main/java/com/example/scanocr/ocr/DocumentOcrCoordinator.kt), eliminating duplicated mode branching and duplicate layout passes:

```mermaid
flowchart TD
    In[High-DPI Page Bitmap + Optional PdfPageGraphicsMetadata] --> Mode{ProcessingEngine}

    Mode -->|TESSERACT<br/>Option 1 + 2| T1[Leptonica Skew.findSkew Deskew<br/>+ Uniform-BG-Guarded backgroundNormMorph & Unsharp Mask]
    T1 --> T2[Tesseract 5 LSTM Full-Page PSM_AUTO<br/>eng or hin+eng auto-detected]
    T2 --> T3[Option 2: OpenCV Ruled Grids + DocLayout-YOLO ONNX<br/>Per-Table-Cell PSM_SINGLE_LINE/BLOCK inset=7px + Missed Regions]
    T3 --> T4[SymSpell + Legal Bigrams + PAN/GSTIN/₹ Normalizer]
    T4 --> IR

    Mode -->|ML_KIT or AI<br/>Option 4 Hybrid| S1[Stage 1: OpenCV MlKitImageConditioner<br/>Paper-Border Crop + Adaptive bg_std Guard + Interior-ROI Clarity]
    S1 --> S2[Stage 2: ML Kit Text.Line.angle + Projection Fallback<br/>Page Deskew + Affine Native Figure Rotation]
    S2 --> S3[Stage 3: Google ML Kit Pass 1<br/>Parallel Latin + Devanagari + Word-Level Bilingual Fusion]
    S3 --> S4[Stage 4: Multi-Pass ML Kit Voting<br/>Vertical-Only Table Rule Whitening + Dense-Page Bands + Variants B/C<br/>Per-Word Voting + Missed-Line Recovery]
    S4 --> S5{AI Mode VLM Ready?}
    S5 -->|No| CropML[Stage 5/5B/5C: 2x ML Kit Line Crop +<br/>Tesseract 5 Targeted Verify max 8 weak lines +<br/>96px Whitelisted Numeric/ID Verify + Missed-Ink Tesseract Recovery]
    S5 -->|Yes| SkipML[Skip Handwriting Crops + Keep Zoomed Numeric Verify]
    CropML --> Lex[Stage 6: SymSpell 1-Delete + Legal Bigrams<br/>+ IndicOrthographicCorrector -> isOrthographicallyPolished=true]
    SkipML --> Lex
    Lex --> IR

    IR[Single-Pass PageLayoutModel.analyzePage<br/>Phase 3 DocLayout-YOLO ONNX + HoughLinesP/Smoothed Ruled Tables + Deskewed Figures]

    IR --> AIGate{AI Mode Active &<br/><2 GB VLM Ready?}
    AIGate -->|No| Done[DocumentOcrPageResult<br/>OCR Blocks + Layout IR + Trailing Cross-Page Context]
    AIGate -->|Yes| Plan[Layout-Aware CropEscalationPlanner<br/>Skips Maps, Respects Table Columns & Carries Cross-Page Context]
    Plan --> Cond[MlKitImageConditioner.prepareCropForVlm<br/>Blue-Ink Darkening + Slant Deskew + Explicit Line Count Prompt]
    Cond --> VLM[LiteRT-LM 0.19.1 <2 GB VLM<br/>Qwen2-VL 2B / InternVL3.5 2B-1B / FastVLM 0.5B]
    VLM --> Valid[Non-Destructive Quality-Gated Patching<br/>Never Blanks Trailing ML Kit Lines]
    Valid --> InkRec[Stage 2B & 2C: Missed Ink Zones +<br/>32-Token Zoomed Numeric/Date/Citation VLM Verification]
    InkRec --> Done
```

### Singletons & Ownership Contract
- **`OcrService.getInstance(context)`**: App-scoped shared ML Kit + lazy `TesseractOcrEngine` singleton (`close()` is a safe no-op on the shared instance so individual screens/services never tear down shared recognizers).
- **`AiModelManager.getIndicDocLayoutEngine()`**: Single cached Phase 3 `IndicDocLayoutEngine` instance loaded once and shared across **all three OCR modes** (`ML_KIT`, `TESSERACT`, `AI`); switching off `AI` mode releases `<2 GB` VLM RAM immediately while keeping DocLayout-YOLO cached.
- **`PageLayoutModel`**: Immutable single-pass layout IR (`layoutBoxes`, `ruledGrids`, `figureBoxes`, `tableBoxes`) stored on `ScannedPageData.precomputedLayout`, featuring `scaledTo(newW, newH)` and the single canonical `PageLayoutModel.isBoundsEnclosedIn(inner, container, 0.55)` predicate.
- **Pure-Kotlin `BoxBounds`**: Domain models (`OcrWordData`, `OcrLineData`, `OcrBlockData`, `LayoutBoundingBox`) expose `boxBounds: BoxBounds?` so all geometry, voting, and formatting logic executes identically on both Android devices and host-JVM unit tests.

---

## 🔬 3. Tesseract 5 LSTM + Leptonica Engine (`TesseractOcrEngine.kt`)

[`TesseractOcrEngine`](app/src/main/java/com/example/scanocr/ocr/TesseractOcrEngine.kt) powers both **Option 4 targeted verification** (`ProcessingEngine.ML_KIT` / `AI`) and **Option 1+2 pure Tesseract mode** (`ProcessingEngine.TESSERACT`):

### Model Storage & Thread Safety
- **Bundled `tessdata_fast` Assets**: Unpacks `assets/tessdata/eng.traineddata` (`4.11 MB`) and `assets/tessdata/hin.traineddata` (`1.12 MB`) lazily into `filesDir/tesseract/tessdata/` with size verification.
- **Automatic `tessdata_best` Override**: If larger user-provided `.traineddata` files exist in `/sdcard/Download/ScanOCR_Models/tessdata/` (or app-external `ScanOCR_Models/tessdata/`), they are automatically copied and preferred over the bundled fast weights.
- **Mutex-Guarded `TessBaseAPI` Pool**: Because native `TessBaseAPI` is not reentrant, each language handle (`"eng"`, `"hin"`, `"hin+eng"`) is initialized once with `OEM_LSTM_ONLY`, `user_defined_dpi=300`, `preserve_interword_spaces=1`, guarded by a Kotlin `Mutex`, cleared via `clear()` after every call, and released via `recycle()` on teardown.

### Option 4: Targeted Verification Guards (`TesseractVotingMath`)
- **Stage 5 Weak-Line Verification**: After ML Kit's 2× crop re-OCR, at most the **8 weakest remaining lines** (`conf < 0.80f`) are cropped with quiet white padding and verified via Tesseract `PSM_SINGLE_LINE`. `TesseractVotingMath.shouldAcceptTesseractLineUpgrade` rejects any replacement that:
  - drops characters or digits relative to a decent ML Kit line (`mlConf >= 0.58f`),
  - drops `'/'` in fractions/dates/house numbers (e.g., `"9/29"`),
  - hallucinates Latin punctuation over Devanagari words in Indic documents,
  - exceeds `25%` non-alphanumeric symbol noise, or
  - fails to exceed ML Kit's composite line quality score by at least `+0.045f`.
- **Stage 5B Whitelisted Numeric / Statutory ID Verification**: `TesseractVotingMath.buildSafeCharWhitelist` builds strict character-class whitelists (`0-9.,/-:₹%` for amounts/dates/numbers vs `0-9A-Z/-:` for uppercase statutory alphanumeric IDs such as PAN/GSTIN), requiring `tessConf >= 0.68f` and at least `+0.06f` confidence margin before patching a token in place.
- **Stage 5C Missed-Ink Recovery**: Uses `MlKitImageConditioner.detectMissedInkZones` to locate un-boxed dark ink outside ML Kit lines, tables, and figures and recognizes those zones with Tesseract `PSM_SINGLE_BLOCK`.

### Option 1 + Option 2: Pure Tesseract + Leptonica + DocLayout-YOLO (`recognizePagePureTesseract`)
1. **Leptonica Conditioning**:
   - Estimates tilt via `Skew.findSkew` on an Otsu-binarized `Pix` and deskews via OpenCV/Canvas rotation if `|angle| >= 0.35°`.
   - Checks interior brightness uniformity (`isUniformBrightBackground`): on crisp pure-white digital pages, skips `AdaptiveMap.backgroundNormMorph` so morphological halos never degrade clean typography; on shadowed camera scans, runs `AdaptiveMap.backgroundNormMorph` + `Enhance.unsharpMasking`.
2. **Full-Page Pass (`PSM_AUTO`) + Auto Script Selection**: Probes `"eng"` vs `"hin+eng"` cleanly and collects hierarchical `ResultIterator` block/line/word bounding boxes (`OcrEngineSource.TESSERACT_FULL_PAGE`).
3. **Option 2 Layout-First Per-Table-Cell OCR**:
   - Detects physical `RuledTableGrid`s (`OpenCvTableAndFigureDetector`) and optional `DocLayout-YOLO` neural boxes (`IndicDocLayoutEngine`).
   - Computes merge-aware cell boxes via `TesseractVotingMath.computeTableCellBoxes` with `insetPx = 7` border clearance so ruled grid lines never bleed into glyph strokes.
   - Retains already-crisp (`conf >= 0.84f`) cell-aligned full-page readings and runs targeted `PSM_SINGLE_LINE` (`cellH <= 100 px`) or `PSM_SINGLE_BLOCK` (`cellH > 100 px`) Tesseract passes on weak/missing cells (`OcrEngineSource.TESSERACT_TABLE_CELL`), falling back cleanly if a cell crop is noisy.
   - Recovers any text-bearing DocLayout-YOLO region missed by full-page `PSM_AUTO`.

---

## 🧩 4. Phase 3: `DocLayout-YOLO` ONNX & Hybrid Layout Fusion

[`IndicDocLayoutEngine`](app/src/main/java/com/example/scanocr/conversion/IndicDocLayoutEngine.kt) integrates `doclayout_yolo_docstructbench_imgsz1024.onnx` (~77 MB) via **ONNX Runtime Android `1.22.0`** across **all three OCR modes**:
1. **Dynamic Input Inspection**: Queries `session.inputInfo` for `(H, W)` (default `1024×1024`) and applies an aspect-preserving stride-32 `LetterboxTransform` padded with neutral gray `(114, 114, 114)` and normalized strictly to `[0.0f..1.0f]` RGB CHW.
2. **Dual-Format Pure-JVM Decoder (`DocLayoutYoloPostProcessor`)**: Decodes both **YOLOv10 end-to-end `[1, N, 6]`** and **Ultralytics transposed `[1, 4+C, N]` (`[1, 14, 21504]`)** / row-major `[1, N, 14]` tensors automatically with class-aware NMS (`IoU 0.45`) across all 10 `DocStructBench` classes.
3. **Neural + OpenCV + Native PDF Fusion (`fuseNeuralWithOpenCvAndNative`)**: Combines neural regions with OpenCV `RuledTableGrid`s (`horizontalYs`, `verticalXs`, rectangular `CellMergeSpan`s), deskewed native PDF embedded figures, and uncovered OCR blocks—ordered via band-based multi-column XY-cut (`DocxLayoutGeometry.orderMultiColumnBands`). Strict OCR text-overlap & text-density guards suppress false figure crops over dense invoice/affidavit text regions.

---

## 🔤 5. Devanagari Lexicon, SymSpell & Statutory Normalization

- **Asset Dictionary (`app/src/main/assets/lexicon/devanagari_lexicon.txt`)**: 10,351 deduplicated Hindi & Marathi words loaded lazily into [`HindiLexicon`](app/src/main/java/com/example/scanocr/conversion/HindiLexicon.kt).
- **SymSpell 1-Delete Inverted Index**: `O(1)` 1-delete candidate lookup paired with Devanagari visual-twin edit costs (`घ↔ध`, `ब↔व`, `भ↔म`, `प↔य`, `त↔न`, `श↔ष↔स`, `रव↔ख`, matra swaps) and legal/administrative bigram context (`disambiguateWithBigramContext`).
- **Statutory & Cross-Script Cleanup (`IndicOrthographicCorrector`)**:
  - Normalizes stray Bengali digits (`০–৯`) hallucinated inside Hindi/English scans back to ASCII/Devanagari digits cleanly.
  - Normalizes Indian rupee tokens (`₹`) and enforces statutory Indian **PAN** (`[A-Z]{5}[0-9]{4}[A-Z]`) and **GSTIN** (`[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][0-9A-Z]Z[0-9A-Z]`) character-class consistency (e.g., `O/0`, `I/1`, `S/5`, `B/8` disambiguation by fixed positional class).
- **Zero Redundant Passes**: Finalized lines carry `OcrLineData.isOrthographicallyPolished = true` so `PdfLayoutReconstructor` and `DocxTableWriter` never re-run spellcheck during export.

---

## 🌐 6. Decoupled Offline Machine Translation (100% ML Kit — Zero AI)

- **Strict Isolation**: Only `com.google.mlkit:translate:17.0.3` and `com.google.mlkit:language-id:17.0.6` perform translation and language identification.
- **Deterministic Pre/Post Pipeline (`TranslationGlossaryAndMasker`)**: Hyphen rejoining, Devanagari orthographic repair, opaque token masking (`ZXN0XZ`) for dates/writ numbers/currency/percentages, curated longest-match Indian legal/revenue glossary (`Indic ↔ English`), Sanskrit/Tatsama compound protection for `hi ↔ mr` (`<= 200`-char chunks), layout-first cell-by-cell PDF table translation, and non-destructive run-aware `.docx` translation (`DocxRunTranslator`).

---

## 📄 7. Modular Format-Accurate Document Reconstruction

### Editable-First Word (`.docx`) Reconstruction (Apache POI `5.2.3`)
- **[`PdfLayoutReconstructor.kt`](app/src/main/java/com/example/scanocr/conversion/PdfLayoutReconstructor.kt)**: Reuses `page.precomputedLayout`, emits native OOXML `<w:pPr><w:sectPr>` (`NEXT_PAGE`) section breaks on orientation/paper-size changes, groups side-by-side letterhead/invoice address/payment pairs into clean borderless 2-column layout tables, applies calibrated margins/line spacing/hanging indents/inline bold lead-in labels/Indian legal semantic alignment, and streams `> 12`-page PDFs from disk cache to prevent OOM.
- **[`DocxTableWriter.kt`](app/src/main/java/com/example/scanocr/conversion/DocxTableWriter.kt)**: Fixed `<w:tblLayout w:type="fixed"/>` + `<w:tblGrid>`, Devanagari-safe `<w:tblCellMar>`, `cantSplit`, repeating `w:tblHeader`, multi-page continuation table detection, real horizontal `w:gridSpan` & vertical `w:vMerge` merges, preserved `<w:br/>` breaks, right-aligned numeric cells, and dynamic cell font scaling.
- **[`DocxFigureWriter.kt`](app/src/main/java/com/example/scanocr/conversion/DocxFigureWriter.kt)**: Lossless PNG for line-art maps/diagrams/stamps (JPEG 90 for photos), `<w:keepNext/>` captions/translated legends, and borderless 2-cell side-by-side stamp+text layout tables.
- **[`OoxmlStyleHelper.kt`](app/src/main/java/com/example/scanocr/conversion/OoxmlStyleHelper.kt)**: Valid single complex-script fonts (`w:rFonts w:cs="Nirmala UI"`), matching half-point `w:szCs`, `w:bCs`, `w:iCs`, and `w:lang w:bidi="hi-IN"` / `"mr-IN"`.

### Searchable Sandwich PDF (iText7 Android `7.2.3`)
- Draws the high-resolution scanned page image at physical dimensions with an overlaid invisible selectable OCR text layer (`PdfCanvas.setTextRenderingMode(3)`) and embeds `OcrLanguage` PDF info metadata for zero-render language detection.

---

## 🛡️ 8. Android 15+ 16 KB Page Size Compatibility

For any native `.so` library to load safely on 16 KB Android kernels, every `PT_LOAD` segment must satisfy:

$$\text{p\_vaddr} \pmod{16384} == \text{p\_offset} \pmod{16384} \quad \text{and} \quad \text{align} \ge 2^{14}$$

All **15 / 15** bundled `arm64-v8a` native libraries in the full 4-ABI debug APK (**`427.49 MB`**, bundling `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) have been verified via NDK `llvm-objdump -p`:

| Dependency / Runtime | Version | Bundled `arm64-v8a` Native Libraries | ELF Alignment |
| :--- | :--- | :--- | :--- |
| `androidx.camera:camera-*` & Compose | `1.4.1` | `libandroidx.graphics.path.so`, `libimage_processing_util_jni.so`, `libsurface_util_jni.so` | `2**14` (16 KB) |
| `org.opencv:opencv` | `4.12.0` | `libopencv_java4.so`, `libc++_shared.so` | `2**14` (16 KB) |
| `cz.adaptech.tesseract4android:tesseract4android` | `4.9.0` | `libtesseract.so`, `libleptonica.so`, `libjpeg.so`, `libpngx.so` | `2**14` (16 KB) |
| `com.microsoft.onnxruntime:onnxruntime-android` | `1.22.0` | `libonnxruntime.so`, `libonnxruntime4j_jni.so` | `2**14` (16 KB) |
| `com.google.ai.edge.litertlm:litertlm-android` | `0.19.1` | `liblitertlm_jni.so` | `2**14` (16 KB) |
| `com.google.mlkit:text-recognition*` | `16.0.1` | `libmlkit_google_ocr_pipeline.so` | `2**14` (16 KB) |
| `com.google.mlkit:language-id` | `17.0.6` | `liblanguage_id_l2c_jni.so` | `2**14` (16 KB) |
| `com.google.mlkit:translate` | `17.0.3` | `libtranslate_jni.so` | `2**14` (16 KB) |

---

## 🧪 9. Automated Verification Suite

- **Host-JVM Suite (`./gradlew testDebugUnitTest`)**: **97 / 97 tests** covering OOXML generation, `TesseractVotingMath` guards/whitelists/cell grids, ML Kit 6-stage voting, `DocLayoutYoloPostProcessor`, SymSpell + legal bigrams, statutory PAN/GSTIN/Bengali-digit cleanup, borderless 2-column bands, XY-cut ordering, non-destructive DOCX translation, and `<2 GB` VLM escalation guards.
- **Instrumented Emulator Suite (`SampleDocumentAccuracyAndFormatTest`)**: Runs end-to-end on Android devices/emulators verifying clean 300-DPI flat scan CER (`0.2427%` in both `⚡ ML+T` and `◈ TESS`), real Amazon Tax Invoice field recovery (`20/20` critical fields, `0.0000%` multi-run drift), and Hindi High Court Counter-Affidavit layout & script purity (`0` false figures, `0` Bengali digits).
