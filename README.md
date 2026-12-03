<p align="center">
  <img src="docs/app_logo.png" alt="ScanOCR (Minnie Munshi) Application Logo" width="144" />
</p>

<h1 align="center">ScanOCR (<code>CatScanner_MinnieMunshi</code>) 📄🔍</h1>

<p align="center">
  <a href="https://github.com/FissionMallied/CatScanner_MinnieMunshi/releases/tag/v2.0.0"><img src="https://img.shields.io/badge/Release-v2.0.0-FF6D00.svg?logo=github" alt="Release v2.0.0" /></a>
  <a href="https://developer.android.com"><img src="https://img.shields.io/badge/Platform-Android_8.0+_(API_26+)-3DDC84.svg?logo=android&logoColor=white" alt="Android 8.0+" /></a>
  <a href="https://developer.android.com"><img src="https://img.shields.io/badge/Target_SDK-API_33_(Android_13)-34A853.svg" alt="Target SDK 33" /></a>
  <a href="https://developer.android.com"><img src="https://img.shields.io/badge/Compile_SDK-API_37-4285F4.svg" alt="Compile SDK 37" /></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.4.0-7F52FF.svg?logo=kotlin&logoColor=white" alt="Kotlin 2.4.0" /></a>
  <a href="https://developer.android.com/jetpack/compose"><img src="https://img.shields.io/badge/Jetpack_Compose-Material_3-4285F4.svg?logo=jetpackcompose&logoColor=white" alt="Jetpack Compose Material 3" /></a>
  <br />
  <a href="BENCHMARKS.md"><img src="https://img.shields.io/badge/JVM_Unit_Tests-128%2F128_Passing-00C853.svg" alt="128/128 Unit Tests Passing" /></a>
  <a href="https://developer.android.com/16kb-page-size"><img src="https://img.shields.io/badge/16_KB_Page_Size-15%2F15_SOs_Compliant-00C853.svg" alt="16 KB Page Size Compliant" /></a>
  <a href="https://github.com/adaptech-cz/Tesseract4Android"><img src="https://img.shields.io/badge/Tesseract_5_LSTM-tesseract4android_4.9.0-2E7D32.svg" alt="Tesseract 5 LSTM" /></a>
  <a href="https://huggingface.co/adidsh/indic-ocr-int8-onnx"><img src="https://img.shields.io/badge/Layout_ONNX-Bodhan_AI_IndicOCR_%7C_DocLayout--YOLO-0097A7.svg" alt="Neural Layout ONNX" /></a>
  <a href="https://huggingface.co/litert-community/Qwen2-VL-2B"><img src="https://img.shields.io/badge/Compact_VLMs_%3C2GB-Qwen2--VL_%7C_Qwen3.5_%7C_InternVL3.5_%7C_FastVLM-EA4335.svg" alt="Compact VLMs" /></a>
  <a href="https://developers.google.com/ml-kit"><img src="https://img.shields.io/badge/Google_ML_Kit-OCR_%26_Offline_Translation-FBBC04.svg" alt="Google ML Kit" /></a>
</p>

**ScanOCR** is a **100% on-device** Android document scanner, high-accuracy Optical Character Recognition (OCR) engine, offline document translator, and format-accurate editable Word (`.docx`) & searchable PDF reconstructor—with **zero cloud OCR fallback**, **zero PaddleOCR**, and **zero AI translation**.

Built specifically for English and Devanagari legal, municipal, revenue, commercial invoice, and administrative documents (**Hindi, Marathi, Sanskrit**), ScanOCR provides **three selectable on-device OCR architectures** paired with **two selectable neural ONNX layout engines** (`Bodhan AI IndicOCR Layout` & `DocLayout-YOLO ONNX`) and preserved **OpenCV `4.12.0`** optical image conditioning:

1. **⚡ `ML+T` — Hybrid Google ML Kit + Tesseract 5 Targeted Verification (`ProcessingEngine.ML_KIT`, Default)**: Runs a dedicated 6-stage Google ML Kit OCR pipeline (`Devanagari` + `Latin`) reinforced by **Tesseract 5 LSTM** (`tesseract4android:4.9.0`) targeted verification on weak 2× line crops, zoomed numeric/PAN/GSTIN/date/currency tokens (with safe character whitelists), 90°/180°/270° sideways-scan rescue, and faint missed-ink zones.
2. **◈ `TESS` — Pure Tesseract 5 + Leptonica + Neural Layout (`ProcessingEngine.TESSERACT`)**: Performs **100% Tesseract 5 LSTM OCR** (**zero Google ML Kit OCR calls**) using native **Leptonica** (`Skew.findSkew`, uniform-background-guarded `AdaptiveMap.backgroundNormMorph`, `Enhance.unsharpMasking`), neural ONNX layout segmentation, and **layout-first per-table-cell Tesseract recognition**.
3. **✦ `AI` — Compact `<2 GB` Vision Hybrid (`ProcessingEngine.AI`)**: Layers layout-aware, timeout-guarded in-place escalation via **five compact `<2 GB` `.litertlm` Vision-Language Models** (`Qwen2-VL 2B`, `Qwen3.5 0.8B VL`, `InternVL3.5 2B`, `Apple FastVLM 0.5B`, `InternVL3.5 1B`) on **Google LiteRT-LM `0.19.1`** strictly for handwritten and heavily degraded strips plus missed handwritten ink-zone recovery—with **Option 1 ARM Mali-G78 OpenCL GPU acceleration** (`Auto` | `Mali GPU` | `CPU Only`, probed with automatic CPU fallback) and circuit-breaker hang protection.
4. **Strictly Non-AI Offline Translation**: Runs **exclusively** via **Google ML Kit Translate `17.0.3`** enhanced with deterministic legal/revenue glossary masking, protected numeric tokens, and layout-first cell-by-cell table preservation.

> 📦 **Download Release v2.0.0 (`ScanOCR / Minnie Munshi v2.0.0`)**: Grab pre-built 16 KB-compliant Android APKs (`arm64-v8a` & universal) from **[GitHub Releases (`v2.0.0`)](https://github.com/FissionMallied/CatScanner_MinnieMunshi/releases/tag/v2.0.0)**.
>
> 📊 **Full Empirical Benchmarks & Live S21 Ultra GPU Comparison**: See **[BENCHMARKS.md](BENCHMARKS.md)** for the complete 12-configuration `Photo.pdf` emulator matrix, scanning/PDF-saving/cancellation benchmarks (`ScanOCR_OptBench`), pulled `.docx` audits, and **live Samsung Galaxy S21 Ultra (`SM-G998B` Exynos 2100 / ARM Mali-G78 MP14)** side-by-side GPU throughput benchmarks across **LiteRT-LM Option 1**, **Alibaba MNN 3.6.2**, and **`llama.cpp` 1.1.0-dev**.

---

## ✨ Key Features

### 📷 1. Real-Time Camera, High-DPI PDF Rasterization & OpenCV Image Conditioning
- **Zero-Allocation Bounded-Resolution Viewfinder**: CameraX `1.4.1` `ImageAnalysis` streams `640×480` `YUV_420_888` luminance buffers directly into preserved **OpenCV `4.12.0`** while keeping `Preview` and `ImageCapture` at full 4:3 sensor resolution—with tiered Canny-first early-exit quad detection (**`4.9 ms/frame`**, `20/20` frames tracked) and an `AtomicBoolean` shutter double-tap guard.
- **Dynamic Quad Tracking, Capped Perspective Warping & 8.2× Faster Filter Blending**: Convex-hull quad scoring, temporal smoothing (`QuadSmoother`), 4-point homography rectification capped at `MAX_WARP_DIMENSION = 3072 px` (`clampWarpDimensions`) for 12–108 MP camera safety, parallel capture cache write + concurrent Devanagari/Latin script detection, and 6 non-destructive filters with cached full-strength frames + native OpenCV `Core.addWeighted` intensity slider blending (**`8.20×` faster** than recomputing CLAHE per tick).
- **Smart High-DPI PDF Sizing (`PdfRenderSizer`) & `%PDF-` Magic Detection (`DocumentImportService.isPdfFile`)**: Detects extensionless SAF/WhatsApp/Drive PDFs via `%PDF-` magic header bytes, skips unnecessary OCR on image-only PDF imports (`runOcr = false`), rasterizes narrow phone-scanned PDFs (`288×432 pt`) up to ~2800 px on the long edge (OOM-capped at 9.5M pixels), isolates per-page errors cleanly, and streams large PDFs (`> 12` pages) from disk cache with flat RAM usage.
- **Native PDF Geometry & Deskew-Safe Figure Projection (`PdfNativeGraphicsExtractor`)**: Reads exact physical PDF `MediaBox` point sizes (A4, US Legal/Foolscap, Landscape) and native embedded XObject/vector figure bounds, projecting figure rects accurately by `-appliedDeskewDegrees` after deskewing.

### 🧠 2. Three Selectable On-Device OCR Architectures (Zero Cloud)

Switch modes anytime from the top-bar engine toggle (`⚡ ML+T` → `◈ TESS` → `✦ AI`) or via the 3-mode selector inside the rehauled **AI / OCR Model Hub** dialog (`AiModelSetupDialog`):

#### A. Hybrid ML Kit + Tesseract 5 Targeted Verification (`⚡ ML+T` — Default)
Implemented in [`MlKitOcrArchitecture.kt`](app/src/main/java/com/example/scanocr/ocr/MlKitOcrArchitecture.kt) + [`TesseractOcrEngine.kt`](app/src/main/java/com/example/scanocr/ocr/TesseractOcrEngine.kt) + [`MlKitImageConditioner.kt`](app/src/main/java/com/example/scanocr/ocr/MlKitImageConditioner.kt):
1. **Adaptive OpenCV Optical Conditioning**: Paper-border auto-cropping, 1/8th-scale interior paper ROI uniformity check (`bg_std < 8.0` skips Lab illumination division on crisp white PDFs to prevent ink bleaching), interior-ROI `0.5–99%` stretch + subtle unsharp mask, and full Lab shadow flattening on shadowed camera captures.
2. **ML Kit `Text.Line.angle` Auto-Deskew + Sideways Scan Rescue**: Width-weighted median skew estimation from ML Kit line angles (with interior-ROI coarse-to-fine `[-12°, +12°]` projection fallback), plus automatic **90°/180°/270° rotated-page rescue** and **full-page Tesseract rescue** whenever Pass 1 yields empty text on degraded or rotated scans.
3. **Word-Level & Line-Level Bilingual Fusion (`MlKitMultiPassVoter`)**: Fuses parallel ML Kit Latin and Devanagari recognizers at both full-line and individual-word (`OcrWordData`) level so mixed Hindi+English legal lines preserve crisp Devanagari and crisp Latin/digits simultaneously.
4. **Adaptive Multi-Variant, Vertical-Rule-Whitened & Dense-Band Voting**:
   - **Shirorekha-Safe Vertical-Only Table Rule Whitening (`OpenCvTableAndFigureDetector`)**: Whitens vertical borders inside confirmed ruled tables without slicing horizontal *shirorekhas*.
   - **Dense-Page Safe Whitespace Band Slicing (`DensePageBandPlanner`)**: Slices dense small-font pages (`scaledLineH < 22 px` Indic / `< 17 px` Latin or `> 55` lines) into 2–3 overlapping horizontal bands (`24 px` overlap) strictly outside tables & figures.
   - Runs Variant B (blue-ink Lab `b*` darkening + Sauvola) and Variant C (horizontal ruled-line removal) when Pass 1 confidence drops, fusing crisp words via per-word voting and missed-line recovery.
5. **Stage 5 / 5B / 5C — Tesseract 5 LSTM Targeted Verification (`TesseractVotingMath`)**:
   - **Stage 5 (Weak Line Crops)**: Runs 2× ML Kit crop re-OCR on weak lines (`< 0.62`), then verifies up to the **8 weakest remaining lines (`< 0.80`)** with Tesseract 5 LSTM (`PSM_SINGLE_LINE`), gated by `TesseractVotingMath.shouldAcceptTesseractLineUpgrade`.
   - **Stage 5B (Whitelisted Numeric / Statutory ID Verification)**: Zooms suspect (`< 0.82`) dates, writ/case/Khasra numbers, PANs, GSTINs, FSSAI numbers, and rupee amounts to `96 px+` height and verifies them with both ML Kit and Tesseract 5 LSTM using safe character whitelists (`TesseractVotingMath.buildSafeCharWhitelist`).
   - **Stage 5C (Missed-Ink Zone Recovery)**: Detects un-boxed dark ink outside ML Kit lines/tables/figures and recovers faint lines via Tesseract 5 LSTM (`PSM_SINGLE_BLOCK`) even in non-AI mode.
6. **Stage 6 — SymSpell + Legal Bigrams + Statutory & Script Normalization**:
   - [`HindiLexicon.kt`](app/src/main/java/com/example/scanocr/conversion/HindiLexicon.kt) loads a deduplicated **10,351-word** Hindi/Marathi asset dictionary (`assets/lexicon/devanagari_lexicon.txt`) indexed by a **SymSpell 1-delete inverted index** plus **legal/administrative bigram context** (`"उच्च ध्यायालय"` → `"उच्च न्यायालय"`, `"प्रतिशपथ यत्र"` → `"प्रतिशपथ पत्र"`).
   - [`IndicOrthographicCorrector.kt`](app/src/main/java/com/example/scanocr/conversion/IndicOrthographicCorrector.kt) repairs broken Devanagari matras, scrubs stray Bengali script/digit bleed (`০–৯`), fixes Indian rupee prefixes (`₹`), and enforces statutory PAN (`5L+4D+1L`) and GSTIN (`2D+5L+4D+1L+1A+Z+1A`) character-class consistency.
   - **Document-Level Majority Language Smoothing (`smoothDocumentLanguages`)**: Prevents isolated 1-page Marathi flips inside Hindi legal briefs while safely preserving English and short `< 3`-page documents.

#### B. Pure Tesseract 5 + Leptonica + Neural Layout (`◈ TESS`)
Implemented in [`TesseractOcrEngine.kt`](app/src/main/java/com/example/scanocr/ocr/TesseractOcrEngine.kt):
- **Zero Google ML Kit OCR Calls**: 100% of character recognition runs natively on **Tesseract 5 LSTM** (`OEM_LSTM_ONLY`, `user_defined_dpi=300`, `preserve_interword_spaces=1`) with bundled `assets/tessdata/eng.traineddata` (`4.11 MB`) and `assets/tessdata/hin.traineddata` (`1.12 MB`), automatically upgrading to user-supplied `tessdata_best` models under Scoped Storage or `/sdcard/Download/ScanOCR_Models/tessdata/`.
- **Native Leptonica Conditioning**: Estimates page tilt via `Skew.findSkew`, runs uniform-background-guarded `AdaptiveMap.backgroundNormMorph` + `Enhance.unsharpMasking`, and supports Otsu/Sauvola binarization.
- **Layout-First Per-Table-Cell OCR + Neural Region Recovery**: Extracts merge-aware physical table cell rectangles (`insetPx = 7`), preserves high-confidence (`>= 0.84`) full-page cell readings, re-recognizes weak/empty cells individually with `PSM_SINGLE_LINE` / `PSM_SINGLE_BLOCK`, and recovers missed neural layout boxes.
- **Thread-Safe Native Lifecycle**: Non-reentrant `TessBaseAPI` handles are strictly serialized via Kotlin `Mutex`, cleared after every call, and recycled deterministically.

#### C. Compact `<2 GB` Vision AI Hybrid (`✦ AI` — Google LiteRT-LM `0.19.1`)
Unified under [`DocumentOcrCoordinator.kt`](app/src/main/java/com/example/scanocr/ocr/DocumentOcrCoordinator.kt) + [`AiInferenceService.kt`](app/src/main/java/com/example/scanocr/ai/AiInferenceService.kt):
- **Layout-Aware Escalation (`CropEscalationPlanner`)**: Uses the precomputed `PageLayoutModel` to skip figure/map interiors, respect OpenCV ruled table column boundaries, omit corrupt Devanagari draft hints (`score < 0.78`), and attach cross-page sliding context **only when the current strip has a readable OCR anchor** (`!ocrHint.isNullOrBlank()`), preventing cross-page text echoes on blurry handwriting.
- **Hang-Proof Native Execution & Option 1 Exynos / Mali-G78 OpenCL GPU Support**:
  - **Hardware-Aware Backend Routing & Option 1 Mali GPU (`AiGpuBackendPolicy.kt`)**: Declares vendor `<uses-native-library android:name="libOpenCL.so" android:required="false" />` in `AndroidManifest.xml` (unlocking `libOpenCL.so` on Android 12–15 One UI) and exposes a 3-mode **Hardware Backend** selector (`Auto` | `Mali GPU` | `CPU Only`) inside `AiModelSetupDialog`. `Auto` routes Qualcomm Adreno to GPU and Exynos/Mali/MediaTek/Tensor/emulators safely to multi-threaded CPU XNNPACK; opting into **`Mali GPU`** runs **Option 1** (`FP16` OpenCL GPU decoder + GPU vision for `Qwen2-VL 2B` or CPU vision when `preferCpuVisionBackend = true`) guarded by a **90 s cold OpenCL compile watchdog**, a **25 s 1-token async warmup probe**, persistent pass/fail caching (`AiGpuProbeStore`), and automatic CPU fallback. On a physical **Samsung Galaxy S21 Ultra (`SM-G998B`, Mali-G78 `r38p0`)**, Option 1 accelerates `Qwen2-VL 2B` to **`141.1 / 17.2 tok/s`** text (**7.53×** decode speedup) and **`157.4 / 11.3 tok/s`** multimodal OCR (**`4.55 s` TTFT** vs. `>90 s` timeout on CPU ViT). Keep `Qwen3.5 0.8B VL` on `Auto`/`CPU Only` on Mali-G78 due to its 25,703-node OpenCL graph compile time.
  - **Non-Blocking Streaming + Hard Cancellation**: Uses `conv.sendMessageAsync()` wrapped in `withTimeoutOrNull` (`22 s` crop / `10 s` numeric on phones), calling `conv.cancelProcess()` immediately on timeout or streaming loop detection (`detectEarlyLoopInStreamingText`), reinforced by `RepetitionPenaltyConfig(1.15f)` and a **2-failure circuit breaker (`vlmCircuitBroken`)** that falls back cleanly to ML Kit so export always finishes.
  - **Bounded Per-Page VLM Budget**: Caps AI escalation to top `6` low-confidence strips, `2` missed handwritten ink zones, and `2` zoomed numeric verifications within a `45 s/page` physical-device budget.
  - **Serialized Native Lifecycle (`modelLifecycleMutex`)**: Prevents concurrent native LiteRT-LM initializations and prunes stale `litertlm_cache` artifacts automatically.
- **Five Verified, Ungated, Strictly `<2 GB` `.litertlm` Models** (`litert-community`, all live-verified `HTTP 206`):

| Model | File Size | Architecture | Notes & Verified Strength |
| :--- | :---: | :--- | :--- |
| **`Qwen2-VL 2B`** *(Recommended)* | **1,701 MiB** (`1.78 GB`) | 672×672 ViT + Qwen2-1.5B int4 | Best bilingual Devanagari + cursive English accuracy under 2 GB; only model reading cursive `"Hon'ble another judge"` verbatim. |
| **`Qwen3.5 0.8B VL`** *(New)* | **1,243 MiB** (`1.30 GB`) | Hybrid GatedDeltaNet VLM int8 | Flat memory over long context; `supportsThinkingToggle = true` eliminates `</think>` loops (`0` loops verified); fast Devanagari header reading. |
| **`InternVL3.5 2B`** | **1,541 MiB** (`1.62 GB`) | 448×448 InternViT + Qwen3-1.7B int4 | Strong printed Devanagari quality (`devaQ = 0.9509`, `0` Bengali bleed) and OCRBench document reading. |
| **`InternVL3.5 1B`** | **782 MiB** (`820 MB`) | 448×448 InternViT + Qwen3-0.6B int4 | Ultra-compact Apache-2.0 VLM for 4–6 GB RAM devices. |
| **`Apple FastVLM 0.5B`** | **1,103 MiB** (`1.16 GB`) | FastViTHD + Qwen2-0.5B | Fastest load (`1.39 s`) and lowest VLM RAM; **recommended for English-only pages** (Devanagari triggers UTF-8 BPE mojibake — see [BENCHMARKS.md](BENCHMARKS.md)). |

### 🧩 3. Dual Selectable Neural ONNX Layout Engines + Unified `PageLayoutModel`
Active across **all three OCR modes** (`⚡ ML+T`, `◈ TESS`, `✦ AI`) via [`IndicDocLayoutEngine.kt`](app/src/main/java/com/example/scanocr/conversion/IndicDocLayoutEngine.kt) on **ONNX Runtime Android `1.22.0`**:
1. **`Bodhan AI IndicOCR Layout`** (`indic_doclayout_int8.onnx`, **`~107 MB`** — *Recommended for Indian Legal/Revenue Scans*): IITM Bodhan AI / AI4Bharat `PPDocLayoutV3` RT-DETR INT8 with **37 Indian-document layout classes** and learned pairwise reading-order decoding (`BodhanIndicLayoutPostProcessor`). Eliminates giant false figures on dense government forms and recovers the cleanest multi-column Circle Rate tables.
2. **`DocLayout-YOLO ONNX`** (`doclayout_yolo_docstructbench_imgsz1024.onnx`, **`~72 MB`**): 10-class `DocStructBench` layout detector (`1024×1024` letterbox, dual YOLOv10 `[1, N, 6]` + Ultralytics `[1, 14, 21504]` decoding, class-aware NMS) with lower RAM footprint (`~450–520 MB`), ideal for 4 GB phones and diagram/formula/invoice documents.
3. **OpenCV 4-Signal Heuristic Fallback**: Runs automatically with zero extra model downloads when neither ONNX model is installed.
- **Single-Pass Typed `PageLayoutModel` IR**: Computed **once** per page (fusing neural boxes, OpenCV `RuledTableGrid`s, borderless column-grid union, and deskewed native PDF figures) and reused across AI escalation, layout-first PDF translation, and Word `.docx` export.

### 📄 4. High-Speed PDF Saving, Format-Accurate Word Reconstruction & Word-Only Saved OCR
- **Multi-Core Fast PDF Saving & Zero-Decode Disk Passthrough (`PdfGenerationService.kt`)**:
  - **Instant Default PDF Save (`includeOcrTextLayer = false`)**: Camera scan export and Images-to-PDF no longer block on multi-second OCR unless the user opts into **"Embed searchable OCR text layer"** (while still embedding any pre-populated `ocrBlocks` automatically).
  - **Bounded Multi-Core JPEG Batching & Zero-Decode Passthrough**: Encodes in-memory bitmaps across up to 4 CPU cores with bounded peak RAM (**`152 ms`** / `15.2 ms/page` for 10 A4 pages), passes through disk-cached JPEGs verbatim without re-decoding (**`47 ms`** / `4.7 ms/page` for 10 A4 pages), reuses document-scoped `PdfFont` instances (`DocumentFontCache`, **`289 ms`** for 10 searchable bilingual Hindi+English pages), and writes atomically via `.<name>.tmp` + rename (`256 KB` buffered I/O).
- **Saved Documents OCR → Editable Word (`.docx`) Only**: Triggering OCR from **Saved Documents (`GalleryScreen`)** generates a single clean, selectable, editable **`.docx`** file without creating redundant duplicate PDFs. Camera scan export continues to support both **Fast / Searchable Sandwich PDF** (iText7 `7.2.3`) and **Editable Word (`.docx`)**.
- **Modular Word `.docx` Engine** ([`PdfLayoutReconstructor.kt`](app/src/main/java/com/example/scanocr/conversion/PdfLayoutReconstructor.kt) + [`DocxTableWriter.kt`](app/src/main/java/com/example/scanocr/conversion/DocxTableWriter.kt) + [`DocxFigureWriter.kt`](app/src/main/java/com/example/scanocr/conversion/DocxFigureWriter.kt) + [`OoxmlStyleHelper.kt`](app/src/main/java/com/example/scanocr/conversion/OoxmlStyleHelper.kt) + [`DocxLayoutGeometry.kt`](app/src/main/java/com/example/scanocr/conversion/DocxLayoutGeometry.kt)):
  - **Narrow Phone-Scan A4 Normalization**: Automatically scales narrow `288×432 pt` mobile PDFs cleanly onto standard **A4 (`11,906 × 17,859 twips`)** pages so margins and tables never collapse or crash.
  - **Borderless Table Union & Giant False-Figure Rejection**: Reconstructs unruled multi-column schedules (e.g., Circle Rate schedules) into crisp Word tables and suppresses giant false-positive figure crops (`≥ 30%` text-dense form pages like Treasury Challans).
  - **Mixed Portrait/Landscape & A4/Legal Section Breaks**, borderless 2-column letterhead/invoice bands (`orderMultiColumnBands`), native OOXML Devanagari complex-script fonts (`w:rFonts w:cs="Nirmala UI"`, `w:szCs`, `w:bCs`, `w:lang w:bidi`), hanging indents, inline bold lead-in labels (`विषय:`, `Subject:`, `आदेश:`, `PAN No:`), fixed `w:tblGrid` + `w:gridSpan` / `w:vMerge` merged tables, lossless PNG maps/stamps, and disk-backed streaming for `> 12`-page PDFs.

### 🔔 5. Resumable Background Downloads, Dropdown Model Hub & Phone-Only Notifications
- **Rehauled Dropdown AI & Layout Hub ([`AiModelSetupDialog.kt`](app/src/main/java/com/example/scanocr/ui/AiModelSetupDialog.kt))**: Compact Material 3 dropdown selectors (`ExposedDropdownMenuBox`) for both AI Vision VLMs and Neural Layout ONNX models, paired with an unmistakable live **`AiModelRuntimeState`** status box (`Not Installed`, `Paused • Resumable`, `Downloading`, `Installed • Not Loaded`, `Loading Model...`, `Loaded • Standby`, `Active`, `Load Error`).
- **True HTTP `206` Resumable Background Downloads ([`ResumableModelDownloader.kt`](app/src/main/java/com/example/scanocr/ai/ResumableModelDownloader.kt) + [`ModelDownloadService.kt`](app/src/main/java/com/example/scanocr/background/ModelDownloadService.kt))**: Runs inside an Android `dataSync` Foreground Service with live system notification progress (`%`, MB/MB, transfer speed, **Pause** action), forwards `Range: bytes=<offset>-` across HuggingFace CDN redirects, retries transient drops with exponential backoff, and saves `.part`/`.meta` state so interrupted downloads resume from the exact last byte across network loss or app restarts.
- **Unobstructed UI (Phone-Only Notifications + Static Saved Documents Panel + End-to-End Task Cancellation)**: Zero floating in-app overlays blocking buttons or toolbars. Progress and completion notifications appear strictly in **Android's system notification tray** with an interactive **`Cancel`** action (`ACTION_CANCEL_TASK`) and deep-link tap-to-open (`EXTRA_OPEN_SAVED_DOCUMENTS`). Inside the app, users can cooperatively cancel any running Save, OCR, Import, Conversion, or Translation job from the active progress dialog (`ScannedPagesReviewScreen` / `GalleryScreen`) or via per-task **`Cancel`** and **`Cancel All`** controls inside the static collapsible **`SavedDocumentsActivityPanel`** ([`LiveActivityNotificationOverlay.kt`](app/src/main/java/com/example/scanocr/ui/LiveActivityNotificationOverlay.kt))—aborting cleanly with zero corrupt `.pdf`/`.docx`/`.tmp` artifacts (`7 ms` live service cancellation verified).

### 🌐 6. Decoupled Offline Machine Translation (100% ML Kit — Zero AI)
- Runs **exclusively** offline via **Google ML Kit Translation `17.0.3`** and **ML Kit Language ID `17.0.6`** across Marathi, Hindi, Gujarati, Bangla, Kannada, Tamil, Telugu, and English.
- **Deterministic Zero-AI Accuracy Boost (`TranslationGlossaryAndMasker`)**: Pre-translation hyphen rejoining, protected placeholder masking (dates, writ/case/Khasra numbers, currency, percentages), curated longest-match Indian legal/revenue glossary, Sanskrit/Tatsama compound protection for `hi ↔ mr`, layout-first cell-by-cell PDF table translation, and non-destructive run-aware `.docx` translation (`DocxRunTranslator`).

---

## 📊 Verified Unit Test & Live `Photo.pdf` Benchmark Highlights

All metrics below were measured directly across the **128-test host-JVM suite**, live on Android **Pixel 7 Pro (API 33 `x86_64`)** against scanning/PDF/cancellation benchmarks, clean synthetic/invoice/affidavit samples, and the real 24-page **`Photo.pdf`** (`106.9 MiB`, `288×432 pt` phone-scanned Indian High Court / revenue dossier), and live on a physical **Samsung Galaxy S21 Ultra (`SM-G998B` Exynos 2100 / Mali-G78 MP14 `r38p0`, Android 15)**. Full tables, text audits, and known limitations are documented in **[BENCHMARKS.md](BENCHMARKS.md)**.

| Benchmark / Suite | Configuration | Verified Result |
| :--- | :--- | :--- |
| **Host-JVM Unit Tests** (9 test classes) | Pure-JVM Core Logic | **128 / 128 passed** (`0` failures, `0` skipped) |
| **Live Scanning & Filter Pipeline** | `Pixel_7_Pro` (`x86_64` API 33) | **`4.9 ms/frame`** Y-plane edge detection (`20/20`), **`16 ms`** warp, **`8.20×`** faster intensity slider (`blendBitmaps`) |
| **10-Page A4 PDF Saving & Cancellation** | `Pixel_7_Pro` (`1654×2339` A4) | **`47 ms`** zero-decode disk JPEG (`4.7 ms/p`), **`152 ms`** parallel in-memory (`15.2 ms/p`), **`289 ms`** searchable Hindi+Eng; **`7 ms`** live service cancel + clean recovery |
| **Clean 300-DPI Flat Invoice + 3×3 Table** | `⚡ ML+T` & `◈ TESS` | **CER `0.2427%`** in both engines, `1` 3×3 table, `0` false pictures |
| **Amazon Tax Invoice Photo (`1979×2800`)** | `⚡ ML+T` (3 consecutive runs) | **`20 / 20` critical fields**, `1` bordered table + `3` 2-col bands, **`0.0000%` drift** |
| **`Photo.pdf` 8 Archetype Pages** | **`⚡ ML+T` + `Bodhan IndicOCR`** ★ | **5,698 chars** (**3,207** Devanagari), **14 tables / 277 cells**, **0 giant false figs**, **25.6 KB** valid A4 `.docx`, `Mar→Hin` smoothed |
| **`Photo.pdf` Full 24-Page Streaming** | **`⚡ ML+T` + `Bodhan IndicOCR`** ★ | **24/24 pages**, **26,955 chars**, **25 tables / 516 cells**, **55.4 KB** valid A4 `.docx`, flat **1,289 MB** peak native heap, **0 crashes** |
| **`Photo.pdf` 8 Archetype Pages** | **`◈ TESS` + `OpenCV Heuristic`** | **3.5×–6.6× faster** (`4.43 s/page`), `devaQ = 0.9733`, **0 Bengali bleed**, **211 MB** peak RAM *(collapses borderless tables)* |
| **`Photo.pdf` 4 VLM Pages (P1/P13/P23/P24)** | **`✦ AI` `Qwen2-VL 2B` + `Bodhan`** ★ | **Exact `"Hon'ble another judge"`**, **0 mojibake**, **0 prompt/context echoes**, live `cancelProcess()` timeout recovery in `53 ms` |
| **`Photo.pdf` 4 VLM Pages (Post-Fix)** | **`✦ AI` `Qwen3.5 0.8B VL` + `Bodhan`** ★ | **`0` `</think>` loops** (down from 38+), **32% faster**, `HON'BLE ANOTHER JUDGE`, **`4.57 s`** Hindi header crop, **0 cross-page echoes** |
| **S21 Ultra Exynos 2100 Live GPU (`Qwen2-VL 2B`)** | **LiteRT-LM Option 1 Mali-G78 OpenCL** ★ | **`141.1 / 17.2 tok/s`** text (**7.53×** decode vs CPU), **`157.4 / 11.3 tok/s`** multimodal OCR (**`4.55 s` TTFT**); beats MNN OpenCL (`132.2 / 12.5`) & `llama.cpp` Vulkan (`3.4 / 5.25`) |

---

## 🏗️ Architecture Overview

```mermaid
graph TD
    subgraph Capture ["1. Capture, High-DPI PDF & Native Graphics"]
        Cam["CameraX 640x480 YUV + Full-Res Capture / SAF PDF (%PDF- Magic) & DOCX Import"] --> Sizer["PdfRenderSizer ~2800px / OpenCV 4.12 Tiered Quad Warp (<=3072px)"]
        Sizer --> Meta["PdfNativeGraphicsExtractor<br/>Page pt Size + Embedded Figures"]
    end

    subgraph Coord ["2. DocumentOcrCoordinator (3-Mode Unified Entry Point)"]
        Sizer --> Mode{"Selected Engine<br/>ProcessingEngine"}
        Mode -->|"ML+T / AI"| MLArch["Option 4: Hybrid ML Kit + Tesseract 5<br/>OpenCV Conditioning -> Line.angle Deskew & 90/180/270 Rescue -> Bilingual Fusion -> Multi-Variant Vote -> Tesseract 5 Crops/Numerics/Missed Ink -> SymSpell & Bigrams"]
        Mode -->|"TESS"| TessArch["Option 1+2: Pure Tesseract 5 + Leptonica + Neural Layout<br/>Zero ML Kit OCR -> Leptonica Skew & Norm -> Full-Page + Per-Table-Cell OCR -> SymSpell & Bigrams"]
        MLArch --> Layout["Single-Pass PageLayoutModel IR<br/>Bodhan AI IndicOCR (37-class RT-DETR) OR DocLayout-YOLO (10-class) + OpenCV Ruled/Borderless Tables + Deskewed Native Figures"]
        TessArch --> Layout
        Meta --> Layout
    end

    subgraph AIOpt ["3. Optional AI Mode (<2 GB LiteRT-LM Vision + Hang Protection)"]
        Layout --> Gate{"AI Mode Active &<br/><2 GB VLM Ready?"}
        Gate -->|"Yes"| Plan["Layout-Aware CropEscalationPlanner<br/>Skips Maps, Respects Table Borders, Anchored Cross-Page Context"]
        Plan --> VLM["Qwen2-VL 2B / Qwen3.5 0.8B VL / InternVL3.5 / FastVLM<br/>Exynos/Mali CPU Routing + sendMessageAsync Timeout + cancelProcess + Circuit Breaker"]
        VLM --> QGate["Non-Destructive Quality-Gated Patching"]
        Gate -->|"No"| FinalIR["Final OCR Blocks + PageLayoutModel IR"]
        QGate --> FinalIR
    end

    subgraph Translation ["4. Strictly Non-AI Offline Translation (100% ML Kit)"]
        FinalIR --> Glossary["TranslationGlossaryAndMasker<br/>Cell-by-Cell Tables, Protected Tokens & Legal Glossary"]
        Glossary --> MLTranslate["Google ML Kit Translate 17.0.3"]
    end

    subgraph Export ["5. High-Speed PDF / Word Reconstruction, Notifications & Cancellation"]
        FinalIR --> PDF["iText7 Parallel & Zero-Decode Fast PDF / Opt-In Searchable Sandwich PDF (Font Cache + Atomic .tmp)"]
        FinalIR --> DOCX["PdfLayoutReconstructor + DocxTableWriter + DocxFigureWriter<br/>A4 Phone-Scan Normalization, Borderless Tables, Mixed Orientation, Word-Only Saved OCR"]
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
│   │   │   ├── AndroidManifest.xml                        # Permissions, vendor OpenCL <uses-native-library>, FileProvider & Foreground Services
│   │   │   ├── assets/
│   │   │   │   ├── lexicon/
│   │   │   │   │   └── devanagari_lexicon.txt             # Deduplicated 10,351-word Hindi & Marathi lexicon
│   │   │   │   └── tessdata/
│   │   │   │       ├── eng.traineddata                    # Bundled Tesseract 5 LSTM English model (4.11 MB)
│   │   │   │       └── hin.traineddata                    # Bundled Tesseract 5 LSTM Hindi/Devanagari model (1.12 MB)
│   │   │   ├── java/com/example/scanocr/
│   │   │   │   ├── MainActivity.kt                        # Entry point, cancellable save coroutine, POST_NOTIFICATIONS & Saved Docs deep-link
│   │   │   │   ├── CameraViewModel.kt                     # Lazy OCR delegates, overlapped cache write + bilingual language probe & save-time OCR
│   │   │   │   ├── ImageProcessor.kt                      # Preserved OpenCV 4.12 tiered quad detection, 3072px warp cap, filters & Core.addWeighted blend
│   │   │   │   ├── OcrService.kt                          # App-scoped ML Kit + Tesseract 5 singleton with async HindiLexicon pre-warm & parallel probes
│   │   │   │   ├── TranslationService.kt                  # Offline ML Kit neural translation (Zero AI) with atomic .tmp DOCX writes & cancellation
│   │   │   │   ├── LanguageDetector.kt                    # Multi-script language identification
│   │   │   │   ├── PdfGenerationService.kt                # Multi-core parallel & zero-decode fast PDF, DocumentFontCache searchable PDF & atomic DOCX export
│   │   │   │   ├── ScannedPageData.kt                     # Page, block, line, word & precomputedLayout models
│   │   │   │   ├── DocumentQuadGeometry.kt                # Geometric quadrilateral math & TypographyEstimator utilities
│   │   │   │   ├── DocumentImportService.kt               # High-DPI PDF (%PDF- magic), streaming, fast runOcr=false image import & cooperative cancellation
│   │   │   │   ├── ocr/
│   │   │   │   │   ├── DocumentOcrCoordinator.kt          # Single 3-mode coordinator (ML+T / TESS / AI + Layout IR)
│   │   │   │   │   ├── MlKitOcrArchitecture.kt            # Option 4: 6-stage ML Kit + Tesseract 5 + sideways-scan rescue
│   │   │   │   │   ├── TesseractOcrEngine.kt              # Option 1+2 Pure Tesseract/Leptonica/ONNX + TesseractVotingMath
│   │   │   │   │   ├── MlKitImageConditioner.kt           # OpenCV bg_std guard, projection deskew, Variants B/C & zoom crops
│   │   │   │   │   ├── NumericCitationVerifier.kt         # Zoomed numeric/date/citation verification & in-place patcher
│   │   │   │   │   ├── DensePageBandPlanner.kt            # Dense-page whitespace band slicer outside tables & figures
│   │   │   │   │   ├── PdfRenderSizer.kt                  # High-DPI OOM-safe PDF rasterization sizer
│   │   │   │   │   ├── DevanagariTextQuality.kt           # Structural akshara validity & corruption detector
│   │   │   │   │   ├── OcrPipelineModels.kt               # Pure-JVM BoxBounds, OcrEngineSource, OcrLineCandidate & Trace
│   │   │   │   │   ├── CropEscalationPlanner.kt           # Layout-aware strip planner & VLM refusal/loop guard
│   │   │   │   │   ├── TranslationGlossaryAndMasker.kt    # Zero-AI legal glossary, token masker & cell-by-cell translator
│   │   │   │   │   └── TranslationTextChunker.kt          # Multi-page language smoothing & sentence-aware ML Kit chunker
│   │   │   │   ├── ai/
│   │   │   │   │   ├── AiModelType.kt                     # 5 compact (<2 GB) LiteRT-LM VLMs (incl. Qwen3.5 0.8B VL)
│   │   │   │   │   ├── AiGpuBackendPolicy.kt              # Option 1 Mali GPU backend planner (Auto/Mali GPU/CPU Only) & persistent probe store
│   │   │   │   │   ├── AiModelManager.kt                  # 3-mode engine cycling, LayoutModelType, gpuExecutionMode, AiModelRuntimeState & modelLifecycleMutex
│   │   │   │   │   ├── AiInferenceService.kt              # LiteRT-LM Vision, Option 1 Mali OpenCL probe + 90s watchdog, async timeout & circuit breaker
│   │   │   │   │   ├── Option1GpuBenchmarkRunner.kt       # Debug-only foreground service Mali GPU vs CPU LiteRT-LM tok/s & multimodal harness
│   │   │   │   │   ├── ResumableModelDownloader.kt        # Pure-Kotlin HTTP 206 byte-range resumable downloader with CDN redirect handling
│   │   │   │   │   ├── AiRuntimeFramework.kt              # Runtime metadata (Google LiteRT-LM / ONNX Runtime)
│   │   │   │   │   └── ProcessingEngine.kt                # ML_KIT (ML+T), TESSERACT (TESS) & AI enum
│   │   │   │   ├── background/
│   │   │   │   │   ├── BackgroundProcessingManager.kt     # Reactive task registry, cancel handlers & late-progress suppression for running tasks
│   │   │   │   │   ├── BackgroundProcessingService.kt     # Phone-only notifications with Cancel action, Word-only Saved OCR & per-task Job cancellation
│   │   │   │   │   └── ModelDownloadService.kt            # Foreground service for resumable background AI & Layout model downloads
│   │   │   │   ├── conversion/
│   │   │   │   │   ├── PageLayoutModel.kt                 # Single-pass typed layout IR, canonical enclosure & borderless table union
│   │   │   │   │   ├── IndicDocLayoutEngine.kt            # Dual ONNX layout engine (Bodhan AI 37-class RT-DETR & DocLayout-YOLO) + OpenCV fusion
│   │   │   │   │   ├── PdfNativeGraphicsExtractor.kt      # iText7 MediaBox pt sizes & deskew-rotated native figures
│   │   │   │   │   ├── OpenCvTableAndFigureDetector.kt    # OpenCV morphological ruled tables, merges & 4-signal figures
│   │   │   │   │   ├── PdfLayoutReconstructor.kt          # Editable-first DOCX orchestrator, A4 normalization & mixed-orientation sections
│   │   │   │   │   ├── DocxTableWriter.kt                 # High-fidelity Word tables (gridSpan, vMerge, padding, numeric)
│   │   │   │   │   ├── DocxFigureWriter.kt                # Lossless PNG figures/maps, giant-figure rejection & side-by-side stamps
│   │   │   │   │   ├── OoxmlStyleHelper.kt                # OOXML w:cs fonts, tabs, sectPr, cantSplit & fixed tblGrid
│   │   │   │   │   ├── DocxLayoutGeometry.kt              # Borderless 2-col bands, X-column alignment, bold lead-ins & XY-cut
│   │   │   │   │   ├── DocxRunTranslator.kt               # Non-destructive run-aware DOCX translator (ML Kit only)
│   │   │   │   │   ├── IndicOrthographicCorrector.kt      # Devanagari repair, Bengali-bleed cleanup, PAN/GSTIN & ₹ normalizer
│   │   │   │   │   ├── HindiLexicon.kt                    # 10,351-word lexicon + SymSpell 1-delete + legal bigrams
│   │   │   │   │   └── LayoutBoundingBox.kt               # Spatial geometry primitives
│   │   │   │   └── ui/
│   │   │   │       ├── ScanScreen.kt                      # 640x480 YUV viewfinder, shutter double-tap guard, HUD & Saved Documents deep-link trigger
│   │   │   │       ├── ScannedPagesReviewScreen.kt        # Cached filter + fast intensity blend, opt-in OCR PDF checkbox & cancellable save dialog
│   │   │   │       ├── FormatAccurateDocumentViewerScreen.kt # Multi-format document inspector
│   │   │   │       ├── GalleryScreen.kt                   # Saved documents manager (Word-only OCR, cancellable OCR/Translate/Import dialogs & activity panel)
│   │   │   │       ├── LiveActivityNotificationOverlay.kt # Static non-floating SavedDocumentsActivityPanel with per-task Cancel & Cancel All controls
│   │   │   │       ├── AiModelSetupDialog.kt              # Dropdown AI Vision & Neural Layout Hub + AiModelRuntimeState status box
│   │   │   │       ├── EngineToggleIcon.kt                # Quick 3-mode (⚡ ML+T / ◈ TESS / ✦ AI) toggle
│   │   │   │       └── theme/                             # Material 3 styling
│   │   │   └── res/                                       # Vector drawables, themes, XML configs
│   │   ├── test/                                          # Host-JVM JUnit 4 unit tests (128 tests passing across 9 classes)
│   │   │   └── java/com/example/scanocr/
│   │   │       ├── ExampleUnitTest.kt                     # Core DOCX, language, layout & metadata suite (48 tests)
│   │   │       ├── Phase3AndArchitectureUnitTest.kt       # DocLayout-YOLO ONNX, SymSpell/bigrams, mixed sections & AI guards (14 tests)
│   │   │       ├── ScanningPdfSaveAndCancellationUnitTest.kt # Scanning quad/warp cap, PDF optimizer helpers, atomic DOCX & task cancellation (13 tests)
│   │   │       ├── ResumableDownloaderAndUiStateUnitTest.kt # HTTP 206 resume, redirects, runtime states, Option 1 Mali GPU policy & loop detection (11 tests)
│   │   │       ├── MlKitArchitectureAndPhase12UnitTest.kt # ML Kit 6-stage OCR, Phase 1 tables/maps & Phase 2 glossary (10 tests)
│   │   │       ├── DocxFormattingAndTranslationUnitTest.kt # OOXML tables/fonts/tabs & non-destructive DOCX translation (9 tests)
│   │   │       ├── WindowsHybridPortUnitTest.kt           # Numeric zoom, TesseractVotingMath, cell grids, dense bands & legal styles (9 tests)
│   │   │       ├── DevanagariHybridOcrUnitTest.kt         # <2 GB VLM contracts, escalation & in-place patching (7 tests)
│   │   │       └── Phase1AndBodhanQwenUnitTest.kt         # Phase 1 A4 normalization, Bodhan 37-class RT-DETR, Bengali bleed & Qwen3.5 (7 tests)
│   │   └── androidTest/                                   # On-device instrumentation tests
│   │       └── java/com/example/scanocr/
│   │           ├── ExampleInstrumentedTest.kt             # App context smoke test
│   │           ├── ScanningPdfSaveAndCancellationInstrumentedTest.kt # Live OpenCV scanning, fast/zero-decode/searchable PDF benchmarks & cancellation recovery
│   │           ├── SampleDocumentAccuracyAndFormatTest.kt # Hybrid + Pure Tesseract invoice & affidavit benchmarks
│   │           ├── AiAndPhase1EmulatorBenchmarkTest.kt    # Phase 1 + Qwen3.5 + Bodhan IndicOCR emulator suite
│   │           ├── PhotoPdfFullMatrixBenchmarkTest.kt     # 12-configuration Photo.pdf matrix & 24-page streaming harness
│   │           └── ExynosMaliGpuOption1BenchmarkTest.kt   # On-device Option 1 Mali-G78 OpenCL vs CPU tok/s benchmark
│   └── build.gradle.kts                                   # App module dependencies & 16 KB packaging rules
├── docs/
│   └── app_logo.png                                       # Application icon artwork (Minnie Munshi adaptive icon)
├── gpu-benchmarks/                                        # Cross-compiled MNN 3.6.2 + llama.cpp Vulkan 1.1 KHR shim & S21 Ultra GPU harness
│   ├── README.md                                          # Build instructions, 16 KB verification & live S21 Ultra results summary
│   ├── build_mnn_gpu_android.ps1                          # NDK arm64-v8a build for Alibaba MNN 3.6.2 (OpenCL + Vulkan + ARM82 + Vision)
│   ├── build_llamacpp_vulkan_android.ps1                  # NDK arm64-v8a build for llama.cpp (GGML_VULKAN + libmtmd + Mali Vk1.1 patch)
│   ├── patches/llamacpp_mali_vk11_khr_shim.patch          # Mali-G78 r38p0 Vulkan 1.1.213 KHR dispatch & zero-init fix for ggml-vulkan
│   ├── prepare_benchmark_models.ps1                       # Matched Qwen2-VL-2B / Qwen3.5 weight downloader (LiteRT-LM / GGUF / MNN)
│   ├── run_s21_ultra_gpu_comparison.ps1                   # 7-backend S21 Ultra USB comparison runner
│   └── verify_16kb_elf_alignment.ps1                      # 16 KB (2**14) PT_LOAD verifier across MNN, llama.cpp & ScanOCR APK
├── gradle/libs.versions.toml                              # Gradle Version Catalog (AGP 9.2.1, Kotlin 2.4.0)
├── build.gradle.kts                                       # Root build script
├── settings.gradle.kts                                    # Module settings & repositories (MavenCentral, Google, JitPack)
├── ARCHITECTURE.md                                        # Deep architectural specification
├── BENCHMARKS.md                                          # Full 12-config Photo.pdf report & live S21 Ultra Mali-G78 GPU comparison
└── CONTRIBUTING.md                                        # Architectural invariants & contribution guide
```

---

## 🚀 Getting Started

### 📦 Install Pre-Built APK (`v2.0.0`)
Download the latest Android APK directly from **[GitHub Releases (`v2.0.0`)](https://github.com/FissionMallied/CatScanner_MinnieMunshi/releases/tag/v2.0.0)**:
- **`ScanOCR-v2.0.0-arm64-v8a-debug.apk`** *(Recommended)* — Smaller download for all modern 64-bit Android phones (`arm64-v8a`, Android 8.0–15+, 16 KB page-size compliant).
- **`ScanOCR-v2.0.0-universal-debug.apk`** — Multi-ABI APK (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) for legacy devices and emulators.

### Prerequisites
- **Android Studio**: Ladybug (2024.2+) or newer
- **JDK**: Java 21 (bundled Android Studio JBR recommended)
- **Android SDK**: `compileSdk = 37`, `minSdk = 26`, `targetSdk = 33`
- **Android NDK**: NDK `r28` or higher
- **Recommended Device**: 64-bit Android device (`arm64-v8a`) or emulator (`x86_64`). Both `⚡ ML+T` and `◈ TESS` + `DocLayout-YOLO` ONNX run on any Android 8.0+ device; `Bodhan AI IndicOCR Layout` and compact **`<2 GB` Vision VLMs** run smoothly on **6–12 GB RAM** phones (use `InternVL3.5 1B` + `DocLayout-YOLO` on 4 GB devices).

### Building from Source

1. **Clone the repository**:
   ```bash
   git clone https://github.com/FissionMallied/CatScanner_MinnieMunshi.git
   cd CatScanner_MinnieMunshi
   ```

2. **Run Host-JVM Unit Tests (128 tests across 9 classes)**:
   ```bash
   ./gradlew testDebugUnitTest
   ```

3. **Build the Full Multi-ABI Debug APK** (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`):
   ```bash
   ./gradlew assembleDebug
   ```
   *(For fast single-ABI local development builds, pass `-Pscanocr.targetAbi=arm64-v8a` or `-Pscanocr.targetAbi=x86_64`.)*

4. **Install & Run On-Device Instrumentation Benchmarks**:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ./gradlew installDebugAndroidTest
   adb shell am instrument -w -e class com.example.scanocr.ScanningPdfSaveAndCancellationInstrumentedTest com.example.scanocr.test/androidx.test.runner.AndroidJUnitRunner
   adb shell am instrument -w -e class com.example.scanocr.SampleDocumentAccuracyAndFormatTest com.example.scanocr.test/androidx.test.runner.AndroidJUnitRunner
   ```

---

## 🤖 On-Device Model Setup (100% Offline, Resumable Downloads)

### 1. Built-In Zero-Setup Engines (`⚡ ML+T` & `◈ TESS`)
Google ML Kit Latin & Devanagari OCR, **Tesseract 5 LSTM** (`assets/tessdata/eng.traineddata` + `hin.traineddata`), **Leptonica**, **OpenCV `4.12.0`**, and the **10,351-word Devanagari lexicon** are bundled directly inside the APK and run 100% offline immediately.

### 2. Optional Higher-Accuracy Tesseract Models (`tessdata_best`)
To upgrade Pure Tesseract (`◈ TESS`) and Hybrid verification (`⚡ ML+T`) from bundled `tessdata_fast` to full-precision `tessdata_best` without rebuilding the APK, drop larger `eng.traineddata` / `hin.traineddata` files into:
```bash
adb shell mkdir -p /sdcard/Download/ScanOCR_Models/tessdata
adb push eng.traineddata /sdcard/Download/ScanOCR_Models/tessdata/
adb push hin.traineddata /sdcard/Download/ScanOCR_Models/tessdata/
```

### 3. Optional Neural ONNX Layout Engines (`Bodhan AI IndicOCR` ~107 MB / `DocLayout-YOLO` ~72 MB)
Active across **all three OCR modes** (`⚡ ML+T`, `◈ TESS`, `✦ AI`):
1. Open **ScanOCR** and tap the **Engine / Model Hub** icon in the top bar.
2. Select **`Bodhan AI IndicOCR Layout (~107 MB)`** *(recommended for Indian legal/revenue scans)* or **`DocLayout-YOLO ONNX (~72 MB)`** from the **Neural Layout Engine** dropdown.
3. Tap **Download in Background** (resumable over HTTP `206` with system notification progress), **Import Local `.onnx`**, or push via ADB:
   ```bash
   adb push indic_doclayout_int8.onnx /sdcard/Download/
   # or:
   adb push doclayout_yolo_docstructbench_imgsz1024.onnx /sdcard/Download/
   ```

### 4. Optional Compact (`<2 GB`) Vision-Language Escalation (`✦ AI`)
For cursive handwriting and severely degraded photocopies:
1. Open the **Model Hub** dialog and choose a model from the **AI Vision Model** dropdown (`Qwen2-VL 2B`, `Qwen3.5 0.8B VL`, `InternVL3.5 2B`, `InternVL3.5 1B`, or `Apple FastVLM 0.5B`).
2. Tap **Download in Background** (survives screen-off, pauses cleanly, and resumes from the exact saved byte on network failure), **Import Local `.litertlm`**, or push via ADB:
   ```bash
   adb push Qwen2-VL-2B.litertlm /sdcard/Download/
   ```
3. *(Samsung Exynos / ARM Mali-G78 devices)*: Inside the **Hardware Backend** selector of the Model Hub (`Auto` | `Mali GPU` | `CPU Only`), select **`Mali GPU`** when running **`Qwen2-VL 2B`** for **7.5× faster decode & 4.55 s multimodal TTFT** via Option 1 OpenCL (first cold run compiles Mali shader cache in ~40–60 s and caches it permanently; automatic CPU fallback applies if the warmup probe fails). Keep **`Auto`** / **`CPU Only`** for `Qwen3.5 0.8B VL`.
4. Monitor live per-page pipeline diagnostics across all 3 engines via:
   ```bash
   adb logcat -s MlKitOcrArch:I TesseractOcr:I ScanOCR_Pipeline:I
   ```

---

## 🛡️ 16 KB Page Size Verification (Android 15+)

Google Play requires apps targeting Android 15+ to support 16 KB memory page sizes. All **15 / 15** bundled `arm64-v8a` native libraries in the full multi-ABI debug APK (plus all **20 / 20** optional prototype binaries in `gpu-benchmarks/`, totaling **35 / 35** verified via [`gpu-benchmarks/verify_16kb_elf_alignment.ps1`](gpu-benchmarks/verify_16kb_elf_alignment.ps1)) have been verified with `align 2**14` (16,384 bytes) via NDK `llvm-objdump -p`:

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
