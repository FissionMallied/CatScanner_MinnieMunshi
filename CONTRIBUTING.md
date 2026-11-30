# Contributing to ScanOCR 🤝

Thank you for your interest in contributing to **ScanOCR**! To maintain OCR accuracy, privacy, build reliability, and production safety, please follow these architectural invariants and workflows when submitting contributions.

---

## 📜 Architectural Invariants & Rules

When contributing code, please adhere to the following project invariants:

1. **100% On-Device Privacy (Zero Cloud OCR Fallback)**:
   - All image enhancement, OCR detection/recognition, multimodal vision escalation, and machine translation must run strictly on-device.
   - Never add cloud OCR APIs or transmit user document images/text to external servers. Only explicit user-triggered model downloads over HTTPS (with strict TLS verification) are permitted.

2. **Structure-Preserving On-Device Devanagari OCR Contract**:
   - **Stage 1 (Always-Available Offline Fast Path)**: Google ML Kit (`OcrService`) preserving native spatial paragraph blocks, alignment, justification, headings, and real per-line confidence (never fragment paragraphs into isolated text boxes).
   - **Stage 2 (Compact <2 GB Multimodal Vision Escalation)**: Compact (<2 GB) LiteRT-LM Vision-Language Models (`Qwen2-VL 2B`, `InternVL3.5 2B / 1B`, `Apple FastVLM 0.5B`) via `com.google.ai.edge.litertlm:litertlm-android` must operate on real cropped low-confidence / malformed-Devanagari / handwritten strips planned by `CropEscalationPlanner` and patch lines **in-place** inside ML Kit's original blocks.
   - **Pure-JVM Testability**: Keep OCR geometry (`BoxBounds`, `PdfRenderSizer`, `OcrPipelineModels`), Devanagari quality checks (`DevanagariTextQuality`), strip planning (`CropEscalationPlanner`), OOXML geometry (`DocxLayoutGeometry`), and ML Kit text chunking (`TranslationTextChunker`) decoupled from Android/JNI classes so they can be thoroughly unit-tested on the host JVM.

3. **Strict Role Separation Between OCR Vision Models and Machine Translation**:
   - **Multimodal Vision Models (<2 GB LiteRT-LM VLMs)**: Dedicated strictly to on-device OCR transcription on weak/handwritten crops.
   - **Machine Translation**: Executed strictly offline via Google ML Kit Translation (`com.google.mlkit:translate`) and offline Language ID (`com.google.mlkit:language-id`). Never use AI models for translation.

4. **Android 15+ 16 KB Page Size & Dependency Compatibility**:
   - All native shared libraries (`.so`) packaged inside the APK/AAB must have 16 KB ELF `LOAD` segment alignment (`align 2**14` = 16,384 bytes). Any dependency introducing 4 KB unaligned binaries will be rejected.
   - When upgrading `com.google.ai.edge.litertlm:litertlm-android` or Kotlin dependencies, verify Kotlin metadata compatibility against `gradle/libs.versions.toml` (`kotlin = "2.4.0"` matches `litertlm-android:0.19.1`).
   - Keep uncompressed model extensions via `androidResources.noCompress` in `app/build.gradle.kts`, and ensure native memory (`Bitmap`, OpenCV `Mat`, LiteRT `Conversation` / `Engine`) is deterministically released in `finally` / `.use` blocks.

5. **Documentation & Comment Integrity**:
   - Maintain clear, accurate KDoc and inline comments explaining non-obvious algorithms, coordinate transformations, and native lifecycle invariants.
   - Preserve existing comments and docstrings unrelated to your change, and keep `README.md` and `ARCHITECTURE.md` truthful to the code that actually executes.

---

## 🛠️ Development Workflow

### Setting up the Environment
1. Fork and clone the repository.
2. Open the project in **Android Studio Ladybug (2024.2+)** or newer.
3. Configure Gradle JDK to **Java 21** (Android Studio bundled JBR recommended).

### Code Style & Verification
- Follow official Kotlin coding conventions and Material 3 Compose guidelines.
- Run the full JVM unit test suite (currently 63 tests across `ExampleUnitTest`, `DevanagariHybridOcrUnitTest`, and `DocxFormattingAndTranslationUnitTest`) before every commit:
  ```bash
  ./gradlew testDebugUnitTest
  ```
- Verify the full debug build compiles and packages cleanly:
  ```bash
  ./gradlew assembleDebug
  ```

### Inspecting OCR Pipeline Traces on Device
When modifying preprocessing, ML Kit block extraction, or `<2 GB` Vision escalation, test on degraded printed scans and handwritten Devanagari documents and inspect per-page stage telemetry:
```bash
adb logcat -s ScanOCR_Pipeline
```
Each page logs ML Kit block/line counts, accepted/attempted Vision strips, mean confidence, and elapsed time.

### Verifying 16 KB Page Alignment
Whenever you add or update any dependency packaging native `.so` binaries:
```bash
# Build the debug APK
./gradlew assembleDebug

# Extract .so libraries from app/build/outputs/apk/debug/app-debug.apk and check ELF alignment
llvm-objdump -p <extracted_library.so> | Select-String "LOAD"
```
Confirm every `LOAD` segment reports `align 2**14`.

---

## 📥 Submitting Changes

1. Create a descriptive feature branch:
   ```bash
   git checkout -b feature/my-new-feature
   ```
2. Commit your changes with clear, structured commit messages:
   ```bash
   git commit -m "feat(ocr): improve Devanagari table grid alignment in DOCX export"
   ```
3. Push to your fork and submit a Pull Request.
4. Confirm `./gradlew testDebugUnitTest assembleDebug` passes cleanly and include before/after metrics (such as CER on sample scans or unit test coverage) for any OCR or layout changes.
