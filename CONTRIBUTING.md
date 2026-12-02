# Contributing to ScanOCR (`CatScanner_MinnieMunshi`) 🤝

Thank you for your interest in contributing to **ScanOCR**! To maintain OCR accuracy, layout fidelity, strict on-device privacy, Android 15+ 16 KB compliance, and build reliability, please follow these architectural invariants and workflows when submitting contributions.

---

## 📜 Architectural Invariants & Rules

When contributing code, please adhere to the following non-negotiable project invariants:

1. **100% On-Device Privacy (Zero Cloud OCR Fallback)**:
   - All image conditioning, OCR detection/recognition, layout analysis, multimodal vision escalation, and machine translation must run strictly on-device.
   - Never add cloud OCR APIs or transmit user document images/text to external servers. Only explicit user-triggered model downloads over HTTPS (with strict TLS verification) are permitted.

2. **Three Selectable On-Device OCR Architectures & Strict Role Separation**:
   - **Hybrid ML Kit + Tesseract Targeted Verification (`ProcessingEngine.ML_KIT` — Option 4, Default)**:
     - Google ML Kit (`Devanagari` + `Latin`) performs primary full-page text extraction preserving native spatial paragraph blocks, alignment, headings, and per-word confidences.
     - **Tesseract 5 LSTM** (`tesseract4android:4.9.0`, bundled `eng.traineddata` + `hin.traineddata`) runs targeted verification on weak 2x line crops, zoomed numeric/PAN/GSTIN/date/currency tokens (with safe character whitelists), and faint missed-ink zones, gated by `TesseractVotingMath` anti-truncation guards.
     - **OpenCV `4.12.0`** is preserved strictly for optical image conditioning (paper-border crop, Lab shadow flattening, blue-ink/Sauvola conditioning, camera quad tracking/warping) and physical table/figure geometry—never for text recognition.
   - **Pure Tesseract + Leptonica + DocLayout-YOLO (`ProcessingEngine.TESSERACT` — Option 1 + Option 2)**:
     - Performs **100% Tesseract 5 LSTM OCR** (zero Google ML Kit OCR calls) using native **Leptonica** (`AdaptiveMap.backgroundNormMorph`, `Binarize.otsuAdaptiveThreshold`, `Skew.findSkew`, `Enhance.unsharpMasking`), **DocLayout-YOLO ONNX** (`IndicDocLayoutEngine`), and **layout-first per-table-cell Tesseract recognition** so multi-column invoices and court index tables stay column-accurate.
   - **Compact `<2 GB` Vision AI Hybrid (`ProcessingEngine.AI`)**:
     - Adds layout-aware in-place escalation via compact `<2 GB` `.litertlm` Vision-Language Models (`Qwen2-VL 2B`, `InternVL3.5 2B / 1B`, `Apple FastVLM 0.5B`) on `com.google.ai.edge.litertlm:litertlm-android` strictly for handwritten/heavily degraded strips planned by `CropEscalationPlanner`.
   - **Zero PaddleOCR**: Do not reintroduce PaddleOCR dependencies.

3. **Strictly Non-AI Offline Machine Translation**:
   - **Multimodal Vision Models (`<2 GB` LiteRT-LM VLMs)** and **Tesseract 5** are dedicated strictly to OCR.
   - **All translation runs exclusively offline via Google ML Kit Translate (`17.0.3`)** and **ML Kit Language ID (`17.0.6`)**, augmented by deterministic legal/revenue glossary & token masking (`TranslationGlossaryAndMasker`) and non-destructive OOXML run translation (`DocxRunTranslator`). Never use AI models for translation.

4. **Pure-JVM Testability & Native Lifecycle Safety**:
   - Keep pure geometry, voting, and formatting logic (`BoxBounds`, `PdfRenderSizer`, `OcrPipelineModels`, `DevanagariTextQuality`, `TesseractVotingMath`, `NumericCitationVerifier`, `DensePageBandPlanner`, `CropEscalationPlanner`, `PageLayoutModel`, `DocxLayoutGeometry`, `IndicOrthographicCorrector`, `HindiLexicon`, `TranslationTextChunker`, `TranslationGlossaryAndMasker`) decoupled from Android/JNI runtime dependencies so host-JVM tests execute fast and deterministically.
   - Guard non-reentrant `TessBaseAPI` instances with a Kotlin `Mutex` and call `clear()` after every call and `recycle()` on teardown.
   - Deterministically release native memory (`Bitmap`, Leptonica `Pix`, OpenCV `Mat` & `MatOfPoint` contours, iText7 `PdfGraphicsSession`, ONNX `OrtSession`/`OnnxTensor`, LiteRT `Conversation`/`Engine`) in `finally` or `.use` blocks.

5. **Android 15+ 16 KB Page Size & Dependency Compatibility**:
   - Every 64-bit native `.so` library packaged in the APK/AAB must have 16 KB ELF `PT_LOAD` alignment (`align 2**14` = 16,384 bytes). Any dependency introducing 4 KB unaligned binaries will be rejected.
   - Keep uncompressed model extensions (`"task", "bin", "model", "pb", "tflite", "onnx", "litertlm", "gguf", "traineddata"`) in `androidResources.noCompress` inside `app/build.gradle.kts`.
   - When upgrading `litertlm-android` or Kotlin, verify Kotlin metadata compatibility against `gradle/libs.versions.toml` (`kotlin = "2.4.0"` matches `litertlm-android:0.19.1`).

6. **Documentation & Comment Integrity**:
   - Maintain clear KDoc and inline comments explaining non-obvious geometry, OCR voting rules, and native lifecycle contracts.
   - Keep `README.md`, `ARCHITECTURE.md`, and `CONTRIBUTING.md` truthful to the code that actually executes.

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
- Run the full **97-test JVM unit test suite** across all 6 test classes (`ExampleUnitTest`, `DevanagariHybridOcrUnitTest`, `DocxFormattingAndTranslationUnitTest`, `MlKitArchitectureAndPhase12UnitTest`, `Phase3AndArchitectureUnitTest`, and `WindowsHybridPortUnitTest`) before every commit:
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
  adb shell am instrument -w -e class com.example.scanocr.SampleDocumentAccuracyAndFormatTest com.example.scanocr.test/androidx.test.runner.AndroidJUnitRunner
  ```

### Inspecting OCR Pipeline Traces on Device
Inspect live per-page stage telemetry across Hybrid ML Kit + Tesseract, Pure Tesseract + Leptonica + DocLayout-YOLO, and `<2 GB` AI Mode:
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
   git commit -m "feat(ocr): add Tesseract 5 targeted crop verification and Leptonica mode"
   ```
3. Push to your fork and submit a Pull Request against `main`.
4. Confirm `./gradlew testDebugUnitTest assembleDebug` passes with 0 failures and include measured before/after OCR or layout metrics for any pipeline change.
