# ScanOCR (`CatScanner_MinnieMunshi`) 📄🔍

[![Android](https://img.shields.io/badge/Platform-Android_8.0+_(API_26+)-3DDC84.svg?logo=android&logoColor=white)](https://developer.android.com)
[![Target SDK](https://img.shields.io/badge/Target_SDK-API_33_(Android_13)-34A853.svg)](https://developer.android.com)
[![Compile SDK](https://img.shields.io/badge/Compile_SDK-API_37-4285F4.svg)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.0-7F52FF.svg?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Compose](https://img.shields.io/badge/Jetpack_Compose-Material_3-4285F4.svg?logo=jetpackcompose&logoColor=white)](https://developer.android.com/jetpack/compose)
[![16 KB Page Size](https://img.shields.io/badge/16_KB_Page_Size-15%2F15_SOs_Compliant-00C853.svg)](https://developer.android.com/16kb-page-size)
[![Tesseract 5 + Leptonica](https://img.shields.io/badge/Tesseract_5_LSTM-tesseract4android_4.9.0-2E7D32.svg)](https://github.com/adaptech-cz/Tesseract4Android)
[![DocLayout-YOLO ONNX](https://img.shields.io/badge/Layout_Engine-DocLayout--YOLO_ONNX_%2B_OpenCV_4.12-0097A7.svg)](https://huggingface.co/wybxc/DocLayout-YOLO-DocStructBench-onnx)
[![LiteRT-LM](https://img.shields.io/badge/Compact_VLMs_%3C2GB-Qwen2--VL_%7C_InternVL3.5_%7C_FastVLM-EA4335.svg)](https://huggingface.co/litert-community/Qwen2-VL-2B)
[![Google ML Kit](https://img.shields.io/badge/Google_ML_Kit-OCR_%26_Offline_Translation-FBBC04.svg)](https://developers.google.com/ml-kit)

**ScanOCR** is a **100% on-device** Android document scanner, high-accuracy Optical Character Recognition (OCR) engine, offline document translator, and format-accurate Word (`.docx`) & searchable PDF reconstructor—with **zero cloud OCR fallback**, **zero PaddleOCR**, and **zero AI translation**.

Built specifically for English and Devanagari legal, municipal, revenue, commercial invoice, and administrative documents (**Hindi, Marathi, Sanskrit**), ScanOCR provides **three selectable on-device OCR architectures**—all sharing preserved **OpenCV `4.12.0`** optical image conditioning & physical table/figure geometry plus **Phase 3 `DocLayout-YOLO` ONNX** layout segmentation:

1. **⚡ `ML+T` — Hybrid Google ML Kit + Tesseract 5 Targeted Verification (`ProcessingEngine.ML_KIT`, Default)**: Runs a dedicated 6-stage Google ML Kit OCR pipeline (`Devanagari` + `Latin`) reinforced by **Tesseract 5 LSTM** (`tesseract4android:4.9.0`) targeted verification on weak 2× line crops, zoomed numeric/PAN/GSTIN/date/currency tokens (with safe character whitelists), and faint missed-ink zones.
2. **◈ `TESS` — Pure Tesseract 5 + Leptonica + DocLayout-YOLO (`ProcessingEngine.TESSERACT`)**: Performs **100% Tesseract 5 LSTM OCR** (**zero Google ML Kit OCR calls**) using native **Leptonica** (`Skew.findSkew`, uniform-background-guarded `AdaptiveMap.backgroundNormMorph`, `Enhance.unsharpMasking`), **DocLayout-YOLO ONNX**, and **layout-first per-table-cell Tesseract recognition**.
3. **✦ `AI` — Compact `<2 GB` Vision Hybrid (`ProcessingEngine.AI`)**: Layers layout-aware in-place escalation via compact **<2 GB** `.litertlm` Vision-Language Models (`Qwen2-VL 2B`, `InternVL3.5 2B / 1B`, `Apple FastVLM 0.5B`) on **Google LiteRT-LM `0.19.1`** strictly for handwritten and heavily degraded strips plus missed handwritten ink-zone recovery.
4. **Strictly Non-AI Offline Translation**: Runs **exclusively** via **Google ML Kit Translate `17.0.3`** enhanced with deterministic legal/revenue glossary masking, protected numeric tokens, and layout-first cell-by-cell table preservation.

---

## ✨ Key Features

### 📷 1. Real-Time Camera, High-DPI PDF Rasterization & OpenCV Image Conditioning
- **Zero-Allocation Viewfinder**: CameraX `1.4.1` frame analysis streams `YUV_420_888` luminance buffers directly into preserved **OpenCV `4.12.0`** without per-frame heap allocations.
- **Dynamic Quad Tracking & Perspective Warping**: Multi-strategy contour analysis, convex hull approximation, temporal quad smoothing (`QuadSmoother`), and 4-point homography rectification with 6 non-destructive document filters.
- **Smart High-DPI PDF Sizing (`PdfRenderSizer`)**: Automatically rasterizes phone-scanned PDFs (including small-point `288×432 pt` pages) to ~2800 px on the long edge (OOM-capped at 9.5M pixels) so thin Devanagari matras, nuktas, and small invoice fonts stay sharp.
- **Native PDF Geometry & Deskew-Safe Figure Projection (`PdfNativeGraphicsExtractor`)**: Reads exact physical PDF `MediaBox` point sizes (A4, US Legal/Foolscap, Landscape) and native embedded XObject/vector figure bounds, projecting figure rects accurately by `-appliedDeskewDegrees` after deskewing.

### 🧠 2. Three Selectable On-Device OCR Architectures (Zero Cloud)

Switch modes anytime from the top-bar engine toggle (`⚡ ML+T` → `◈ TESS` → `✦ AI`) or via the 3-mode selector inside the **AI / OCR Model Hub** dialog (`AiModelSetupDialog`):

#### A. Hybrid ML Kit + Tesseract 5 Targeted Verification (`⚡ ML+T` — Default)
Implemented in [`MlKitOcrArchitecture`](app/src/main/java/com/example/scanocr/ocr/MlKitOcrArchitecture.kt) + [`TesseractOcrEngine`](app/src/main/java/com/example/scanocr/ocr/TesseractOcrEngine.kt) + [`MlKitImageConditioner`](app/src/main/java/com/example/scanocr/ocr/MlKitImageConditioner.kt):
1. **Adaptive OpenCV Optical Conditioning**: Paper-border auto-cropping, 1/8th-scale interior paper ROI uniformity check (`bg_std < 8.0` skips Lab illumination division on crisp white PDFs to prevent ink bleaching), interior-ROI `0.5–99%` stretch + subtle unsharp mask, and full Lab shadow flattening on shadowed camera captures.
2. **ML Kit `Text.Line.angle` Auto-Deskew + Projection-Profile Fallback**: Width-weighted median skew estimation from ML Kit line angles (falling back to interior-ROI coarse-to-fine `[-12°, +12°]` squared first-difference projection deskew when `< 3` long lines exist).
3. **Word-Level & Line-Level Bilingual Fusion (`MlKitMultiPassVoter`)**: Fuses parallel ML Kit Latin and Devanagari recognizers at both full-line and individual-word (`OcrWordData`) level so mixed Hindi+English legal lines keep crisp Devanagari and crisp Latin/digits simultaneously.
4. **Adaptive Multi-Variant, Vertical-Rule-Whitened & Dense-Band Voting**:
   - **Shirorekha-Safe Vertical-Only Table Rule Whitening (`OpenCvTableAndFigureDetector`)**: Whitens vertical borders inside confirmed ruled tables so border collisions never corrupt Devanagari glyphs while preserving horizontal *shirorekhas*.
   - **Dense-Page Safe Whitespace Band Slicing (`DensePageBandPlanner`)**: Slices dense small-font pages (`scaledLineH < 22 px` Indic / `< 17 px` Latin or `> 55` lines) into 2–3 overlapping horizontal bands (`24 px` overlap) strictly outside tables & figures.
   - Runs Variant B (blue-ink Lab `b*` darkening + Sauvola) and Variant C (horizontal ruled-line removal) when Pass 1 confidence drops, fusing crisp words via **per-word voting** and **missed-line recovery**.
5. **Stage 5 / 5B / 5C — Tesseract 5 LSTM Targeted Verification (`TesseractVotingMath`)**:
   - **Stage 5 (Weak Line Crops)**: Runs 2× ML Kit crop re-OCR on weak lines (`< 0.62`), then verifies up to the **8 weakest remaining lines (`< 0.80`)** with Tesseract 5 LSTM (`PSM_SINGLE_LINE`), gated by `TesseractVotingMath.shouldAcceptTesseractLineUpgrade` (blocks character/digit truncation, `'/'` loss in addresses/dates, cross-script corruption, and symbol noise).
   - **Stage 5B (Whitelisted Numeric / Statutory ID Verification)**: Zooms suspect (`< 0.82`) dates, writ/case/Khasra numbers, PANs, GSTINs, FSSAI numbers, and rupee amounts to `96 px+` height and verifies them with both ML Kit and Tesseract 5 LSTM using character-class-safe whitelists (`TesseractVotingMath.buildSafeCharWhitelist`).
   - **Stage 5C (Missed-Ink Zone Recovery)**: Detects un-boxed dark ink outside ML Kit lines/tables/figures and recovers faint lines via Tesseract 5 LSTM (`PSM_SINGLE_BLOCK`) even in non-AI mode.
6. **Stage 6 — SymSpell + Legal Bigrams + Statutory Normalization**:
   - [`HindiLexicon`](app/src/main/java/com/example/scanocr/conversion/HindiLexicon.kt) loads a deduplicated, typo-free **10,351-word** Hindi/Marathi asset dictionary (`assets/lexicon/devanagari_lexicon.txt`) indexed by a **SymSpell 1-delete inverted index** plus **legal/administrative bigram context** (`"उच्च ध्यायालय"` → `"उच्च न्यायालय"`, `"प्रतिशपथ यत्र"` → `"प्रतिशपथ पत्र"`).
   - [`IndicOrthographicCorrector`](app/src/main/java/com/example/scanocr/conversion/IndicOrthographicCorrector.kt) repairs broken Devanagari matras, normalizes stray Bengali-digit hallucinations (`০–৯`) in Devanagari/Latin text, fixes Indian rupee prefixes (`₹`), and enforces statutory PAN (`5L+4D+1L`) and GSTIN (`2D+5L+4D+1L+1A+Z+1A`) character-class consistency.

#### B. Pure Tesseract 5 + Leptonica + DocLayout-YOLO (`◈ TESS`)
Implemented in [`TesseractOcrEngine.recognizePagePureTesseract`](app/src/main/java/com/example/scanocr/ocr/TesseractOcrEngine.kt):
- **Zero Google ML Kit OCR Calls**: 100% of character recognition runs natively on **Tesseract 5 LSTM** (`OEM_LSTM_ONLY`, `user_defined_dpi=300`, `preserve_interword_spaces=1`) with bundled `assets/tessdata/eng.traineddata` (`4.11 MB`) and `assets/tessdata/hin.traineddata` (`1.12 MB`), automatically upgrading to user-supplied `tessdata_best` models when placed in `/sdcard/Download/ScanOCR_Models/tessdata/`.
- **Native Leptonica Conditioning**: Estimates page tilt via `Skew.findSkew`, runs uniform-background-guarded `AdaptiveMap.backgroundNormMorph` + `Enhance.unsharpMasking` (skipping morphological normalization on pure-white digital pages to avoid text halos), and supports Otsu/Sauvola binarization.
- **Layout-First Per-Table-Cell OCR + DocLayout-YOLO Recovery**: Extracts merge-aware physical table cell rectangles (`TesseractVotingMath.computeTableCellBoxes` with `insetPx = 7` border margin), preserves high-confidence (`>= 0.84`) full-page cell readings, re-recognizes weak/empty table cells individually with `PSM_SINGLE_LINE` / `PSM_SINGLE_BLOCK`, and recovers missed DocLayout-YOLO regions.
- **Thread-Safe Native Lifecycle**: Non-reentrant `TessBaseAPI` handles are strictly serialized via Kotlin `Mutex`, cleared after every call, and recycled deterministically.

#### C. Compact `<2 GB` Vision AI Hybrid (`✦ AI` — Google LiteRT-LM `0.19.1`)
Unified under [`DocumentOcrCoordinator`](app/src/main/java/com/example/scanocr/ocr/DocumentOcrCoordinator.kt) + [`AiInferenceService`](app/src/main/java/com/example/scanocr/ai/AiInferenceService.kt):
- **Layout-Aware Escalation (`CropEscalationPlanner`)**: Uses the precomputed `PageLayoutModel` to skip figure/map interiors, respect OpenCV ruled table column boundaries, omit corrupt Devanagari draft hints (`score < 0.78`), and carry forward-ordered cross-page sliding context.
- **VLM-Specific Conditioning (`MlKitImageConditioner.prepareCropForVlm`)**: Blue-ink darkening, per-strip slant deskewing, smooth anti-aliased framing, non-destructive quality-gated line acceptance, missed handwritten ink-zone recovery (Stage 2B), and 32-token zoomed numeric verification (Stage 2C).
- **Four Verified, Ungated, Strictly `<2 GB` `.litertlm` Models** (`litert-community`):
  - **Qwen2-VL 2B** (`1.78 GB`, Apache-2.0 — **Recommended**, 672×672 ViT + Qwen2-1.5B int4)
  - **InternVL3.5 2B** (`1.62 GB`, Apache-2.0 — 448×448 InternViT + Qwen3-1.7B int4)
  - **Apple FastVLM 0.5B** (`1.16 GB` — FastViTHD + Qwen2-0.5B, fastest mobile latency)
  - **InternVL3.5 1B** (`820 MB`, Apache-2.0 — ultra-light Qwen3-0.6B for 4–6 GB RAM phones)

### 🧩 3. Phase 3: `DocLayout-YOLO` ONNX + Unified Single-Pass `PageLayoutModel`
- **Neural Layout Detection ([`IndicDocLayoutEngine`](app/src/main/java/com/example/scanocr/conversion/IndicDocLayoutEngine.kt))**: Runs `doclayout_yolo_docstructbench_imgsz1024.onnx` (~77 MB, downloadable or locally importable in the Model Hub) via **ONNX Runtime Android `1.22.0`** across **all three OCR modes**.
- **Exact Preprocessing & Dual-Tensor Decoder (`DocLayoutYoloPostProcessor`)**: Aspect-preserving `1024×1024` `(114, 114, 114)` letterbox transform, `[0..1]` RGB CHW normalization, automatic decoding for both **YOLOv10 end-to-end `[1, N, 6]`** and **Ultralytics transposed `[1, 14, 21504]`** tensors with class-aware NMS (`IoU 0.45`), mapping all 10 `DocStructBench` classes (`TITLE`, `PARAGRAPH`, margin-aware `HEADER`/`FOOTER`, `FIGURE`, `CAPTION`, `TABLE`, `FOOTNOTE`, `EQUATION`).
- **Single-Pass Typed `PageLayoutModel` IR**: Computed **once** per page (fusing neural boxes with OpenCV `RuledTableGrid`s and deskewed native PDF figures) and reused across AI escalation, layout-first PDF translation, and Word `.docx` generation—with strict text-density guards preventing false figure crops on dense text/invoice/court pages.

### 📄 4. Format-Accurate Editable-First Document Reconstruction
- **Modular Word `.docx` Engine** ([`PdfLayoutReconstructor`](app/src/main/java/com/example/scanocr/conversion/PdfLayoutReconstructor.kt) + [`DocxTableWriter`](app/src/main/java/com/example/scanocr/conversion/DocxTableWriter.kt) + [`DocxFigureWriter`](app/src/main/java/com/example/scanocr/conversion/DocxFigureWriter.kt) + [`OoxmlStyleHelper`](app/src/main/java/com/example/scanocr/conversion/OoxmlStyleHelper.kt) + [`DocxLayoutGeometry`](app/src/main/java/com/example/scanocr/conversion/DocxLayoutGeometry.kt)):
  - **Mixed Portrait/Landscape & A4/Legal Section Breaks**: Emits native OOXML paragraph-level `<w:sectPr>` breaks whenever consecutive pages change orientation or paper size.
  - **Borderless 2-Column Invoice & Letterhead Bands + XY-Cut Reading Order**: Groups side-by-side Seller/Buyer, Order/Invoice, and Signature/Payment bands cleanly into borderless 2-cell Word layout tables (`DocxLayoutGeometry.orderMultiColumnBands`) without interleaving left and right columns.
  - **Authentic Typography & Indian Legal Formatting**: Calibrated margins & line spacing, sampled ink color, native OOXML complex-script Devanagari fonts (`w:rFonts w:cs="Nirmala UI"`, `w:szCs`, `w:bCs`, `w:lang w:bidi`), native hanging indents for numbered clauses, right-aligned tab stops, repeating native Word headers/footers, inline bold lead-in labels (`विषय:`, `Subject:`, `आदेश:`, `PAN No:`), and Indian court/affidavit/signature semantic alignment fallback.
  - **High-Fidelity Word Tables (`DocxTableWriter`)**: `HoughLinesP` + 1-D smoothed-profile tilted-rule detection, fixed `w:tblGrid` proportional widths, `CTTblCellMar` padding, `cantSplit`, repeating `w:tblHeader`, multi-page continuation table detection, real horizontal (`w:gridSpan`) & vertical (`w:vMerge`) merged cells, preserved `<w:br/>` line breaks, right-aligned numeric cells, and dynamic cell font scaling.
  - **Disk-Backed Streaming for Large PDFs (`> 12` pages)** & **Lossless PNG Maps/Diagrams/Side-by-Side Stamps (`DocxFigureWriter`)**.
- **Searchable Sandwich PDF**: Generated via **iText7 Android `7.2.3`**, placing an invisible selectable OCR layer directly over the scanned image.

### 🌐 5. Decoupled Offline Machine Translation (100% ML Kit — Zero AI)
- Runs **exclusively** offline via **Google ML Kit Translation `17.0.3`** and **ML Kit Language ID `17.0.6`** across Marathi, Hindi, Gujarati, Bangla, Kannada, Tamil, Telugu, and English.
- **Deterministic Zero-AI Accuracy Boost (`TranslationGlossaryAndMasker`)**: Pre-translation hyphen rejoining, protected placeholder masking (dates, writ/case/Khasra numbers, currency, percentages), curated longest-match Indian legal/revenue glossary, Sanskrit/Tatsama compound protection for `hi ↔ mr`, layout-first cell-by-cell PDF table translation, and non-destructive run-aware `.docx` translation (`DocxRunTranslator`).

---

## 📊 Verified On-Device & Unit Test Benchmarks

All metrics below were measured directly on the **97-test JVM suite** and on an Android **Pixel 7 Pro (API 33) emulator** via [`SampleDocumentAccuracyAndFormatTest`](app/src/androidTest/java/com/example/scanocr/SampleDocumentAccuracyAndFormatTest.kt):

| Benchmark / Suite | Engine Mode | Verified Result |
| :--- | :--- | :--- |
| **Host-JVM Unit Tests** (6 test classes) | Pure-JVM Core Logic | **97 / 97 passed** (`0` failures, `0` skipped) |
| **Clean 300-DPI Flat Invoice + 3×3 Table** | `⚡ ML+T` (Hybrid ML Kit + Tesseract) | **CER `0.2427%`**, `1` 3×3 table, `8` paragraphs, `0` false pictures |
| **Clean 300-DPI Flat Invoice + 3×3 Table** | `◈ TESS` (Pure Tesseract + Leptonica) | **CER `0.2427%`** (`meanConf = 0.94`), `1` 3×3 table (`9/9` cells), `6` paragraphs, `0` false pictures |
| **Amazon Tax Invoice Photo (`1979×2800`)** | `⚡ ML+T` (3 consecutive runs) | **`20 / 20` critical fields** (`0` missing), `1` bordered 3×7 table + `3` borderless 2-col bands, `0` false pictures, **`0.0000%` multi-run drift** |
| **Amazon Tax Invoice Photo (`1979×2800`)** | `◈ TESS` (2 consecutive runs) | `1` bordered table (`12/18` populated cells), `11` paragraphs, `0` false pictures, **`0.0000%` multi-run drift** |
| **Hindi High Court Affidavit (2-page Pure Tess / 6-page Hybrid)** | `◈ TESS` / `⚡ ML+T` | `988` Devanagari chars (`1` index table, `26` paras, `0` pics, `0` Bengali digits) / `50` paras, `3` tables, `0` pics, `0` Bengali digits, **`0.0000%` drift** |

---

## 🏗️ Architecture Overview

```mermaid
graph TD
    subgraph Capture ["1. Capture, High-DPI PDF & Native Graphics"]
        Cam[CameraX YUV Stream / PDF & DOCX Import] --> Sizer[PdfRenderSizer ~2800px / OpenCV 4.12 Quad Warp]
        Sizer --> Meta[PdfNativeGraphicsExtractor<br/>Page pt Size + Embedded Figures]
    end

    subgraph Coord ["2. DocumentOcrCoordinator (3-Mode Unified Entry Point)"]
        Sizer --> Mode{Selected Engine<br/>ProcessingEngine}
        Mode -->|ML+T / AI| MLArch[Option 4: Hybrid ML Kit + Tesseract 5<br/>OpenCV Conditioning -> Line.angle Deskew -> Bilingual Fusion -> Multi-Variant Vote -> Tesseract 5 Targeted Crops/Numerics/Missed Ink -> SymSpell & Bigrams]
        Mode -->|TESS| TessArch[Option 1+2: Pure Tesseract 5 + Leptonica + DocLayout-YOLO<br/>Zero ML Kit OCR -> Leptonica Skew & Norm -> Full-Page + Per-Table-Cell OCR -> SymSpell & Bigrams]
        MLArch --> Layout[Single-Pass PageLayoutModel IR<br/>Phase 3 DocLayout-YOLO ONNX + OpenCV Ruled Tables/Merges + Deskewed Native Figures]
        TessArch --> Layout
        Meta --> Layout
    end

    subgraph AIOpt ["3. Optional AI Mode (<2 GB LiteRT-LM Vision)"]
        Layout --> Gate{AI Mode Active &<br/><2 GB VLM Ready?}
        Gate -->|Yes| Plan[Layout-Aware CropEscalationPlanner<br/>Skips Maps & Respects Table Borders]
        Plan --> VLM[Qwen2-VL 2B / InternVL3.5 / FastVLM<br/>+ Missed Handwritten Ink-Zone Recovery]
        VLM --> QGate[Non-Destructive Quality-Gated Patching]
        Gate -->|No| FinalIR[Final OCR Blocks + PageLayoutModel IR]
        QGate --> FinalIR
    end

    subgraph Translation ["4. Strictly Non-AI Offline Translation (100% ML Kit)"]
        FinalIR --> Glossary[TranslationGlossaryAndMasker<br/>Cell-by-Cell Tables, Protected Tokens & Legal Glossary]
        Glossary --> MLTranslate[Google ML Kit Translate 17.0.3]
    end

    subgraph Export ["5. Modular Format-Accurate Reconstruction"]
        FinalIR --> PDF[iText7 Searchable Sandwich PDF]
        FinalIR --> DOCX[PdfLayoutReconstructor<br/>+ DocxTableWriter + DocxFigureWriter<br/>Borderless 2-Col Bands, Mixed Orientation, PNG Maps]
        MLTranslate --> DOCX
    end
```

---

## 📁 Project Structure

```
CatScanner_MinnieMunshi/
├── app/
│   ├── src/
│   │   ├── main/
│   │   │   ├── AndroidManifest.xml
│   │   │   ├── assets/
│   │   │   │   ├── lexicon/
│   │   │   │   │   └── devanagari_lexicon.txt             # Deduplicated 10,351-word Hindi & Marathi lexicon
│   │   │   │   └── tessdata/
│   │   │   │       ├── eng.traineddata                    # Bundled Tesseract 5 LSTM English model (4.11 MB)
│   │   │   │       └── hin.traineddata                    # Bundled Tesseract 5 LSTM Hindi/Devanagari model (1.12 MB)
│   │   │   ├── java/com/example/scanocr/
│   │   │   │   ├── MainActivity.kt                        # Entry point & permission flow
│   │   │   │   ├── CameraViewModel.kt                     # Camera capture & unified coordinator caller
│   │   │   │   ├── ImageProcessor.kt                      # Preserved OpenCV 4.12 quad detection, shadow flattening & filters
│   │   │   │   ├── OcrService.kt                          # App-scoped shared ML Kit + Tesseract 5 OCR singleton
│   │   │   │   ├── TranslationService.kt                  # Offline ML Kit neural translation (Zero AI)
│   │   │   │   ├── LanguageDetector.kt                    # Multi-script language identification
│   │   │   │   ├── PdfGenerationService.kt                # iText7 searchable sandwich PDF & DOCX export
│   │   │   │   ├── ScannedPageData.kt                     # Page, block, line, word & precomputedLayout models
│   │   │   │   ├── DocumentQuadGeometry.kt                # Geometric quadrilateral math utilities
│   │   │   │   ├── DocumentImportService.kt               # High-DPI PDF/DOCX/image import pipeline
│   │   │   │   ├── ocr/
│   │   │   │   │   ├── DocumentOcrCoordinator.kt          # Single 3-mode coordinator (ML+T / TESS / AI + Layout IR)
│   │   │   │   │   ├── MlKitOcrArchitecture.kt            # Option 4: 6-stage ML Kit + Tesseract 5 targeted verification
│   │   │   │   │   ├── TesseractOcrEngine.kt              # Option 1+2 Pure Tesseract/Leptonica/YOLO + TesseractVotingMath
│   │   │   │   │   ├── MlKitImageConditioner.kt           # OpenCV bg_std guard, projection deskew, Variants B/C & zoom crops
│   │   │   │   │   ├── NumericCitationVerifier.kt         # Zoomed numeric/date/citation verification & in-place patcher
│   │   │   │   │   ├── DensePageBandPlanner.kt            # Dense-page whitespace band slicer outside tables & figures
│   │   │   │   │   ├── PdfRenderSizer.kt                  # High-DPI OOM-safe PDF rasterization sizer
│   │   │   │   │   ├── DevanagariTextQuality.kt           # Structural akshara validity & corruption detector
│   │   │   │   │   ├── OcrPipelineModels.kt               # Pure-JVM BoxBounds, OcrEngineSource, OcrLineCandidate & Trace
│   │   │   │   │   ├── CropEscalationPlanner.kt           # Layout-aware strip planner & VLM refusal/loop guard
│   │   │   │   │   ├── TranslationGlossaryAndMasker.kt    # Zero-AI legal glossary, token masker & cell-by-cell translator
│   │   │   │   │   └── TranslationTextChunker.kt          # Multi-page language voting & sentence-aware ML Kit chunker
│   │   │   │   ├── ai/
│   │   │   │   │   ├── AiModelType.kt                     # Compact (<2 GB) Qwen2-VL, InternVL3.5 & FastVLM registry
│   │   │   │   │   ├── AiModelManager.kt                  # 3-mode engine cycling + <2 GB VLM & DocLayout-YOLO manager
│   │   │   │   │   ├── AiInferenceService.kt              # LiteRT-LM <2 GB Vision, quality-gated patching & ink recovery
│   │   │   │   │   ├── AiRuntimeFramework.kt              # Runtime metadata (Google LiteRT-LM / ONNX Runtime)
│   │   │   │   │   └── ProcessingEngine.kt                # ML_KIT (ML+T), TESSERACT (TESS) & AI enum
│   │   │   │   ├── background/                            # Foreground service & task progress state
│   │   │   │   ├── conversion/
│   │   │   │   │   ├── PageLayoutModel.kt                 # Single-pass typed layout IR & canonical enclosure predicate
│   │   │   │   │   ├── IndicDocLayoutEngine.kt            # Phase 3 DocLayout-YOLO ONNX (1024x1024) + OpenCV fusion
│   │   │   │   │   ├── PdfNativeGraphicsExtractor.kt      # iText7 MediaBox pt sizes & deskew-rotated native figures
│   │   │   │   │   ├── OpenCvTableAndFigureDetector.kt    # OpenCV morphological ruled tables, merges & 4-signal figures
│   │   │   │   │   ├── PdfLayoutReconstructor.kt          # Editable-first DOCX orchestrator + mixed-orientation sections
│   │   │   │   │   ├── DocxTableWriter.kt                 # High-fidelity Word tables (gridSpan, vMerge, padding, numeric)
│   │   │   │   │   ├── DocxFigureWriter.kt                # Lossless PNG figures/maps & side-by-side stamp+text tables
│   │   │   │   │   ├── OoxmlStyleHelper.kt                # OOXML w:cs fonts, tabs, sectPr, cantSplit & fixed tblGrid
│   │   │   │   │   ├── DocxLayoutGeometry.kt              # Borderless 2-col bands, X-column alignment, bold lead-ins & XY-cut
│   │   │   │   │   ├── DocxRunTranslator.kt               # Non-destructive run-aware DOCX translator (ML Kit only)
│   │   │   │   │   ├── IndicOrthographicCorrector.kt      # Devanagari repair, Bengali-digit cleanup, PAN/GSTIN & ₹ normalizer
│   │   │   │   │   ├── HindiLexicon.kt                    # 10,351-word lexicon + SymSpell 1-delete + legal bigrams
│   │   │   │   │   └── LayoutBoundingBox.kt               # Spatial geometry primitives
│   │   │   │   └── ui/
│   │   │   │       ├── ScanScreen.kt                      # Live viewfinder & HUD
│   │   │   │       ├── ScannedPagesReviewScreen.kt        # Review, crop, filter preview & reorder UI
│   │   │   │       ├── FormatAccurateDocumentViewerScreen.kt # Multi-format document inspector
│   │   │   │       ├── GalleryScreen.kt                   # Saved documents manager
│   │   │   │       ├── AiModelSetupDialog.kt              # 3-mode OCR engine selector + <2 GB VLM & DocLayout-YOLO Hub
│   │   │   │       ├── EngineToggleIcon.kt                # Quick 3-mode (⚡ ML+T / ◈ TESS / ✦ AI) toggle
│   │   │   │       └── theme/                             # Material 3 styling
│   │   │   └── res/                                       # Vector drawables, themes, XML configs
│   │   ├── test/                                          # Host-JVM JUnit 4 unit tests (97 tests passing)
│   │   │   └── java/com/example/scanocr/
│   │   │       ├── ExampleUnitTest.kt                     # Core DOCX, language, layout & metadata suite (48 tests)
│   │   │       ├── Phase3AndArchitectureUnitTest.kt       # DocLayout-YOLO ONNX, SymSpell/bigrams, mixed sections & AI guards (14 tests)
│   │   │       ├── MlKitArchitectureAndPhase12UnitTest.kt # ML Kit 6-stage OCR, Phase 1 tables/maps & Phase 2 glossary (10 tests)
│   │   │       ├── DocxFormattingAndTranslationUnitTest.kt # OOXML tables/fonts/tabs & non-destructive DOCX translation (9 tests)
│   │   │       ├── WindowsHybridPortUnitTest.kt           # Numeric zoom, TesseractVotingMath, cell grids, dense bands & legal styles (9 tests)
│   │   │       └── DevanagariHybridOcrUnitTest.kt         # <2 GB VLM contracts, escalation & in-place patching (7 tests)
│   │   └── androidTest/                                   # On-device instrumentation tests
│   │       └── java/com/example/scanocr/
│   │           ├── ExampleInstrumentedTest.kt             # App context smoke test
│   │           └── SampleDocumentAccuracyAndFormatTest.kt # End-to-end Hybrid + Pure Tesseract accuracy, table & determinism benchmarks
│   └── build.gradle.kts                                   # App module dependencies & 16 KB packaging rules
├── gradle/libs.versions.toml                              # Gradle Version Catalog (AGP 9.2.1, Kotlin 2.4.0)
├── build.gradle.kts                                       # Root build script
├── settings.gradle.kts                                    # Module settings & repositories (MavenCentral, Google, JitPack)
├── ARCHITECTURE.md                                        # Deep architectural specification
└── CONTRIBUTING.md                                        # Architectural invariants & contribution guide
```

---

## 🚀 Getting Started

### Prerequisites
- **Android Studio**: Ladybug (2024.2+) or newer
- **JDK**: Java 21 (bundled Android Studio JBR recommended)
- **Android SDK**: `compileSdk = 37`, `minSdk = 26`, `targetSdk = 33`
- **Android NDK**: NDK `r28` or higher
- **Recommended Device**: 64-bit Android device (`arm64-v8a`) or emulator (`x86_64`). Both `⚡ ML+T` and `◈ TESS` + `DocLayout-YOLO` ONNX run on any Android 8.0+ device; compact **<2 GB Vision VLMs** run smoothly on **4–8 GB RAM** phones.

### Building from Source

1. **Clone the repository**:
   ```bash
   git clone https://github.com/FissionMallied/CatScanner_MinnieMunshi.git
   cd CatScanner_MinnieMunshi
   ```

2. **Run Host-JVM Unit Tests (97 tests)**:
   ```bash
   ./gradlew testDebugUnitTest
   ```

3. **Build the Full Multi-ABI Debug APK** (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` — `427.49 MB`):
   ```bash
   ./gradlew assembleDebug
   ```
   *(For fast single-ABI local development builds, pass `-Pscanocr.targetAbi=arm64-v8a` or `-Pscanocr.targetAbi=x86_64`.)*

4. **Install & Run On-Device Instrumentation Benchmarks**:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ./gradlew installDebugAndroidTest
   adb shell am instrument -w -e class com.example.scanocr.SampleDocumentAccuracyAndFormatTest com.example.scanocr.test/androidx.test.runner.AndroidJUnitRunner
   ```

---

## 🤖 On-Device Model Setup (100% Offline)

### 1. Built-In Zero-Setup Engines (`⚡ ML+T` & `◈ TESS`)
Google ML Kit Latin & Devanagari OCR, **Tesseract 5 LSTM** (`assets/tessdata/eng.traineddata` + `hin.traineddata`), **Leptonica**, **OpenCV `4.12.0`**, and the **10,351-word Devanagari lexicon** are bundled directly inside the APK and run 100% offline immediately.

### 2. Optional Higher-Accuracy Tesseract Models (`tessdata_best`)
To upgrade Pure Tesseract (`◈ TESS`) and Hybrid verification (`⚡ ML+T`) from bundled `tessdata_fast` to full-precision `tessdata_best` without rebuilding the APK, drop larger `eng.traineddata` / `hin.traineddata` files into:
```bash
adb shell mkdir -p /sdcard/Download/ScanOCR_Models/tessdata
adb push eng.traineddata /sdcard/Download/ScanOCR_Models/tessdata/
adb push hin.traineddata /sdcard/Download/ScanOCR_Models/tessdata/
```
`TesseractOcrEngine` automatically prefers larger external `tessdata_best` models over the bundled fast assets.

### 3. Optional Phase 3 Format Layout Engine — `DocLayout-YOLO` ONNX (~77 MB)
Enhances complex multi-column, borderless table, map/figure, caption, and header/footer segmentation across **all three OCR modes**:
1. Open **ScanOCR** and tap the **Engine / Model Hub** icon in the top bar.
2. Under **Format Layout Engine: DocLayout-YOLO ONNX**, tap **Download (~77 MB)** or **Import Local `.onnx`**, or push via ADB:
   ```bash
   adb push doclayout_yolo_docstructbench_imgsz1024.onnx /sdcard/Download/
   ```

### 4. Optional Compact (`<2 GB`) Vision-Language Escalation (`✦ AI`)
For cursive handwriting and severely degraded photocopies:
1. Open the **Model Hub** dialog and select one of the four verified, ungated **`<2 GB`** `.litertlm` models (`Qwen2-VL 2B`, `InternVL3.5 2B`, `Apple FastVLM 0.5B`, or `InternVL3.5 1B`).
2. Tap **Download**, **Select Local Vision Model (`.litertlm`)**, or push via ADB:
   ```bash
   adb push Qwen2-VL-2B.litertlm /sdcard/Download/
   ```
3. Monitor live per-page pipeline diagnostics across all 3 engines via:
   ```bash
   adb logcat -s MlKitOcrArch:I TesseractOcr:I ScanOCR_Pipeline:I
   ```

---

## 🛡️ 16 KB Page Size Verification (Android 15+)

Google Play requires apps targeting Android 15+ to support 16 KB memory page sizes. All **15 / 15** bundled `arm64-v8a` native libraries in the full multi-ABI debug APK (`427.49 MB`) have been verified with `align 2**14` (16,384 bytes) via NDK `llvm-objdump -p`:

- `libandroidx.graphics.path.so`
- `libc++_shared.so`
- `libimage_processing_util_jni.so`
- `libjpeg.so` *(Tesseract4Android 4.9.0)*
- `liblanguage_id_l2c_jni.so`
- `libleptonica.so` *(Tesseract4Android 4.9.0)*
- `liblitertlm_jni.so`
- `libmlkit_google_ocr_pipeline.so`
- `libonnxruntime.so`
- `libonnxruntime4j_jni.so`
- `libopencv_java4.so`
- `libpngx.so` *(Tesseract4Android 4.9.0)*
- `libsurface_util_jni.so`
- `libtesseract.so` *(Tesseract4Android 4.9.0)*
- `libtranslate_jni.so`

---

## 📄 License

This project is licensed under the Apache License 2.0 - see the [LICENSE](LICENSE) file for details.
