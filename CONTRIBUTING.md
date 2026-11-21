# Contributing to ScanOCR 🤝

Thank you for your interest in contributing to **ScanOCR**! To maintain code quality, auditability, and production safety, please follow these guidelines when submitting contributions.

---

## 📜 Architectural Invariants & Rules

When contributing code, you must adhere to the following project invariants:

1. **100% Inline Comment Rule**:
   - Every single line of Kotlin, Java, and Gradle code modified or created must have an explanatory inline comment (`// ...` on every line).
   - This ensures comprehensive maintainability and compliance with project auditing standards.

2. **Strict Separation of AI and Machine Translation**:
   - **AI Models**: The Google PaliGemma 2 (3B) Vision-Language Model is strictly dedicated to OCR recognition and deep document layout reconstruction.
   - **Machine Translation**: All translation functionality must be executed exclusively via Google ML Kit Translation (`com.google.mlkit:translate`) and offline Language ID (`com.google.mlkit:language-id`).

3. **Single AI Model Invariant**:
   - Google PaliGemma 2 (3B) is the sole Vision-Language Model supported by ScanOCR. Do not add redundant or unvetted third-party OCR models.

4. **Android 15+ 16 KB Page Size Mandate**:
   - All native shared libraries (`.so`) packaged within the application must be compiled and linked with 16 KB ELF LOAD segment alignment (`align 2**14` or $16,384$ bytes).
   - Any dependency upgrade introducing 4 KB unaligned native binaries will be rejected.

---

## 🛠️ Development Workflow

### Setting up the Environment
1. Fork and clone the repository.
2. Open the project in **Android Studio Ladybug (2024.2+)** or newer.
3. Configure the JDK to **Java 17** or **Java 21**.

### Code Style & Formatting
- Follow official Kotlin coding conventions.
- Maintain Material 3 styling across all Compose UI composables.
- Run unit tests to verify changes:
  ```bash
  ./gradlew testDebugUnitTest
  ```

### Verifying 16 KB Page Alignment
If you add or update any library that packages native binaries (`.so`):
```bash
# Build the debug APK
./gradlew assembleDebug

# Extract .so libraries and check ELF segment alignment
llvm-objdump -p <extracted_library.so> | Select-String "LOAD"
```
Ensure all segments report `align 2**14`.

---

## 📥 Submitting Changes

1. Create a descriptive feature branch:
   ```bash
   git checkout -b feature/my-new-feature
   ```
2. Commit your changes with clear, structured commit messages:
   ```bash
   git commit -m "feat(ocr): enhance Devanagari matra segmentation"
   ```
3. Push to your fork and submit a Pull Request.
4. Ensure all unit tests pass on CI before requesting review.
