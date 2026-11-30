# ScanOCR 📄🔍

[![Android](https://img.shields.io/badge/Platform-Android_8.0+_(API_26+)-3DDC84.svg?logo=android&logoColor=white)](https://developer.android.com)
[![Target SDK](https://img.shields.io/badge/Target_SDK-API_33_(Android_13)-34A853.svg)](https://developer.android.com)
[![Compile SDK](https://img.shields.io/badge/Compile_SDK-API_37-4285F4.svg)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.0-7F52FF.svg?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Compose](https://img.shields.io/badge/Jetpack_Compose-Material_3-4285F4.svg?logo=jetpackcompose&logoColor=white)](https://developer.android.com/jetpack/compose)
[![16 KB Page Size](https://img.shields.io/badge/16_KB_Page_Size-Compliant_Android_15+-00C853.svg)](https://developer.android.com/16kb-page-size)
[![LiteRT-LM](https://img.shields.io/badge/Compact_VLMs_%3C2GB-Qwen2--VL_%7C_InternVL3.5_%7C_FastVLM-EA4335.svg)](https://huggingface.co/litert-community/Qwen2-VL-2B)
[![Google ML Kit](https://img.shields.io/badge/Google_ML_Kit-OCR_%26_Offline_Translation-FBBC04.svg)](https://developers.google.com/ml-kit)

**ScanOCR** is a 100% on-device document scanner, high-accuracy Optical Character Recognition (OCR), and format-accurate document reconstruction Android application—with **zero cloud OCR fallback**. Built for English and Devanagari languages (**Hindi, Marathi, Sanskrit**), it combines high-DPI shadow-flattened preprocessing, **Google ML Kit** (preserving native paragraph & table geometry without text-box fragmentation), and compact **<2 GB on-device Vision-Language Models (`Qwen2-VL 2B`, `InternVL3.5 2B / 1B`, `Apple FastVLM 0.5B`) via Google LiteRT-LM** for low-confidence degraded print and handwritten crops.

---

## ✨ Key Features

### 📷 1. Real-Time Camera, High-DPI PDF Rasterization & Document Rectification
- **Zero-Allocation Viewfinder**: CameraX frame analysis streaming `YUV_420_888` luminance buffers directly into native OpenCV without per-frame heap allocations.
- **Dynamic Quad Tracking & Perspective Warping**: Multi-strategy contour analysis, convex hull approximation, temporal quad smoothing, and 4-corner perspective rectification.
- **Smart High-DPI PDF Sizing (`PdfRenderSizer`)**: Automatically rasterizes phone-scanned PDFs (even small-point `288×432 pt` pages) to ~2800 px on the long edge (OOM-capped at 9.5M pixels) so thin Devanagari matras, nuktas, and tiny photocopy text remain sharp.

### 🎨 2. OpenCV Shadow-Flattening & Non-Destructive Filters
- **OCR Illumination Flattening (`ImageProcessor.prepareForOcr`)**: Native OpenCV Lab L-channel background division (1/4-scale morphological closing + Gaussian blur) + mild CLAHE (`1.6`) up to `3072 px` to erase diagonal phone/hand shadows without crushing faint photocopy or pencil/ink handwriting strokes.
- **6 Non-Destructive Review Filters**: Original, Magic Color (Lab CLAHE), Enhanced (S-curve LUT), Black & White (adaptive Gaussian threshold), Grayscale (CLAHE + sharpen), and Vivid Color (HSV boost).

### 🧠 3. Structure-Preserving On-Device Hybrid Devanagari OCR (Zero Cloud)
- **Stage 1 — Google ML Kit (`OcrService`)**:
  - Fast offline Latin and Devanagari text recognition preserving native spatial paragraph blocks, alignment, justification, headings, and real per-line confidence extraction (`Text.Line.confidence`) — zero fragmented line text boxes.
- **Stage 2 — Compact (<2 GB) On-Device Vision-Language Models (`AiInferenceService` via Google LiteRT-LM `0.19.1`)**:
  - Runs strictly on **low-confidence, malformed-Devanagari, or handwritten crops** planned by [`CropEscalationPlanner`](app/src/main/java/com/example/scanocr/ocr/CropEscalationPlanner.kt) and patches upgraded lines **in-place** inside ML Kit's original paragraph blocks.
  - Groups 1–5 adjacent weak lines into padded, shadow-flattened strips (capped at 10 strips/page) so the VLM sees full sentence context while staying fast on mobile hardware.
  - Supports four verified, ungated, **strictly <2 GB** `.litertlm` models from HuggingFace `litert-community`:
    - **Qwen2-VL 2B** (`1.78 GB`, Apache-2.0 — **Recommended**, 672×672 ViT + Qwen2-1.5B int4, GPU/CPU vision)
    - **InternVL3.5 2B** (`1.62 GB`, Apache-2.0 — 448×448 InternViT + Qwen3-1.7B int4, strong document & multilingual Devanagari reasoning)
    - **Apple FastVLM 0.5B** (`1.16 GB` — FastViTHD + Qwen2-0.5B, fastest mobile time-to-first-token)
    - **InternVL3.5 1B** (`820 MB`, Apache-2.0 — ultra-light Qwen3-0.6B VLM for 4–6 GB RAM phones)
- **Stage 3 — Confidence-Gated Post-Correction**:
  - [`IndicOrthographicCorrector`](app/src/main/java/com/example/scanocr/conversion/IndicOrthographicCorrector.kt) and expanded Hindi + Marathi [`HindiLexicon`](app/src/main/java/com/example/scanocr/conversion/HindiLexicon.kt) handle Unicode NFC normalization, detached matra/halant/conjunct repair, photocopy `'T'→'ा'` fixes, and confidence-gated disambiguation (`confidence < 0.92f`).
  - Logs per-page pipeline diagnostics under `adb logcat -s ScanOCR_Pipeline`.

### 🌐 4. Decoupled Offline Machine Translation (100% ML Kit — Zero AI)
- Handled **exclusively** offline via **Google ML Kit Translation** (`com.google.mlkit:translate`) and **ML Kit Language ID** (`com.google.mlkit:language-id`) across English, Hindi, Marathi, Gujarati, Bangla, Kannada, Tamil, and Telugu.
- Strict separation: on-device Vision models are **never** used for translation.
- **Multi-Page Language Voting (`TranslationTextChunker`)**: Samples start, middle, and end pages (and up to 60 DOCX paragraphs/tables) so an English stamp on page 0 never misclassifies a Hindi/Marathi document.
- **Sentence-Aware Chunking**: Splits long paragraphs at Devanagari dandas (`।`, `॥`) and sentence punctuation (`<= 360` chars) while preserving line breaks, abbreviations, dates, and case numbers verbatim.
- **Non-Destructive DOCX Run Translation (`DocxRunTranslator`)**: Translates runs in-place across body paragraphs, nested tables, headers, and footers while preserving embedded figures (`<w:drawing>`), page breaks, line breaks, tab stops, bold/italic/color styling, and target-script OOXML `w:cs` fonts.

### 📄 5. Format-Accurate Editable-First Document Reconstruction
- **Searchable Sandwich PDF**: Generated via **iText7 Android**, aligning an invisible selectable OCR text layer directly over the scanned page image.
- **Editable-First Microsoft Word (`.docx`)**: Constructed via **Apache POI OOXML** (`PdfLayoutReconstructor`, `DocxLayoutGeometry`, `OpenCvTableAndFigureDetector`, `OoxmlStyleHelper`):
  - **Clean Editable Layout**: Omits giant full-page scan images by default and embeds **only cropped non-text figures/maps/diagrams** inline at their true vertical position.
  - **OpenCV Ruled Tables + X-Column Alignment**: Extracts physical horizontal/vertical table grids via OpenCV morphology and aligns borderless table cells strictly by horizontal X-projection intervals (preserving empty cells and fixed OOXML `<w:tblGrid>` / `<w:tcW>` widths).
  - **Native OOXML Complex-Script Devanagari Fonts**: Writes valid single font names (`w:rFonts w:cs="Nirmala UI"`), matching `w:szCs` / `w:bCs`, and `w:lang w:bidi="hi-IN"` / `"mr-IN"`.
  - **Right-Aligned Tab Stops & Band-Based Multi-Column Reading Order**: Emits native `<w:tabs><w:tab w:val="right"/></w:tabs>` for split header/date/signature rows and orders multi-column pages column-by-column inside horizontal bands.
- **Background Foreground Service & Gallery**: Non-blocking multi-page PDF OCR, DOCX conversion, translation, page reordering, rotation, and export.

### ⚡ 6. Android 15+ 16 KB Page Size Compliant
Fully compliant with Google Play's 16 KB memory page size mandate on 64-bit devices (`arm64-v8a` and `x86_64`). Every bundled `.so` library is verified with `align 2**14` (16,384 bytes) ELF `LOAD` segment alignment:
- `androidx.camera` `1.4.1`
- `org.opencv:opencv` `4.12.0`
- `com.microsoft.onnxruntime:onnxruntime-android` `1.22.0`
- `com.google.ai.edge.litertlm:litertlm-android` `0.19.1`
- `com.google.mediapipe:tasks-genai` `0.10.35`
- `com.google.mlkit:text-recognition*` `16.0.1` & `translate` `17.0.3`

---

## 🏗️ Architecture Overview

```mermaid
graph TD
    subgraph Capture ["Capture, High-DPI PDF & Shadow Flattening"]
        Cam[CameraX Live Stream / PDF Import] --> Sizer[PdfRenderSizer ~2800px / Quad Rectification]
        Sizer --> Prep[OpenCV Lab Shadow Flattening + Mild CLAHE]
    end

    subgraph Stage1 ["Stage 1: Structure-Preserving Printed & Block OCR"]
        Prep --> MLKit[Google ML Kit OCR<br/>Latin & Devanagari + Native Paragraph Blocks + Confidence]
    end

    subgraph Stage2 ["Stage 2: Selective <2 GB On-Device Vision Escalation"]
        MLKit --> Gate{Low Confidence / Malformed Akshara /<br/>Handwriting & VLM Loaded?}
        Gate -->|Yes| Strips[CropEscalationPlanner<br/>1-5 Line Strips]
        Strips --> VLM[<2 GB VLM via LiteRT-LM<br/>Qwen2-VL 2B / InternVL3.5 / FastVLM]
        VLM --> Patch[In-Place Block Patching +<br/>IndicOrthographicCorrector]
        Gate -->|No| Patch
    end

    subgraph Translation ["Decoupled Offline Translation (Zero AI)"]
        Patch --> LangID[Multi-Page ML Kit Language ID]
        LangID --> MLTranslate[Google ML Kit Translate]
    end

    subgraph Export ["Format-Accurate Document Reconstruction"]
        Patch --> PDF[iText7 Searchable Sandwich PDF]
        Patch --> DOCX[Apache POI Editable-First DOCX<br/>OpenCV Tables, Tab Stops, Figures]
        MLTranslate --> DOCX
    end
```

---

## 📁 Project Structure

```
ScanOCR/
├── app/
│   ├── src/
│   │   ├── main/
│   │   │   ├── AndroidManifest.xml
│   │   │   ├── java/com/example/scanocr/
│   │   │   │   ├── MainActivity.kt                        # Entry point & permission flow
│   │   │   │   ├── CameraViewModel.kt                     # Camera capture & OCR pipeline coordinator
│   │   │   │   ├── ImageProcessor.kt                      # OpenCV quad detection, shadow flattening & filters
│   │   │   │   ├── OcrService.kt                          # Google ML Kit OCR with confidence & native paragraph blocks
│   │   │   │   ├── TranslationService.kt                  # Offline ML Kit neural translation (Zero AI)
│   │   │   │   ├── LanguageDetector.kt                    # Multi-script language identification
│   │   │   │   ├── PdfGenerationService.kt                # iText7 searchable sandwich PDF & DOCX export
│   │   │   │   ├── ScannedPageData.kt                     # Page, block, and line confidence/provenance models
│   │   │   │   ├── DocumentQuadGeometry.kt                # Geometric quadrilateral math utilities
│   │   │   │   ├── DocumentImportService.kt               # High-DPI PDF/DOCX/image import pipeline
│   │   │   │   ├── ocr/
│   │   │   │   │   ├── PdfRenderSizer.kt                  # High-DPI OOM-safe PDF rasterization sizer
│   │   │   │   │   ├── DevanagariTextQuality.kt           # Structural akshara validity & corruption detector
│   │   │   │   │   ├── OcrPipelineModels.kt               # Pure-JVM BoxBounds, OcrLineCandidate & OcrPipelineTrace
│   │   │   │   │   ├── CropEscalationPlanner.kt           # Strip grouping & VLM hallucination/refusal guard
│   │   │   │   │   └── TranslationTextChunker.kt          # Multi-page language voting & sentence-aware ML Kit chunker
│   │   │   │   ├── ai/
│   │   │   │   │   ├── AiModelType.kt                     # Compact (<2 GB) Qwen2-VL, InternVL3.5 & FastVLM registry
│   │   │   │   │   ├── AiModelManager.kt                  # Model auto-discovery, HTTPS download & RAM-safe lazy unload
│   │   │   │   │   ├── AiInferenceService.kt              # LiteRT-LM <2 GB Vision + in-place block patching
│   │   │   │   │   ├── AiRuntimeFramework.kt              # Runtime metadata (Google LiteRT-LM / ONNX Runtime)
│   │   │   │   │   └── ProcessingEngine.kt                # Fast Google ML Kit vs <2 GB Vision Hybrid mode
│   │   │   │   ├── background/                            # Foreground service & task progress state
│   │   │   │   ├── conversion/
│   │   │   │   │   ├── OoxmlStyleHelper.kt                # Real OOXML w:cs Devanagari fonts, tabs & fixed tblGrid
│   │   │   │   │   ├── DocxLayoutGeometry.kt              # X-column alignment, split tab rows & multi-column XY-cut
│   │   │   │   │   ├── OpenCvTableAndFigureDetector.kt    # OpenCV morphological ruled tables & interior figures
│   │   │   │   │   ├── DocxRunTranslator.kt               # Non-destructive run-aware DOCX translator (ML Kit only)
│   │   │   │   │   ├── IndicBlockOcrEngine.kt             # Block consolidation & ligature helper
│   │   │   │   │   ├── IndicDocLayoutEngine.kt            # Document layout segmentation
│   │   │   │   │   ├── IndicOrthographicCorrector.kt      # Confidence-gated Devanagari NFC & matra repairs
│   │   │   │   │   ├── HindiLexicon.kt                    # Expanded Hindi & Marathi Devanagari lexicon
│   │   │   │   │   ├── LayoutBoundingBox.kt               # Spatial geometry primitives
│   │   │   │   │   └── PdfLayoutReconstructor.kt          # Editable-first Apache POI DOCX constructor
│   │   │   │   └── ui/
│   │   │   │       ├── ScanScreen.kt                      # Live viewfinder & HUD
│   │   │   │       ├── ScannedPagesReviewScreen.kt        # Review, crop, filter preview, and reorder UI
│   │   │   │       ├── FormatAccurateDocumentViewerScreen.kt # Multi-format document inspector
│   │   │   │       ├── GalleryScreen.kt                   # Saved documents manager
│   │   │   │       ├── AiModelSetupDialog.kt              # <2 GB Vision model download & local import hub
│   │   │   │       └── theme/                             # Material 3 styling
│   │   │   └── res/                                       # Vector drawables, themes, XML configs
│   │   └── test/                                          # JVM JUnit 4 unit tests (63 tests passing)
│   │       └── java/com/example/scanocr/
│   │           ├── ExampleUnitTest.kt                     # Core DOCX, language, layout & metadata suite (48 tests)
│   │           ├── DevanagariHybridOcrUnitTest.kt         # <2 GB VLM contracts, escalation & in-place patching (7 tests)
│   │           └── DocxFormattingAndTranslationUnitTest.kt # OOXML tables/fonts/tabs & non-destructive DOCX translation (8 tests)
│   └── build.gradle.kts                                   # App module dependencies & packaging rules
├── gradle/libs.versions.toml                              # Gradle Version Catalog
├── build.gradle.kts                                       # Root build script
├── settings.gradle.kts                                    # Module settings & repositories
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
- **Recommended Device**: 64-bit Android device (`arm64-v8a`) or emulator (`x86_64`). Fast Google ML Kit mode runs on any Android 8.0+ device; compact **<2 GB Vision VLMs** (`Qwen2-VL 2B`, `InternVL3.5 2B / 1B`, `Apple FastVLM 0.5B`) run smoothly on **4–8 GB RAM** phones.

### Building from Source

1. **Clone the repository**:
   ```bash
   git clone https://github.com/FissionMallied/ScanOCR_MinnieMunshi.git
   cd ScanOCR_MinnieMunshi
   ```

2. **Run Unit Tests (63 JVM tests)**:
   ```bash
   ./gradlew testDebugUnitTest
   ```

3. **Build the Debug APK**:
   ```bash
   ./gradlew assembleDebug
   ```

4. **Install onto Device/Emulator**:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

---

## 🤖 On-Device Model Setup (100% Offline, Strictly <2 GB)

### 1. Fast Offline Baseline — Google ML Kit (Zero Setup)
Google ML Kit Latin and Devanagari OCR are bundled inside the app and run automatically offline with native paragraph block geometry preserved for format-accurate `.docx` export.

### 2. Optional Compact (<2 GB) Vision-Language Escalation (For Handwriting & Severely Degraded Scans)
To enable in-place multimodal Vision escalation on low-confidence crops:
1. Open **ScanOCR** and tap the **AI Engine** icon in the top bar.
2. Choose one of the four verified, ungated **<2 GB** `.litertlm` Vision models:
   - **Qwen2-VL 2B** (`1.78 GB` — **Recommended**: sharpest 672×672 ViT + multilingual Qwen2-1.5B int4)
   - **InternVL3.5 2B** (`1.62 GB` — 448×448 InternViT + Qwen3-1.7B int4 for multilingual documents)
   - **Apple FastVLM 0.5B** (`1.16 GB` — fastest CVPR FastViTHD vision encoder + Qwen2-0.5B)
   - **InternVL3.5 1B** (`820 MB` — ultra-light Qwen3-0.6B VLM for 4–6 GB RAM phones)
3. Either tap **Download** directly in the AI Hub, **Select Local Vision Model** (`.litertlm` / `.task`), or push an existing `.litertlm` file via ADB for instant auto-discovery:
   ```bash
   adb push Qwen2-VL-2B.litertlm /sdcard/Download/
   ```
4. Monitor live per-page stage metrics (ML Kit blocks/lines vs `<2 GB` VLM strip escalations) via:
   ```bash
   adb logcat -s ScanOCR_Pipeline
   ```

---

## 🛡️ 16 KB Page Size Verification

Google Play requires apps targeting Android 15+ to support 16 KB memory page sizes. You can verify ELF `LOAD` segment alignment on extracted `.so` libraries with `llvm-objdump`:

```bash
llvm-objdump -p <extracted_library.so> | Select-String "LOAD"
```

All **12** bundled `arm64-v8a` native libraries in ScanOCR are verified with `align 2**14` (16,384 bytes):
- `libandroidx.graphics.path.so`
- `libc++_shared.so`
- `libimage_processing_util_jni.so`
- `liblanguage_id_l2c_jni.so`
- `liblitertlm_jni.so`
- `libllm_inference_engine_jni.so`
- `libmlkit_google_ocr_pipeline.so`
- `libonnxruntime.so`
- `libonnxruntime4j_jni.so`
- `libopencv_java4.so`
- `libsurface_util_jni.so`
- `libtranslate_jni.so`

---

## 📄 License

This project is licensed under the Apache License 2.0 - see the [LICENSE](LICENSE) file for details.
