# Contributing to ScanOCR (`CatScanner_MinnieMunshi`) 🤝

Thank you for your interest in contributing to **ScanOCR**! To maintain OCR accuracy, layout fidelity, strict on-device privacy, native hang-safety, Android 15+ 16 KB compliance, and build reliability, please follow these architectural invariants and workflows when submitting contributions.

---

## 📜 Architectural Invariants & Rules

When contributing code, please adhere to the following non-negotiable project invariants:

1. **100% On-Device Privacy (Zero Cloud OCR Fallback)**:
   - All image conditioning, OCR detection/recognition, layout analysis, multimodal vision escalation, and machine translation must run strictly on-device.
   - Never add cloud OCR APIs or transmit user document images/text to external servers. Only explicit user-triggered model downloads over HTTPS (with strict TLS enforcement across redirects via `ResumableModelDownloader`) are permitted.

2. **Three Selectable On-Device OCR Architectures & Dual Neural ONNX Layout Engines**:
   - **Hybrid ML Kit + Tesseract Targeted Verification (`ProcessingEngine.ML_KIT` — Option 4, Default)**:
     - Google ML Kit (`Devanagari` + `Latin`) performs primary full-page text extraction (plus 90°/180°/270° sideways-scan rescue and full-page Tesseract rescue on empty pages).
     - **Tesseract 5 LSTM** (`tesseract4android:4.9.0`, bundled `eng.traineddata` + `hin.traineddata`) runs targeted verification on weak 2× line crops, zoomed numeric/PAN/GSTIN/date/currency tokens (with safe character whitelists), and faint missed-ink zones, gated by `TesseractVotingMath` anti-truncation guards.
     - **OpenCV `4.12.0`** is preserved strictly for optical image conditioning (paper-border crop, Lab shadow flattening, blue-ink/Sauvola conditioning, camera quad tracking/warping) and physical table/figure geometry—never for text recognition.
   - **Pure Tesseract + Leptonica + Neural Layout (`ProcessingEngine.TESSERACT` — Option 1 + Option 2)**:
     - Performs **100% Tesseract 5 LSTM OCR** (zero Google ML Kit OCR calls) using native **Leptonica** (`AdaptiveMap.backgroundNormMorph`, `Binarize.otsuAdaptiveThreshold`, `Skew.findSkew`, `Enhance.unsharpMasking`), selectable ONNX layout (`Bodhan AI IndicOCR` or `DocLayout-YOLO`), and layout-first per-table-cell Tesseract recognition.
   - **Compact `<2 GB` Vision AI Hybrid (`ProcessingEngine.AI`)**:
     - Adds layout-aware in-place escalation via **5 compact `<2 GB` `.litertlm` Vision-Language Models** (`Qwen2-VL 2B`, `Qwen3.5 0.8B VL`, `InternVL3.5 2B`, `Apple FastVLM 0.5B`, `InternVL3.5 1B`) on `com.google.ai.edge.litertlm:litertlm-android` strictly for handwritten/heavily degraded strips planned by `CropEscalationPlanner`.
   - **Dual Selectable ONNX Layout Engines (`LayoutModelType`)**:
     - Keep both `Bodhan AI IndicOCR Layout` (`indic_doclayout_int8.onnx`, 37-class RT-DETR INT8 + learned reading order) and `DocLayout-YOLO ONNX` (`doclayout_yolo_docstructbench_imgsz1024.onnx`, 10-class DocStructBench) working cleanly across all three OCR modes, with graceful fallback to the OpenCV 4-signal heuristic when no `.onnx` file is installed.
   - **Zero PaddleOCR**: Do not reintroduce PaddleOCR dependencies.

3. **Word-Only Saved Documents OCR & Phone-Only Notifications**:
   - Triggering OCR from **Saved Documents** (`GalleryScreen` / `BackgroundProcessingService.ACTION_START_OCR`) must export **only an editable `.docx` file** (never create a redundant duplicate PDF alongside it).
   - Never add floating in-app notification bars or overlays that obstruct Compose toolbars, buttons, or camera controls. All progress/completion notifications must go through Android's system notification tray (`BackgroundProcessingService` and `ModelDownloadService`), with in-app tracking confined to the static `SavedDocumentsActivityPanel` inside `GalleryScreen`.

4. **Strictly Non-AI Offline Machine Translation**:
   - **Multimodal Vision Models (`<2 GB` LiteRT-LM VLMs)** and **Tesseract 5** are dedicated strictly to OCR.
   - **All translation runs exclusively offline via Google ML Kit Translate (`17.0.3`)** and **ML Kit Language ID (`17.0.6`)**, augmented by deterministic legal/revenue glossary & token masking (`TranslationGlossaryAndMasker`) and non-destructive OOXML run translation (`DocxRunTranslator`). Never use AI models for translation.

5. **Native Hang Safety, Concurrency & Pure-JVM Testability**:
   - **Never call blocking `conv.sendMessage()`** in `AiInferenceService`—always use non-blocking `conv.sendMessageAsync()` with `withTimeoutOrNull(...)` + `conv.cancelProcess()`, `RepetitionPenaltyConfig`, streaming loop detection, and the 2-failure `vlmCircuitBroken` fallback.
   - **Respect hardware GPU routing** (`shouldPreferCpuOnlyBackend()`): do not enable LiteRT-LM OpenCL `Backend.GPU()` blindly on Samsung Exynos / ARM Mali / MediaTek / Tensor GPUs without a verified warmup probe and native timeout guard (see [BENCHMARKS.md](BENCHMARKS.md)).
   - **Serialize native lifecycle**: Guard LiteRT-LM load/unload with `AiModelManager.modelLifecycleMutex`, guard non-reentrant `TessBaseAPI` instances with a Kotlin `Mutex` (`clear()` after every call, `recycle()` on teardown), and release `Bitmap`, Leptonica `Pix`, OpenCV `Mat`, iText7 `PdfGraphicsSession`, ONNX `OrtSession`/`OnnxTensor`, and LiteRT `Conversation`/`Engine` deterministically in `finally` / `.use` blocks.
   - **Catch `Throwable` in background pipelines** (always rethrowing `CancellationException`), verify written output files (`exists() && length() > 0`), and keep `BackgroundProcessingService` `activeJobCount` balanced so concurrent jobs are never killed prematurely.
   - **Keep pure logic host-JVM testable**: Keep geometry, scanning/PDF helpers, cancellation state, voting, post-processing, downloader, and classifier logic (`DocumentQuadGeometry`, `QuadSmoother`, `TypographyEstimator`, `ImageProcessor.clampWarpDimensions`, `PdfGenerationService` companion helpers, `BackgroundProcessingManager`, `BoxBounds`, `PdfRenderSizer`, `OcrPipelineModels`, `DevanagariTextQuality`, `TesseractVotingMath`, `NumericCitationVerifier`, `DensePageBandPlanner`, `CropEscalationPlanner`, `PageLayoutModel`, `DocLayoutYoloPostProcessor`, `BodhanIndicLayoutPostProcessor`, `DocxLayoutGeometry`, `IndicOrthographicCorrector`, `HindiLexicon`, `TranslationTextChunker`, `TranslationGlossaryAndMasker`, `ResumableModelDownloader`, `AiGpuBackendPlanner`, `AiInferenceService.shouldPreferCpuOnlyBackend`, `AiInferenceService.detectEarlyLoopInStreamingText`) decoupled from Android runtime classes.

6. **Android 15+ 16 KB Page Size & Dependency Compatibility**:
   - Every 64-bit native `.so` library packaged in the APK/AAB must have 16 KB ELF `PT_LOAD` alignment (`align 2**14` = 16,384 bytes). Any dependency introducing 4 KB unaligned binaries will be rejected.
   - Keep uncompressed model extensions (`"task", "bin", "model", "pb", "tflite", "onnx", "litertlm", "gguf", "traineddata"`) in `androidResources.noCompress` inside `app/build.gradle.kts`.
   - When upgrading `litertlm-android` or Kotlin, verify Kotlin metadata compatibility against `gradle/libs.versions.toml` (`kotlin = "2.4.0"` matches `litertlm-android:0.19.1`).

7. **Documentation & Benchmark Integrity**:
   - Maintain clear KDoc and inline comments explaining non-obvious geometry, OCR voting rules, and native lifecycle contracts.
   - Keep `README.md`, `ARCHITECTURE.md`, `BENCHMARKS.md`, and `CONTRIBUTING.md` truthful to the code that actually executes and backed by real measurements.
   - Never commit large model weights (`.litertlm`, `.onnx`, `.gguf`), sample PDFs, pulled `.docx` test artifacts, or `scratch/` directories (enforced via `.gitignore`).

---

## 🛠️ Development Workflow

### Setting up the Environment
1. Fork and clone the repository:
   ```bash
   git clone https://github.com/FissionMallied/CatScanner_MinnieMunshi.git
   cd CatScanner_MinnieMunshi
   ```
2. Open the project in **Android Studio Ladybug (2024.2+)** or newer.
3. Configure Gradle JDK to **Java 21** (Android Studio bundled JBR recommended).

### Code Style & Verification
- Follow official Kotlin coding conventions and Material 3 Compose guidelines.
- Run the full **128-test JVM unit test suite** across all **9 test classes** (`ExampleUnitTest`, `Phase3AndArchitectureUnitTest`, `ScanningPdfSaveAndCancellationUnitTest`, `ResumableDownloaderAndUiStateUnitTest`, `MlKitArchitectureAndPhase12UnitTest`, `DocxFormattingAndTranslationUnitTest`, `WindowsHybridPortUnitTest`, `DevanagariHybridOcrUnitTest`, and `Phase1AndBodhanQwenUnitTest`) before every commit:
  ```bash
  ./gradlew testDebugUnitTest
  ```
- Verify the full multi-ABI debug APK compiles and packages cleanly (use `-Pscanocr.targetAbi=x86_64` or `arm64-v8a` only for fast local dev installs):
  ```bash
  ./gradlew assembleDebug
  ```
- Run on-device instrumentation benchmarks on an Android emulator or device:
  ```bash
  ./gradlew installDebug installDebugAndroidTest
  adb shell am instrument -w -e class com.example.scanocr.ScanningPdfSaveAndCancellationInstrumentedTest com.example.scanocr.test/androidx.test.runner.AndroidJUnitRunner
  adb shell am instrument -w -e class com.example.scanocr.SampleDocumentAccuracyAndFormatTest com.example.scanocr.test/androidx.test.runner.AndroidJUnitRunner
  # Optional Phase 1 / Full Photo.pdf Matrix suites (guarded by Assume when test assets are absent):
  adb shell am instrument -w -e class com.example.scanocr.AiAndPhase1EmulatorBenchmarkTest com.example.scanocr.test/androidx.test.runner.AndroidJUnitRunner
  adb shell am instrument -w -e class com.example.scanocr.PhotoPdfFullMatrixBenchmarkTest com.example.scanocr.test/androidx.test.runner.AndroidJUnitRunner
  ```

### Inspecting OCR Pipeline Traces on Device
Inspect live per-page stage telemetry across Hybrid ML Kit + Tesseract, Pure Tesseract + Leptonica + ONNX Layout, and `<2 GB` AI Mode:
```bash
adb logcat -s MlKitOcrArch:I TesseractOcr:I ScanOCR_Pipeline:I
```

### Verifying 16 KB Page Alignment
Whenever you add or update any dependency packaging native `.so` binaries:
```bash
./gradlew assembleDebug
# Extract arm64-v8a .so libraries from app/build/outputs/apk/debug/app-debug.apk and inspect ELF LOAD segments:
llvm-objdump -p <extracted_library.so> | grep LOAD
```
Confirm every `LOAD` segment reports `align 2**14`.

---

## 📥 Submitting Changes

1. Create a descriptive feature branch:
   ```bash
   git checkout -b feature/my-improvement
   ```
2. Commit your changes with clear, structured commit messages:
   ```bash
   git commit -m "feat(ai): add Exynos/Mali CPU routing, async timeout cancellation, and Qwen3.5 thinking toggle"
   ```
3. Push to your fork and submit a Pull Request against `main`.
4. Confirm `./gradlew testDebugUnitTest assembleDebug` passes with 0 failures and include measured before/after OCR, layout, or latency metrics for any pipeline change.
