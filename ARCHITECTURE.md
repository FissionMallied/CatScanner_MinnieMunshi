# ScanOCR (`CatScanner_MinnieMunshi`) Architecture & Technical Specification 📐

This document specifies the system architecture, strict privacy and engine-separation invariants, component contracts, hang-prevention safeguards, resumable download pipeline, and verified design decisions powering the **ScanOCR** Android application. For empirical 12-configuration `Photo.pdf` measurements and Samsung Exynos 2100 / Mali-G78 GPU research, see [BENCHMARKS.md](BENCHMARKS.md).

---

## 🔒 Non-Negotiable Architectural Invariants

1. **100% On-Device / Zero Cloud OCR**: No image, crop, or text ever leaves the device for OCR, layout analysis, or translation. Network access (`INTERNET`) is used exclusively for explicit user-triggered HTTPS model weight downloads and ML Kit offline language pack installation.
2. **Three Selectable On-Device OCR Architectures & Strict Role Separation**:
   - **Option 4 — Hybrid Google ML Kit + Tesseract 5 Targeted Verification (`ProcessingEngine.ML_KIT`, Badge `⚡ ML+T`, Default)**: Google ML Kit (`Devanagari` + `Latin`) performs primary full-page recognition (plus 90°/180°/270° sideways-scan rescue and full-page Tesseract rescue on empty pages); **Tesseract 5 LSTM** (`tesseract4android:4.9.0`) verifies weak 2× line crops, zoomed numeric/PAN/GSTIN/date/currency tokens (with safe character whitelists), and faint missed-ink zones under strict anti-truncation voting guards (`TesseractVotingMath`).
   - **Option 1 + Option 2 — Pure Tesseract 5 + Leptonica + Neural Layout (`ProcessingEngine.TESSERACT`, Badge `◈ TESS`)**: **100% of text recognition runs on Tesseract 5 LSTM** with native **Leptonica** conditioning (`Skew.findSkew`, uniform-background-guarded `AdaptiveMap.backgroundNormMorph`, `Enhance.unsharpMasking`), selectable ONNX neural layout (`Bodhan AI IndicOCR` or `DocLayout-YOLO`), and layout-first per-table-cell OCR—**zero Google ML Kit OCR calls**.
   - **Compact `<2 GB` Vision AI Hybrid (`ProcessingEngine.AI`, Badge `✦ AI`)**: Adds layout-aware, timeout-bounded in-place Vision-Language Model escalation (`LiteRT-LM 0.19.1`) strictly for handwritten/severely degraded crops and missed handwritten ink zones on top of Option 4 Hybrid.
   - **Preserved OpenCV `4.12.0` Conditioning Boundary**: OpenCV is preserved strictly for optical image conditioning (camera quad tracking/warping, paper-border crop, Lab shadow flattening, blue-ink/Sauvola conditioning, horizontal/vertical ruled-line morphology) and physical table/figure geometry—**never for text recognition**. iText7 is used strictly for PDF `MediaBox` point sizes, native embedded graphic bounds, and camera-scan sandwich PDF export.
3. **Word-Only Saved Documents OCR Contract**: Triggering OCR from **Saved Documents** (`GalleryScreen` → `BackgroundProcessingService.ACTION_START_OCR`) produces a single editable **`.docx`** output only (no redundant PDF copy).
4. **Phone-Only System Notifications & Unobstructed UI**: Progress and completion notifications are delivered exclusively through Android's system notification tray (`BackgroundProcessingService` and `ModelDownloadService`). No floating overlay banners are mounted above Compose screens; in-app activity tracking lives strictly inside a static collapsible **`SavedDocumentsActivityPanel`** embedded in `GalleryScreen`.
5. **Zero AI Translation**: On-device Vision-Language Models (`LiteRT-LM`) and Tesseract 5 are dedicated strictly to OCR. **All translation runs exclusively via Google ML Kit Translate (`17.0.3`)** and **ML Kit Language ID (`17.0.6`)**, augmented by deterministic non-AI legal glossary/token masking (`TranslationGlossaryAndMasker`) and run-aware OOXML translation (`DocxRunTranslator`).
6. **Zero PaddleOCR & Compact `<2 GB` VLMs Only**: Only ungated `.litertlm` Vision models strictly under `2.0 GB` are registered; deprecated MediaPipe `tasks-genai` (`.task`) is absent.
7. **16 KB ELF Page Size Compliance**: All **15 / 15** bundled `arm64-v8a` native `.so` libraries enforce `align 2**14` (16,384 bytes) `PT_LOAD` alignment.

---

## 🏛️ System Component Architecture

```mermaid
graph TB
    subgraph UI_Layer ["Jetpack Compose UI (Material 3 — Zero Floating Overlays)"]
        ScanScreen["ScanScreen.kt<br/>640x480 YUV Viewfinder, Shutter Guard & Deep-Link Target"]
        ReviewScreen["ScannedPagesReviewScreen.kt<br/>Fast Blended Filters, Opt-In OCR PDF & Cancel Save Dialog"]
        ViewerScreen["FormatAccurateDocumentViewerScreen.kt<br/>Multi-Format Preview & Search"]
        GalleryScreen["GalleryScreen.kt + LiveActivityNotificationOverlay.kt<br/>Word-Only OCR, Cancel Dialogs & SavedDocumentsActivityPanel (Cancel/Cancel All)"]
        ModelDialog["AiModelSetupDialog.kt & EngineToggleIcon.kt<br/>Dropdown VLM/Layout Selectors, Mali GPU Toggle & Runtime State"]
    end

    subgraph Orchestration ["Unified Orchestration & Background Services"]
        CameraVM["CameraViewModel.kt<br/>Lazy OCR Delegates, Overlapped Capture & Save-Time OCR"]
        ImportSvc["DocumentImportService.kt<br/>%PDF- Magic, High-DPI Streaming, Fast runOcr=false Import & Cancel"]
        Coord["DocumentOcrCoordinator.kt<br/>Single 3-Mode Entry Point for ML+T / TESS / AI + Layout IR"]
        BgDocSvc["BackgroundProcessingService.kt & Manager<br/>Phone-Only Notifications w/ Cancel Action, Per-Task Job Cancel & activeJobCount"]
        BgDlSvc["ModelDownloadService.kt & ResumableModelDownloader.kt<br/>HTTP 206 Byte-Range Resume + Redirect Forwarding"]
    end

    subgraph OCR_And_Layout ["Core OCR, Conditioning, Vision & Single-Pass Layout Engines"]
        CV["ImageProcessor.kt & MlKitImageConditioner.kt<br/>Preserved OpenCV 4.12.0 Conditioning & Ink Detection"]
        MLArch["OcrService.kt & MlKitOcrArchitecture.kt<br/>Option 4: 6-Stage ML Kit + Tesseract Verification + 90/180/270 Rescue"]
        TessEng["TesseractOcrEngine.kt & TesseractVotingMath<br/>Option 1+2: Tesseract 5 LSTM + Leptonica + Per-Cell OCR"]
        LayoutIR["PageLayoutModel.kt & IndicDocLayoutEngine.kt<br/>Bodhan AI 37-Class RT-DETR & DocLayout-YOLO ONNX + Borderless Union"]
        VLM["AiInferenceService.kt & CropEscalationPlanner.kt<br/>5 <2 GB LiteRT-LM VLMs + Exynos/Mali CPU Routing + Async Timeout"]
        Lex["HindiLexicon.kt & IndicOrthographicCorrector.kt<br/>10,351-Word Lexicon + SymSpell + Legal Bigrams + Bengali-Bleed/PAN/GSTIN"]
    end

    subgraph Translation_Layer ["Decoupled Offline Translation (100% ML Kit)"]
        MLTranslate["TranslationService.kt<br/>Google ML Kit Translate 17.0.3"]
        Glossary["TranslationGlossaryAndMasker.kt<br/>Deterministic Legal Glossary & Cell-by-Cell Layout"]
        RunTr["DocxRunTranslator.kt<br/>Non-Destructive Run-Aware DOCX Translator"]
    end

    subgraph Reconstruction ["Modular Document Reconstruction"]
        PDFGen["PdfGenerationService.kt<br/>Parallel & Zero-Decode Fast PDF, Font Cache & Atomic .tmp Save"]
        DOCXOrch["PdfLayoutReconstructor.kt<br/>A4 Normalization, 2-Col Bands, Mixed Orientation & Atomic .tmp Write"]
        TableW["DocxTableWriter.kt<br/>Ruled/Borderless/Merged OOXML Tables"]
        FigW["DocxFigureWriter.kt<br/>Lossless PNG Maps, Giant-Figure Guard & Side-by-Side Stamps"]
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

## 🔄 1. Live Camera, Edge Detection & Resilient High-DPI PDF Ingestion

1. **Zero-Allocation Bounded-Resolution CameraX Viewfinder**: `ScanScreen` configures `ImageAnalysis` with a dedicated `640×480` `ResolutionSelector` while keeping `Preview` and `ImageCapture` at full 4:3 resolution, streaming `YUV_420_888` luminance buffers into `ImageProcessor` (`OpenCV 4.12.0`) with tiered Canny-first early-exit quad detection, `QuadSmoother` temporal smoothing, an `AtomicBoolean` shutter double-tap guard, and lazy `OcrService` / async `HindiLexicon` pre-warming off the Main UI thread.
2. **Capped Perspective Rectification & 8.2× Faster Non-Destructive Filters**: Full-resolution captures undergo 4-point homography warping capped at `MAX_WARP_DIMENSION = 3072 px` (`clampWarpDimensions`) for 12–108 MP camera safety, overlap cache persistence + parallel Devanagari/Latin ML Kit language probes, and cache full-strength (`1.0f`) filtered bitmaps so review intensity slider adjustments use native OpenCV `Core.addWeighted` (`blendBitmaps`) instead of re-running Lab CLAHE + sharpening on every tick.
3. **Magic-Byte PDF Detection (`DocumentImportService.isPdfFile`)**: Inspects the `%PDF-` 5-byte magic header in addition to `.pdf` filenames so extensionless URIs shared from Android SAF, WhatsApp, or Google Drive are routed reliably to `PdfRenderer`.
4. **High-DPI PDF Sizing (`PdfRenderSizer`) & Disk-Backed Streaming (`STREAMING_PAGE_THRESHOLD = 12`)**: Scales narrow phone-scanned PDFs (`288×432 pt`) up to ~2800 px long edge (capped at 9.5M pixels). Multi-page PDFs exceeding 12 pages stream bitmaps to disk cache and recycle each page after OCR—verified empirically at flat **`1,289 MB`** peak native heap across all 24 pages of 106.9 MiB `Photo.pdf`. Per-page failures are isolated and surfaced via `lastImportError` rather than crashing the batch.
5. **Native PDF Metadata (`PdfNativeGraphicsExtractor`)**: Extracts exact physical `pageWidthPt` / `pageHeightPt` and native XObject/vector figure bounds via iText7, projecting figure rects through `-appliedDeskewDegrees` via `PdfPageGraphicsMetadata.toDeskewedPixelRects(...)`.

---

## 🧠 2. Unified 3-Mode Single-Pass OCR & Layout Pipeline (`DocumentOcrCoordinator`)

All scanning, import, export, and PDF translation workflows route through [`DocumentOcrCoordinator.kt`](app/src/main/java/com/example/scanocr/ocr/DocumentOcrCoordinator.kt), eliminating duplicated mode branching and duplicate layout passes:

```mermaid
flowchart TD
    In["High-DPI Page Bitmap + Optional PdfPageGraphicsMetadata"] --> Mode{"ProcessingEngine"}

    Mode -->|"TESSERACT<br/>Option 1 + 2"| T1["Leptonica Skew.findSkew Deskew<br/>+ Uniform-BG-Guarded backgroundNormMorph & Unsharp Mask"]
    T1 --> T2["Tesseract 5 LSTM Full-Page PSM_AUTO<br/>eng or hin+eng auto-detected"]
    T2 --> T3["Option 2: OpenCV Ruled Grids + Bodhan/DocLayout-YOLO ONNX<br/>Per-Table-Cell PSM_SINGLE_LINE/BLOCK inset=7px + Missed Regions"]
    T3 --> T4["SymSpell + Legal Bigrams + Bengali-Bleed/PAN/GSTIN/₹ Normalizer"]
    T4 --> IR

    Mode -->|"ML_KIT or AI<br/>Option 4 Hybrid"| S1["Stage 1: OpenCV MlKitImageConditioner<br/>Paper-Border Crop + Adaptive bg_std Guard + Interior-ROI Clarity"]
    S1 --> S2["Stage 2: ML Kit Text.Line.angle + Projection Fallback<br/>Page Deskew + 90/180/270 Sideways & Full-Page Tess Rescue"]
    S2 --> S3["Stage 3: Google ML Kit Pass 1<br/>Parallel Latin + Devanagari + Word-Level Bilingual Fusion"]
    S3 --> S4["Stage 4: Multi-Pass ML Kit Voting<br/>Vertical-Only Table Rule Whitening + Dense-Page Bands + Variants B/C"]
    S4 --> S5{"AI Mode VLM Ready?"}
    S5 -->|"No"| CropML["Stage 5/5B/5C: 2x ML Kit Line Crop +<br/>Tesseract 5 Targeted Verify max 8 weak lines +<br/>96px Whitelisted Numeric/ID Verify + Missed-Ink Tesseract Recovery"]
    S5 -->|"Yes"| SkipML["Skip Handwriting Crops + Keep Zoomed Numeric Verify"]
    CropML --> Lex["Stage 6: SymSpell 1-Delete + Legal Bigrams<br/>+ IndicOrthographicCorrector -> isOrthographicallyPolished=true"]
    SkipML --> Lex
    Lex --> IR

    IR["Single-Pass PageLayoutModel.analyzePage<br/>Bodhan AI 37-Class RT-DETR OR DocLayout-YOLO ONNX +<br/>Ruled & Borderless Table Union + Deskewed Figures"]

    IR --> AIGate{"AI Mode Active &<br/><2 GB VLM Ready?"}
    AIGate -->|"No"| Done["DocumentOcrPageResult<br/>OCR Blocks + Layout IR + Trailing Cross-Page Context"]
    AIGate -->|"Yes"| Plan["Layout-Aware CropEscalationPlanner<br/>Skips Maps, Respects Table Columns & Anchored Cross-Page Context"]
    Plan --> Cond["MlKitImageConditioner.prepareCropForVlm<br/>Blue-Ink Darkening + Slant Deskew + Bounded 6-Strip / 45s Budget"]
    Cond --> VLM["LiteRT-LM 0.19.1 <2 GB VLM<br/>Exynos/Mali CPU Routing + sendMessageAsync + cancelProcess + RepetitionPenalty(1.15)"]
    VLM --> Valid["Non-Destructive Quality-Gated Patching<br/>+ 2-Failure vlmCircuitBroken Auto-Fallback"]
    Valid --> InkRec["Stage 2B & 2C: Bounded 2 Missed Ink Zones +<br/>2 Zoomed 32-Token Numeric/Date/Citation VLM Verifications"]
    InkRec --> Done
```

### Singletons & Lifecycle Ownership Contract
- **`OcrService.getInstance(context)`**: App-scoped shared ML Kit + lazy `TesseractOcrEngine` singleton (`close()` is a safe no-op on the shared instance so individual screens/services never tear down shared recognizers).
- **`AiModelManager.modelLifecycleMutex`**: Kotlin `Mutex` strictly serializing `initInference()` and `unloadInference()`, preventing concurrent native LiteRT-LM engine loads on overlapping IO coroutines and pruning stale `litertlm_cache` files automatically.
- **`AiModelManager.getIndicDocLayoutEngine()`**: Single cached ONNX layout engine instance (switching cleanly between `Bodhan AI IndicOCR Layout` and `DocLayout-YOLO ONNX`) shared across **all three OCR modes** (`ML_KIT`, `TESSERACT`, `AI`); switching off `AI` mode releases `<2 GB` VLM RAM immediately while keeping the selected ONNX layout engine cached.
- **`PageLayoutModel`**: Immutable single-pass layout IR (`layoutBoxes`, `ruledGrids`, `figureBoxes`, `tableBoxes`) stored on `ScannedPageData.precomputedLayout`, featuring `scaledTo(newW, newH)` and the single canonical `PageLayoutModel.isBoundsEnclosedIn(inner, container, 0.55)` predicate.
- **Pure-Kotlin `BoxBounds`**: Domain models (`OcrWordData`, `OcrLineData`, `OcrBlockData`, `LayoutBoundingBox`) expose `boxBounds: BoxBounds?` so all geometry, voting, and formatting logic executes identically on both Android devices and host-JVM unit tests.

---

## 🔬 3. Tesseract 5 LSTM + Leptonica Engine (`TesseractOcrEngine.kt`)

[`TesseractOcrEngine.kt`](app/src/main/java/com/example/scanocr/ocr/TesseractOcrEngine.kt) powers both **Option 4 targeted verification** (`ProcessingEngine.ML_KIT` / `AI`) and **Option 1+2 pure Tesseract mode** (`ProcessingEngine.TESSERACT`):

### Model Storage, Scoped Storage & Thread Safety
- **Bundled `tessdata_fast` Assets**: Unpacks `assets/tessdata/eng.traineddata` (`4.11 MB`) and `assets/tessdata/hin.traineddata` (`1.12 MB`) lazily into `filesDir/tesseract/tessdata/` with size verification and Android 10+ Scoped Storage resilience.
- **Automatic `tessdata_best` Override**: Automatically prefers larger user-provided `.traineddata` files in app-external `ScanOCR_Models/tessdata/` or `/sdcard/Download/ScanOCR_Models/tessdata/` over the bundled fast weights.
- **Mutex-Guarded `TessBaseAPI` Pool**: Non-reentrant `TessBaseAPI` handles (`"eng"`, `"hin"`, `"hin+eng"`) are initialized with `OEM_LSTM_ONLY`, `user_defined_dpi=300`, `preserve_interword_spaces=1`, serialized via Kotlin `Mutex`, cleared via `clear()` after every call, and released via `recycle()` on teardown.

### Option 4 Targeted Verification Guards (`TesseractVotingMath`)
- **Stage 5 Weak-Line Verification**: Verifies up to the **8 weakest lines** (`conf < 0.80f`) via `PSM_SINGLE_LINE` gated by `shouldAcceptTesseractLineUpgrade` (blocking truncation, `'/'` loss, cross-script corruption, and `> 25%` symbol noise; requiring `+0.045f` composite margin).
- **Stage 5B Whitelisted Numeric / Statutory ID Verification**: Builds strict character-class whitelists (`0-9.,/-:₹%` vs `0-9A-Z/-:`) requiring `tessConf >= 0.68f` and `+0.06f` margin before patching tokens in place.
- **Stage 5C Missed-Ink Recovery & Empty-Page Full Rescue**: Recovers un-boxed dark ink outside ML Kit blocks (`PSM_SINGLE_BLOCK`) and serves as a full-page rescue fallback when ML Kit returns zero lines on degraded/rotated scans.

---

## 🤖 4. Compact `<2 GB` LiteRT-LM Vision & Hang-Prevention Architecture (`AiInferenceService.kt`)

[`AiInferenceService.kt`](app/src/main/java/com/example/scanocr/ai/AiInferenceService.kt) and [`AiModelType.kt`](app/src/main/java/com/example/scanocr/ai/AiModelType.kt) manage **five ungated `<2 GB` `.litertlm` models** on **Google LiteRT-LM `0.19.1`**:
- `QWEN2_VL_2B` (`1,701 MiB`, `recommendedMaxTokens = 2048`)
- `QWEN3_5_0_8B_VL` (`1,243 MiB`, int8 GatedDeltaNet, `preferCpuVisionBackend = true`, **`supportsThinkingToggle = true`** to disable `<think>`/`</think>` stalls)
- `INTERNVL3_5_2B` (`1,541 MiB`, `preferCpuVisionBackend = true`)
- `FASTVLM_0_5B` (`1,103 MiB`, fastest time-to-first-token; English-only recommended)
- `INTERNVL3_5_1B` (`782 MiB`, `preferCpuVisionBackend = true`)

### Hardware Backend Safety, Option 1 Mali-G78 OpenCL GPU & Infinite-Hang Defenses
1. **Pure-JVM Backend Planner & Option 1 Mali-G78 OpenCL Support (`AiGpuBackendPolicy.kt` + `AndroidManifest.xml`)**:
   - [`AndroidManifest.xml`](app/src/main/AndroidManifest.xml) declares optional `<uses-native-library android:required="false" />` entries for `libOpenCL.so`, `libGLES_mali.so`, `libOpenCL-pixel.so`, `libOpenCL-car.so`, and `libvndksupport.so` — unlocking vendor `libOpenCL.so` directly inside `com.example.scanocr` on Android 12–15 One UI (`SM-G998B` verified: `libOpenCL.so -> LOADED`).
   - `AiGpuBackendPlanner.decideBackendRoute()` evaluates `AiGpuExecutionMode` (`AUTO_SAFE` | `MALI_SPLIT_GPU_PROBED` | `FORCE_CPU`), `shouldPreferCpuOnlyBackend()` (`Build.HARDWARE`, `BOARD`, `SOC_MANUFACTURER`, `SOC_MODEL`, `MODEL`, `PRODUCT`), and persisted device/model probe verdicts (`AiGpuProbeStore`):
     - **`Auto` (`AUTO_SAFE`)**: Routes Qualcomm Snapdragon Adreno devices to `Backend.GPU()`, while routing Exynos/Mali/Xclipse/MediaTek/Pixel Tensor and emulators safely to deterministic multi-threaded CPU XNNPACK (`Backend.CPU()`).
     - **`Mali GPU` (`MALI_SPLIT_GPU_PROBED`, Option 1)**: Configures `ActivationDataType.FLOAT16` with `Backend.GPU()` for the LLM decoder and `Backend.GPU()` for vision when `!modelType.preferCpuVisionBackend` (e.g., `Qwen2-VL 2B`, whose `672×672` ViT drops from `>90 s` CPU timeout to `4.55 s` TTFT on Mali-G78 OpenCL) or `Backend.CPU()` for vision when `preferCpuVisionBackend = true`. Guarded by a **90 s cold OpenCL shader compile watchdog** (`MALI_GPU_INIT_TIMEOUT_MS = 90_000L`), a **25 s 1-token async warmup probe** (`runMaliWarmupProbe` via `sendMessageAsync` + `cancelProcess`), persistent pass/fail caching in `AiGpuProbeStore`, and automatic CPU XNNPACK fallback on driver timeout or failure.
     - **Safe `litertlm_cache` Pruning**: Cache cleanup preserves active `mali_fp16_*` / `mali_fp16_full_*` OpenCL shader caches and never deletes cache directories modified within the last 5 minutes, preventing concurrent init deletion races.
   - *(See [BENCHMARKS.md](BENCHMARKS.md#7-samsung-galaxy-s21-ultra-exynos-2100--arm-mali-g78-mp14-live-side-by-side-gpu-benchmark) for live S21 Ultra `SM-G998B` throughput measurements comparing Option 1 Mali GPU against Alibaba MNN 3.6.2 and `llama.cpp` 1.1.0-dev.)*
2. **Non-Blocking Streaming, Hard Timeouts & Native Cancellation**:
   - Replaces blocking `conv.sendMessage()` with `suspendCancellableCoroutine` + `conv.sendMessageAsync(Contents, MessageCallback)` wrapped inside `withTimeoutOrNull(...)` (`22 s` crop / `10 s` numeric on physical phones; `45 s` / `20 s` on software emulators).
   - On timeout, coroutine cancellation, or early token-loop detection (`detectEarlyLoopInStreamingText`), invokes `conv.cancelProcess()` immediately (verified live to cancel native C++ LiteRT-LM in `53 ms`).
   - Configures `RepetitionPenaltyConfig(1.15f)` on `SamplerConfig` and passes `ThinkingConfig(enableThinking = false)` for `supportsThinkingToggle = true` models (`Qwen3.5 0.8B VL`).
3. **Circuit Breaker & Bounded Per-Page Work Budget**:
   - `MAX_CONSECUTIVE_VLM_FAILURES = 2` trips `vlmCircuitBroken`, gracefully bypassing remaining VLM calls in favor of ML Kit + Tesseract so document export never stalls.
   - Bounded per-page caps (`MAX_STRIPS_PER_PAGE = 6`, `MAX_MISSED_ZONES_PER_PAGE = 2`, `MAX_NUMERIC_SUSPECTS_PER_PAGE = 2`, `MAX_VLM_BUDGET_PER_PAGE_MS = 45_000L` on phones) keep multi-page PDF runtimes predictable.
4. **Anchored Cross-Page Context Guard**:
   - Injects `previousPageContext` into strip prompts **only when `!ocrHint.isNullOrBlank()`**, eliminating cross-page header/footer copying onto unreadable cursive handwriting.

---

## 🧩 5. Dual Neural ONNX Layout Engines & Borderless Table Fusion (`IndicDocLayoutEngine.kt`)

[`IndicDocLayoutEngine.kt`](app/src/main/java/com/example/scanocr/conversion/IndicDocLayoutEngine.kt) supports two selectable ONNX models (`LayoutModelType`) via **ONNX Runtime Android `1.22.0`** across **all three OCR modes**:

1. **`Bodhan AI IndicOCR Layout` (`indic_doclayout_int8.onnx`, ~107 MB)**:
   - IITM Bodhan AI / AI4Bharat `PPDocLayoutV3` RT-DETR INT8 (`1024×1024` RGB `[0..1]`).
   - Pure-JVM **`BodhanIndicLayoutPostProcessor`** decodes all **37 Indian-document classes** (`Question`, `Paragraph`, `Answer`, `List`, `Title`, `Section-title`, `Sub-section-title`, `Table`, `Diagram`, `Image`, `Chart`, `Equation`, `Image-caption`, `Table-caption`, `Footer`, `Header`, `Page-number`, `Footnote`, `Index`, etc.) and applies the model's learned pairwise reading-order logits (`order_logits`) alongside NMS.
2. **`DocLayout-YOLO ONNX` (`doclayout_yolo_docstructbench_imgsz1024.onnx`, ~72 MB)**:
   - Aspect-preserving `1024×1024` `(114, 114, 114)` `LetterboxTransform`, automatic decoding for both **YOLOv10 end-to-end `[1, N, 6]`** and **Ultralytics transposed `[1, 14, 21504]`** tensors via pure-JVM **`DocLayoutYoloPostProcessor`**, and class-aware NMS (`IoU 0.45`) across all 10 `DocStructBench` classes.
3. **Hybrid Fusion & Borderless Table Union (`PageLayoutModel.kt`)**:
   - Fuses neural boxes with OpenCV `RuledTableGrid`s (`horizontalYs`, `verticalXs`, `CellMergeSpan`s), deskewed native PDF figures, and uncovered OCR blocks.
   - Detects unruled multi-column schedules (e.g., Circle Rate schedules) via borderless column-alignment union so multi-column data exports into true Word tables rather than interleaved paragraphs.
   - Enforces text-density & giant-figure suppression guards (`DocxFigureWriter.kt` / `IndicDocLayoutEngine.kt`) preventing dense text forms (such as Treasury Challans) from being swallowed as bitmaps.

---

## ⬇️ 6. Resumable Downloads, Background Processing & Notification Architecture

- **[`ResumableModelDownloader.kt`](app/src/main/java/com/example/scanocr/ai/ResumableModelDownloader.kt)** (100% pure-Kotlin, host-JVM unit-tested):
  - Stores in-progress downloads in `<targetDir>/<modelId>_download.part` and `<modelId>_download.meta` (`total=`, `url=`).
  - Follows up to 6 HTTP `301/302/303/307/308` redirects manually so `Range: bytes=<offset>-` is preserved across HuggingFace → CDN cross-host redirects (`huggingface.co` → `us.aws.cdn.hf.co`), while enforcing `https://` on every hop.
  - Handles HTTP `206 Partial Content`, `416 Range Not Satisfiable`, and server `200 OK` fallback cleanly; retries transient network failures with exponential backoff (`2s, 4s, 8s, 12s, 15s`); validates file magic and byte length before atomic rename.
- **[`ModelDownloadService.kt`](app/src/main/java/com/example/scanocr/background/ModelDownloadService.kt)**:
  - Android `dataSync` Foreground Service publishing live determinate download notifications (`%`, MB/MB, transfer speed, **Pause** action) and updating `AiModelManager.aiDownloadSnapshot` / `layoutDownloadSnapshot`.
- **[`BackgroundProcessingService.kt`](app/src/main/java/com/example/scanocr/background/BackgroundProcessingService.kt)** & **[`BackgroundProcessingManager.kt`](app/src/main/java/com/example/scanocr/background/BackgroundProcessingManager.kt)**:
  - Android `dataSync` Foreground Service executing OCR (Word-only `.docx` export), translation, and PDF-to-DOCX conversion with per-task `runningJobs: ConcurrentHashMap<String, Job>` tracking and `activeJobCount: AtomicInteger` so overlapping jobs never prematurely call `stopSelf()`.
  - **End-to-End Cooperative Task Cancellation**: Supports surgical per-task (`ACTION_CANCEL_TASK`) and bulk (`ACTION_CANCEL_ALL_TASKS`) cancellation from Android's foreground notification **`Cancel`** action button, active modal progress dialogs (`ScannedPagesReviewScreen` save dialog & `GalleryScreen` OCR/Translate/Import dialogs), and per-task **`Cancel`** / **`Cancel All`** controls in `SavedDocumentsActivityPanel`. `BackgroundProcessingManager` suppresses late progress callbacks from cancelled tasks, while OCR, translation, PDF, and DOCX engines strictly propagate `CancellationException` and delete atomic `.tmp` files before unwinding.
  - Catches `Throwable` (always rethrowing `CancellationException`) so `OutOfMemoryError`/native failures produce clear error notifications, and verifies `savedDocx != null && savedDocx.exists() && savedDocx.length() > 0L` alongside `PdfGenerationService.lastSaveError`.
  - Tapping any progress/completion notification delivers `MainActivity.EXTRA_OPEN_SAVED_DOCUMENTS = true`, routing directly to `GalleryScreen` where the static **`SavedDocumentsActivityPanel`** (`LiveActivityNotificationOverlay.kt`) summarizes ongoing, recent, and cancelled jobs without floating over any controls.

---

## 🔤 7. Devanagari Lexicon, SymSpell, Statutory Cleanup & Language Smoothing

- **Asset Dictionary (`app/src/main/assets/lexicon/devanagari_lexicon.txt`)**: 10,351 deduplicated Hindi & Marathi words loaded lazily into [`HindiLexicon.kt`](app/src/main/java/com/example/scanocr/conversion/HindiLexicon.kt) with `O(1)` SymSpell 1-delete lookup, Devanagari visual-twin edit costs, and legal bigram disambiguation.
- **Statutory & Cross-Script Cleanup ([`IndicOrthographicCorrector.kt`](app/src/main/java/com/example/scanocr/conversion/IndicOrthographicCorrector.kt))**: Repairs broken matras, scrubs Bengali-digit (`০–৯`) and Bengali-script bleed inside Devanagari/Latin lines, normalizes Indian rupee symbols (`₹`), and enforces positional PAN & GSTIN character-class consistency.
- **Document-Level Majority Language Smoothing (`TranslationTextChunker.kt`)**: Smooths isolated 1-page Devanagari language flips (e.g., Marathi mis-detected inside a Hindi legal dossier) using immutable copy semantics that never erase English or `< 3`-page documents.
- **Zero Redundant Passes**: Finalized lines carry `OcrLineData.isOrthographicallyPolished = true` so export never double-spellchecks.

---

## 🌐 8. Decoupled Offline Machine Translation (100% ML Kit — Zero AI)

- **Strict Isolation**: Only `com.google.mlkit:translate:17.0.3` and `com.google.mlkit:language-id:17.0.6` perform translation and language identification.
- **Deterministic Pre/Post Pipeline (`TranslationGlossaryAndMasker.kt`)**: Hyphen rejoining, Devanagari orthographic repair, opaque token masking (`ZXN0XZ`), longest-match Indian legal/revenue glossary (`Indic ↔ English`), Sanskrit/Tatsama compound protection for `hi ↔ mr` (`<= 200`-char chunks), layout-first cell-by-cell PDF table translation, and non-destructive run-aware `.docx` translation (`DocxRunTranslator.kt`).

---

## 📄 9. Modular Format-Accurate Document Reconstruction

- **[`PdfLayoutReconstructor.kt`](app/src/main/java/com/example/scanocr/conversion/PdfLayoutReconstructor.kt)** (Apache POI `5.2.3`): Reuses `page.precomputedLayout`, normalizes narrow phone-scanned PDFs (`288×432 pt`) to standard A4 (`11,906 twips` width, preventing negative-width crashes), emits native `<w:pPr><w:sectPr>` (`NEXT_PAGE`) breaks on orientation/paper-size changes, groups borderless 2-column letterhead/invoice bands, applies calibrated margins/hanging indents/inline bold lead-ins/Indian legal semantic alignment, and streams `> 12`-page PDFs from disk cache.
- **[`DocxTableWriter.kt`](app/src/main/java/com/example/scanocr/conversion/DocxTableWriter.kt)**: Fixed `<w:tblLayout w:type="fixed"/>` + `<w:tblGrid>`, Devanagari-safe `<w:tblCellMar>`, `cantSplit`, repeating `w:tblHeader`, continuation table merging, horizontal `w:gridSpan` & vertical `w:vMerge`, `<w:br/>` line breaks, right-aligned numeric cells, and dynamic cell font scaling.
- **[`DocxFigureWriter.kt`](app/src/main/java/com/example/scanocr/conversion/DocxFigureWriter.kt)**: Lossless PNG for line-art maps/diagrams/stamps (JPEG 90 for photos), giant false-figure suppression on text-dense pages, `<w:keepNext/>` captions, and borderless 2-cell side-by-side stamp+text tables.
- **[`OoxmlStyleHelper.kt`](app/src/main/java/com/example/scanocr/conversion/OoxmlStyleHelper.kt)**: Valid single complex-script fonts (`w:rFonts w:cs="Nirmala UI"`), matching half-point `w:szCs`, `w:bCs`, `w:iCs`, and `w:lang w:bidi="hi-IN"` / `"mr-IN"`.
- **[`PdfGenerationService.kt`](app/src/main/java/com/example/scanocr/PdfGenerationService.kt)**: Generates iText7 (`7.2.3`) fast image PDFs (`includeOcrTextLayer = false` by default; opt-in searchable sandwich PDFs via `setTextRenderingMode(3)`, automatically embedding any pre-populated `ocrBlocks`) using bounded multi-core parallel JPEG batching (up to 4 cores, `2480 px` embed cap), zero-decode disk JPEG passthrough (`0xFF 0xD8` SOI verification), document-scoped `DocumentFontCache` (`HELVETICA` + lazy `NotoSansDevanagari-Regular.ttf` loaded once per PDF), `256 KB` buffered atomic `.tmp` writes + rename, cooperative `ensureActive()` cancellation cleanup, `lastSaveError` tracking, and verified non-empty `.docx` exports.

---

## 🛡️ 10. Android 15+ 16 KB Page Size Compatibility

For any native `.so` library to load safely on 16 KB Android kernels, every `PT_LOAD` segment must satisfy:

$$\text{p\_vaddr} \pmod{16384} == \text{p\_offset} \pmod{16384} \quad \text{and} \quad \text{align} \ge 2^{14}$$

All **15 / 15** bundled `arm64-v8a` native libraries in the full 4-ABI debug APK have been verified via NDK `llvm-objdump -p`:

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

## 🧪 11. Automated Verification Suite

- **Host-JVM Suite (`./gradlew testDebugUnitTest`)**: **128 / 128 tests across 9 test classes** covering OOXML generation, A4 narrow-PDF normalization, scanning quad geometry/`QuadSmoother`/`clampWarpDimensions`, fast PDF save helpers (`computePdfEmbedDimensions`, `isJpegMagicHeader`, `computeCompressionParallelism`, `atomicTempFileFor`), atomic DOCX cancellation cleanup, `BackgroundProcessingManager` per-task & bulk cancellation + late-progress suppression, `TesseractVotingMath` guards/whitelists/cell grids, ML Kit 6-stage voting, `BodhanIndicLayoutPostProcessor` (37-class RT-DETR + pairwise reading order), `DocLayoutYoloPostProcessor`, SymSpell + legal bigrams, Bengali-bleed/PAN/GSTIN cleanup, `smoothDocumentLanguages`, `ResumableModelDownloader` HTTP `206`/redirects/backoff, `AiModelRuntimeState`, Exynos/Mali `shouldPreferCpuOnlyBackend`, Option 1 `AiGpuBackendPlanner` / `AiGpuExecutionMode` / `AiThroughputBenchmarkResult`, early streaming loop detection, `Qwen3.5` thinking toggle, and non-destructive DOCX translation.
- **Instrumented & On-Device Benchmark Suites**:
  - `ScanningPdfSaveAndCancellationInstrumentedTest`: Live OpenCV Y-plane 20-frame edge tracking (`4.9 ms/frame`), perspective warp & `3072 px` cap, all 6 filters + `blendBitmaps` `8.20×` speedup, 10-page fast/zero-decode/searchable PDF benchmarks (`47–289 ms`), fast `runOcr=false` image import, mid-flight PDF save cancellation, live `BackgroundProcessingService` OCR cancellation (`7 ms`) + recovery, and gallery delete path-traversal containment.
  - `SampleDocumentAccuracyAndFormatTest`: End-to-end Hybrid + Pure Tesseract invoice & affidavit accuracy/determinism benchmarks.
  - `AiAndPhase1EmulatorBenchmarkTest`: Phase 1 fixes + `Bodhan AI IndicOCR` + `Qwen3.5 0.8B VL` emulator verification.
  - `PhotoPdfFullMatrixBenchmarkTest`: Full 12-configuration `Photo.pdf` matrix + 24-page disk-backed streaming benchmark harness (results documented in [BENCHMARKS.md](BENCHMARKS.md)).
  - `ExynosMaliGpuOption1BenchmarkTest`: Live on-device ARM Mali-G78 OpenCL vs CPU XNNPACK `tok/s` & multimodal OCR throughput harness.
  - `ExynosMaliGpuOption1BenchmarkTest` & debug-only `Option1GpuBenchmarkRunner` (launched inside `BackgroundProcessingService` to prevent Samsung One UI `FreecessController` screen-off freezing): Live Option 1 Mali-G78 OpenCL vs. CPU `tok/s` and multimodal OCR verification, complemented by [`gpu-benchmarks/`](gpu-benchmarks/README.md) for side-by-side MNN 3.6.2 & `llama.cpp` 1.1.0-dev benchmarks.
