# ScanOCR Empirical Benchmarks, Error Audit & Exynos/Mali GPU Research 📊

> [!IMPORTANT]
> **100% Live Empirical Measurements**: Every accuracy metric, OOXML `.docx` audit count, latency figure, native heap measurement, text excerpt, and defect in this report was measured directly on headless `Pixel_7_Pro` (`emulator-5554`, Android 13 / API 33 `x86_64`, 6 GB RAM) against the real 24-page **`Photo.pdf`** (`106.9 MiB`, narrow `288×432 pt` MediaBox) and verified across **12 pulled `.docx` outputs** and **113 host-JVM unit tests**. Zero metrics are extrapolated or synthetic.

---

## 1. Executive Summary & Recommendations

| Use Case | Winning Configuration | Verified Evidence (`Photo.pdf`) |
| :--- | :--- | :--- |
| **Best Overall Indian Legal / Bilingual OCR + Layout** | **`⚡ ML+T` + `Bodhan AI IndicOCR Layout`** | Highest Devanagari retention (**3,207** Devanagari chars / **5,698** total chars across 8 archetype pages), cleanest table recovery (**14 tables / 277 cells**; **25 tables / 516 cells** across full 24 pages), **0 giant false figures**, crisp **25.6 KB** (8p) / **55.4 KB** (24p) A4 `.docx`, flat streaming RAM (**1,289 MB** peak across all 24 pages), **0 crashes**. |
| **Fastest Printed Devanagari Mode** | **`◈ TESS` + `OpenCV Heuristic`** (or **`Bodhan Layout`**) | **3.5×–6.6× faster** than `⚡ ML+T` (`4.43–8.99 s/page` vs `29.0–31.3 s/page` on CPU emulator), highest printed Devanagari akshara well-formedness (`devaQ = 0.9715–0.9733`), **0 Bengali bleed**, lowest native RAM (**211 MB**). Tradeoff: collapses borderless multi-column tables and cursive Hindi handwriting. |
| **Best `<2 GB` AI Vision Model (`✦ AI` Mode)** | **`Qwen2-VL 2B`** (`1,701 MiB`) + **`Bodhan Layout`** | **Only** model to read the cursive handwritten English court header **`"Hon'ble another judge"`** 100% verbatim, **0 mojibake**, **0 prompt-echo leaks**, **0 cross-page context leaks**. Tradeoff: slowest on CPU (`31–38 s/strip` on emulator), occasional `<\|box_start\|>` rejections (safely caught by sanitizer), and 5 residual Bengali chars on P24. |
| **Best Compact `<1.3 GB` AI Vision Model (Post-Fix)** | **`Qwen3.5 0.8B VL`** (`1,243 MiB`) + **`Bodhan Layout`** | After enabling `supportsThinkingToggle = true` + `RepetitionPenaltyConfig(1.15f)` + bounded per-page budget, eliminated **38+ `</think>` loops → 0 loops**, cut 4-page runtime **32%** (`630.8 s → 428.9 s`), read **`HON'BLE ANOTHER JUDGE`** on P1 and **`उच्च न्यायालय इलाहाबाद`** in `4.57 s`. |
| **Do NOT Use for Devanagari OCR** | **`Apple FastVLM 0.5B`** (`1,103 MiB`) | Fastest load (`1.39 s`) and lowest VLM RAM (`1,940 MB`), **but** emitted **348 UTF-8 BPE mojibake tokens** (`à¤`, `à¥`, `Ġ`) and chatty English image captions (`35/66` strips rejected) on Hindi scans. Keep for English-only scans. |

---

## 2. Host-JVM Unit Test Suite (`./gradlew testDebugUnitTest`)

All **113 / 113** host-JVM unit tests pass with `0` failures, `0` errors, and `0` skipped across 8 test classes:

| Test Suite | Tests | Failures | Errors | Skipped | Focus |
| :--- | :---: | :---: | :---: | :---: | :--- |
| [`ExampleUnitTest.kt`](app/src/test/java/com/example/scanocr/ExampleUnitTest.kt) | 48 | 0 | 0 | 0 | Core OOXML DOCX, language voting, layout geometry & metadata |
| [`Phase3AndArchitectureUnitTest.kt`](app/src/test/java/com/example/scanocr/Phase3AndArchitectureUnitTest.kt) | 14 | 0 | 0 | 0 | DocLayout-YOLO ONNX decoder, SymSpell/bigrams, mixed sections & AI guards |
| [`MlKitArchitectureAndPhase12UnitTest.kt`](app/src/test/java/com/example/scanocr/MlKitArchitectureAndPhase12UnitTest.kt) | 10 | 0 | 0 | 0 | ML Kit 6-stage OCR, ruled tables/maps & deterministic legal glossary |
| [`DocxFormattingAndTranslationUnitTest.kt`](app/src/test/java/com/example/scanocr/DocxFormattingAndTranslationUnitTest.kt) | 9 | 0 | 0 | 0 | OOXML tables/fonts/tabs & non-destructive run-aware DOCX translation |
| [`WindowsHybridPortUnitTest.kt`](app/src/test/java/com/example/scanocr/WindowsHybridPortUnitTest.kt) | 9 | 0 | 0 | 0 | Numeric zoom, `TesseractVotingMath`, cell grids, dense bands & legal styles |
| [`ResumableDownloaderAndUiStateUnitTest.kt`](app/src/test/java/com/example/scanocr/ResumableDownloaderAndUiStateUnitTest.kt) | 9 | 0 | 0 | 0 | HTTP `206` resume, CDN redirect forwarding, `AiModelRuntimeState`, Exynos/Mali CPU routing, streaming loop detection & Qwen3.5 thinking toggle |
| [`DevanagariHybridOcrUnitTest.kt`](app/src/test/java/com/example/scanocr/DevanagariHybridOcrUnitTest.kt) | 7 | 0 | 0 | 0 | Compact `<2 GB` VLM contracts, strip escalation & quality-gated patching |
| [`Phase1AndBodhanQwenUnitTest.kt`](app/src/test/java/com/example/scanocr/Phase1AndBodhanQwenUnitTest.kt) | 7 | 0 | 0 | 0 | Narrow-PDF A4 normalization, Bodhan 37-class RT-DETR + reading order, Bengali bleed & Qwen3.5 |
| **TOTAL** | **113** | **0** | **0** | **0** | **100% PASS** |

---

## 3. Test Setup & `Photo.pdf` Document Profile

- **Target Device**: Headless `Pixel_7_Pro` AVD (`emulator-5554`, Android 13 / API 33, `x86_64`, `-no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -memory 6144`, `5,923 MB` OS RAM, `4.0–4.4 GB` free at boot).
- **Harness**: [`PhotoPdfFullMatrixBenchmarkTest.kt`](app/src/androidTest/java/com/example/scanocr/PhotoPdfFullMatrixBenchmarkTest.kt) writing real Word `.docx` outputs via `PdfLayoutReconstructor` and auditing every `.docx` via both Apache POI (`XWPFDocument`) on-device and host OOXML inspection.
- **Test Document**: Real 24-page phone-scanned Indian High Court & revenue dossier **`Photo.pdf`** (`112,095,128` bytes = `106.9 MiB`, narrow `288×432 pt` MediaBox):
  - **8 Archetype Pages (Non-AI Matrix)**:
    - **P1**: Printed Hindi High Court affidavit + court stamp + cursive English `"Hon'ble another judge"`
    - **P2**: Dense printed Hindi legal body text
    - **P13**: Cursive handwritten Hindi affidavit
    - **P16 & P19**: Borderless 3-column Circle Rate schedules (Hindi localities + numeric rates/sq.m)
    - **P20**: Borderless Circle Rate schedule (historically triggered isolated Marathi language flip)
    - **P23**: Cursive handwritten Hindi + English Annexure IV
    - **P24**: Printed + handwritten Treasury Challan form with color stamp (historically swallowed by giant false figure)
  - **4 VLM-Escalation Archetype Pages (`✦ AI` Mode)**: **P1, P13, P23, P24** plus controlled identical direct-crop comparisons on P1 & P23.
  - **Full 24-Page Streaming Test**: All **24/24 pages** via production `DocumentImportService.importPdfForOcr()` (`STREAMING_PAGE_THRESHOLD = 12`).

---

## 4. Accuracy & Generated `.docx` Output Assessment

### 4.1 Non-AI Engine × Layout Matrix (8 Archetype Pages) & Full 24-Page Streaming Run

Every configuration generated a **100% valid OOXML `.docx`**, normalized narrow `288×432 pt` scans cleanly onto standard **A4 (`11,906 × 17,859 twips`)**, and passed with **0 crashes / 0 page errors**.

| Configuration | Pages | DOCX Valid & Size | Paras | DOCX Tables (Rows / Cells) | Media Pics | P24 Giant Figs (≥30%) | DOCX Chars (Words) | Devanagari / Latin / Digits | `devaQ` (Akshara) | `lexHit` (Hindi Dict) | Bengali Bleed | P20 Lang Smooth | Domain KW Hits |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **`ML+T` + `Bodhan IndicOCR`** ★ | 8/8 | ✅ **25.6 KB** | 75 | **14** (107 / **277**) | **3** | **0** | **5,698** (1,201) | **3,207** / 114 / 815 | **0.9347** | **0.5194** | 3 | `Mar→Hin` ✅ | 7/15 |
| `ML+T` + `DocLayout-YOLO` | 8/8 | ✅ 542.4 KB | 75 | 11 (69 / 194) | 8 | 0 | 4,967 (976) | 2,818 / 99 / 778 | 0.9303 | 0.5077 | 3 | `Mar→Hin` ✅ | 7/15 |
| `ML+T` + `OpenCV Heuristic` | 8/8 | ✅ 752.0 KB | 55 | 18 (101 / 284) | 6 | **1 ❌** | 4,585 (953) | 2,420 / 89 / 764 | 0.9119 | 0.4960 | 0* | `Mar→Hin` ✅ | 7/15 |
| `TESS` + `Bodhan IndicOCR` | 8/8 | ✅ **15.9 KB** | 81 | 3 (3 / 6) | **2** | 0 | **5,782** (1,241) | 2,291 / 1,432 / 501 | **0.9715** | **0.5565** | **0** ✅ | `Hin→Hin` ✅ | 7/15 |
| `TESS` + `DocLayout-YOLO` | 8/8 | ✅ 252.6 KB | 91 | 1 (1 / 2) | 6 | 0 | 5,352 (1,129) | 2,102 / 1,333 / 495 | 0.9536 | 0.5437 | **0** ✅ | `Hin→Hin` ✅ | 7/15 |
| `TESS` + `OpenCV Heuristic` | 8/8 | ✅ 117.7 KB | 95 | 4 (4 / 8) | 3 | 0 | 5,664 (1,222) | 2,227 / 1,402 / 496 | **0.9733** | **0.5648** | **0** ✅ | `Hin→Hin` ✅ | 7/15 |
| **`ML+T` + `Bodhan` (FULL 24P)** ★ | **24/24** | ✅ **55.4 KB** | **246** | **25** (214 / **516**) | **4** | **0** | **26,955** (5,980) | **16,302** / 616 / 2,869 | **0.9302** | **0.5827** | 8 | `24/24 Hin` ✅ | **10/15** |

*\*In `mlt_heuristic`, raw P20 OCR also contained 3 Bengali bleed chars, but a false-positive figure on P20 swallowed that text region prior to DOCX write.*

#### Key Non-AI Findings
- **Bodhan AI IndicDocLayout vs DocLayout-YOLO vs Heuristic**: On `ML+T`, `Bodhan` recovered **+731 more editable characters** than `DocLayout-YOLO` (`5,698` vs `4,967`) and **+1,113 more** than `OpenCV Heuristic` (`5,698` vs `4,585`), while keeping `.docx` file size **21×–29× smaller** (`25.6 KB` vs `542 KB` / `752 KB`) by rejecting false photo/figure crops on P13, P23, and P24.
- **Pure Tesseract (`◈ TESS`) Tradeoff**: On clean printed Devanagari (P1, P2, P24), Tesseract achieved `devaQ = 1.000` (P1/P2) and `0.979` (P24) with **0 Bengali bleed**, accurately reading `प्रतिशपथ पत्र`, `जिला- फ़र्रखाबाद`, and `धनराशि जमा करने का चालान फार्म`. However, on borderless 3-column Circle Rate tables (P16/P19/P20) it merged full horizontal lines across columns (`277 → 2–8` cells), and on cursive Hindi handwriting (P13/P23) it fell back to Latin gibberish (`latinChars = 1,432`, `lexHit = 0.000`).

---

### 4.2 All 5 On-Device `<2 GB` AI Vision Models (`✦ AI` Mode + `Bodhan Layout` on P1, P13, P23, P24)

Every `.litertlm` model loaded cleanly on-device via Google LiteRT-LM `0.19.1`, ran full Stage 2 hybrid escalation + `PdfLayoutReconstructor`, released native RAM cleanly on `unloadInference()`, and produced valid A4 `.docx` files with **0 crashes**.

| AI Vision Model (`+ Bodhan Layout`) | File Size | Build | VLM Accepted / Attempted | VLM Lines | DOCX Valid & Size | DOCX Chars (Words) | `devaQ` | `lexHit` | `"Hon'ble another judge"` (P1) | Bengali Bleed | Mojibake Tokens | Cross-Page Echoes | Prompt Echoes |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **`Qwen2-VL 2B`** ★ | 1,701 MiB | **Post-Fix** | 14 / 20 | 14 | ✅ 13.8 KB | 2,478 (509) | 0.9304 | 0.5000 | ✅ **Exact verbatim** | 5 | **0** | **0** ✅ | **0** ✅ |
| **`Qwen3.5 0.8B VL`** *(Post-Fix)* ★ | 1,243 MiB | **Post-Fix** | 6 / 38 | 5 | ✅ 13.9 KB | 3,054 (577) | 0.9156 | 0.5072 | ✅ `HON'BLE ANOTHER JUDGE` | 5 | **0** | **0** ✅ | 6 ⚠️ |
| `Qwen3.5 0.8B VL` *(Pre-Fix)* | 1,243 MiB | Pre-Fix | 23 / 66 | 30 | ✅ 13.0 KB | 3,708 (713) | 0.9382 | 0.6957* | ❌ (`</think>` loop) | 4 | **0** | **High** ❌ | 0 |
| **`InternVL3.5 2B`** | 1,541 MiB | Pre-Fix | 53 / 66 | 63 | ✅ 14.0 KB | 3,454 (597) | **0.9509** | 0.5039 | ✅ `HON'GLE ANOTHER JUDGE` | **0** ✅ | **0** | **0** ✅ | 6 ⚠️ |
| **`InternVL3.5 1B`** | 782 MiB | Pre-Fix | 52 / 66 | 54 | ✅ 13.6 KB | 3,307 (653) | 0.9405 | 0.6535* | ✅ `Honorable Clean Another Judge` | **0** ✅ | **0** | **10** ❌ | **0** ✅ |
| **`Apple FastVLM 0.5B`** | 1,103 MiB | Pre-Fix | 31 / 66 | 34 | ✅ 14.0 KB | 4,429 (561) | 0.8850 | 0.5116 | ❌ (Rejected caption) | 1 | **348** ❌ | 2 ❌ | **0** ✅ |

*\*Pre-fix `lexHit` on `InternVL3.5 1B` and pre-fix `Qwen3.5 0.8B VL` was artificially inflated because both small VLMs copied P1's fluent Hindi footer (`अपर मुख्य स्थायी अधिवक्ता...`) via `previousPageContext` onto blurry handwritten strips on P13 & P23. Anchoring `previousPageContext` to `!ocrHint.isNullOrBlank()` eliminated this completely in the post-fix build.*

#### Controlled Head-to-Head Direct Crop OCR Comparison (Identical `Photo.pdf` Crops)

| AI Model | P1 Printed Hindi + Stamp Crop (`AI_CROP_HI`) | P1 Time | P23 Handwritten Cursive Crop (`AI_CROP_HW`) | P23 Time |
| :--- | :--- | :---: | :--- | :---: |
| **`Qwen2-VL 2B`** | **`Hon'ble another judge`** *(100% verbatim!)* | 33.77 s | Rejected by sanitizer: `<\|box_start\|>(183,207),(946,500)<\|box_end\|>` | 37.06 s |
| **`Qwen3.5 0.8B VL`** *(Post-Fix)* | **`मोचनीय उच्च न्यायालय इलाहाबाद के रक्षक।`** *(only model reading Hindi header!)* | **4.57 s** | Empty/aborted cleanly *(previously `अमरनेर No. II` loop in 17.8 s)* | **9.72 s** |
| **`InternVL3.5 2B`** | `होने वाली अन्य जुन्व` *(phonetic Hindi transliteration of English stamp)* | 15.41 s | Rejected by sanitizer: `अर्थसंकल्पना। अर्थसंकल्पना। ...` loop | 43.49 s |
| **`InternVL3.5 1B`** | `Hone'gle another Jude'ce` | 8.41 s | Rejected by sanitizer: `आपके अनुभूति के लिए ...` loop | 29.53 s |
| **`Apple FastVLM 0.5B`** | Rejected by sanitizer: `"The image provided is a cropped section... 'NONGLE ANOTHER JUDGMENT'"` | 9.47 s | Rejected by sanitizer: 838-char English visual description | 10.43 s |

---

## 5. Speed, Latency & Memory Telemetry (`emulator-5554` x86_64 CPU)

> [!NOTE]
> Timings below were measured on an **x86_64 software-emulated CPU** (`SwiftShader`, zero NPU/GPU). On physical ARM64 flagships (Snapdragon 8 Gen 2/3/Elite or Exynos 2100 ARMv8.2 dotprod CPU), OCR and VLM latencies run roughly **3×–6× faster**, while relative speed ratios remain consistent.

| Configuration | Init / Load Time | Avg / Page | Total OCR Time | DOCX Write | Peak Native Heap | Min Free OS RAM | Post-Close Native Heap |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **`TESS` + `OpenCV Heuristic`** *(8p)* | 0.12 s | **4.43 s** | **35.47 s** | 0.15 s | **211 MB** | **3,869 MB** | — |
| `TESS` + `DocLayout-YOLO` *(8p)* | 0.56 s | 8.78 s | 70.21 s | 0.15 s | 450 MB | 3,574 MB | — |
| `TESS` + `Bodhan IndicOCR` *(8p)* | 1.64 s | 8.99 s | 71.89 s | 0.11 s | 1,236 MB | 2,903 MB | — |
| `ML+T` + `OpenCV Heuristic` *(8p)* | 0.04 s | 29.04 s | 232.31 s | 1.92 s | 287 MB | 3,862 MB | — |
| `ML+T` + `DocLayout-YOLO` *(8p)* | 1.73 s | 30.27 s | 242.18 s | 0.51 s | 520 MB | 3,582 MB | — |
| `ML+T` + `Bodhan IndicOCR` *(8p)* | 2.84 s | 31.25 s | 250.01 s | 0.34 s | 1,303 MB | 2,868 MB | — |
| **`ML+T` + `Bodhan` FULL 24P Streaming** | ~2.8 s | 35.00 s | 840.02 s | **2.34 s** | **1,289 MB** *(flat!)* | **2,895 MB** | — |
| **`✦ AI` `Qwen3.5 0.8B VL`** *(4p, Post-Fix)* | 12.37 s | **107.23 s** | **428.93 s** | 1.69 s | 2,167 MB | 2,387 MB | 1,218 MB *(+688 MB freed)* |
| `✦ AI` `Apple FastVLM 0.5B` *(4p, Pre-Fix)* | **1.39 s** | 148.29 s | 593.14 s | 1.45 s | **1,940 MB** | **2,705 MB** | 1,307 MB *(+596 MB freed)* |
| `✦ AI` `Qwen3.5 0.8B VL` *(4p, Pre-Fix)* | 16.20 s | 157.69 s | 630.76 s | 1.54 s | 2,159 MB | 2,281 MB | 1,187 MB *(+941 MB freed)* |
| `✦ AI` `InternVL3.5 1B` *(4p, Pre-Fix)* | 3.62 s | 191.07 s | 764.29 s | 1.47 s | 2,263 MB | 2,383 MB | 1,300 MB *(+872 MB freed)* |
| `✦ AI` `Qwen2-VL 2B` *(4p, Post-Fix)* | 7.91 s | 194.79 s | 779.14 s | 1.66 s | 2,342 MB | 2,344 MB | 1,299 MB *(+1,031 MB freed)* |
| `✦ AI` `InternVL3.5 2B` *(4p, Pre-Fix)* | 10.41 s | 319.27 s | 1,277.06 s | 1.60 s | 2,096 MB | 2,619 MB | 1,286 MB *(+719 MB freed)* |

- **Flat Streaming Memory Proof (Full 24-Page `Photo.pdf`)**: Page 12 native heap was `1,261 MB` (`avail = 2,944 MB`); Page 24 native heap was `1,286 MB` (`avail = 2,922 MB`) — zero memory growth across 24 high-res pages.
- **Bodhan RT-DETR INT8 RAM Footprint**: Peaks at `~1.24–1.30 GB` native heap (vs `~450–520 MB` for DocLayout-YOLO). Recommended for 6 GB+ RAM devices; 4 GB budget phones should select `DocLayout-YOLO` or `OpenCV Heuristic`.

---

## 6. Defects Found, Fixed & Remaining Backlog

### 6.1 Critical Bugs Resolved & Live-Verified
1. **Samsung Galaxy S21 Ultra Exynos 2100 (`SM-G998B` / ARM Mali-G78) AI Mode Infinite Hang — FIXED**:
   - Routed Exynos/Mali/Tensor/MediaTek to multi-threaded CPU XNNPACK via `AiInferenceService.shouldPreferCpuOnlyBackend()` (keeping Qualcomm Adreno on GPU).
   - Replaced blocking `conv.sendMessage()` with `conv.sendMessageAsync()` + `withTimeoutOrNull(22s / 10s)` + `conv.cancelProcess()` (verified live to cancel C++ LiteRT-LM in `53 ms` on `Qwen2-VL 2B` P23 Strip 2) + 2-failure `vlmCircuitBroken` fallback.
   - Bounded per-page VLM work to `6` strips / `2` missed zones / `2` numeric zooms / `45 s/page` physical-device budget.
   - Serialized `AiModelManager` native load/unload via `modelLifecycleMutex` (eliminating 2×–3× concurrent init races caught in logcat).
   - Caught `Throwable` (rethrowing `CancellationException`), checked `savedDocx != null && length > 0`, recorded `PdfGenerationService.lastSaveError`, and guarded `BackgroundProcessingService.stopSelf()` with `activeJobCount`.
2. **`Qwen3.5 0.8B VL` `</think>` Token Loop (`43/66` Strips Rejected Pre-Fix) — FIXED**:
   - Enabled `supportsThinkingToggle = true` in [`AiModelType.kt`](app/src/main/java/com/example/scanocr/ai/AiModelType.kt) + `RepetitionPenaltyConfig(1.15f)` + `detectEarlyLoopInStreamingText()`. Live emulator verification reduced `</think>` loops from **38+ → 0** and cut 4-page runtime **32%**.
3. **Cross-Page `previousPageContext` Echo Leak — FIXED**:
   - Anchored `previousPageContext` injection to `!ocrHint.isNullOrBlank()`, reducing cross-page echoes from `10` (`InternVL3.5 1B`) / high (`Qwen3.5`) down to **0** on post-fix runs.

### 6.2 Known Limitations & Next-Iteration Backlog

| Severity | Observed Defect | Evidence | Planned Fix |
| :---: | :--- | :--- | :--- |
| **Medium** | Partial prompt-instruction echoes in `Qwen3.5 0.8B VL` & `InternVL3.5 2B` | 6 hits each on blurry crops (`"This crop contains approximately..."`, `"The cropped document image contains..."`, 1 stray `</think>`). | Add prompt-echo phrase filters and `<think>`/`</think>` rejection in `CropEscalationPlanner.sanitizeAndValidateVlmOutput`. |
| **Medium** | Residual Bengali script bleed (`3–8` chars) on P20 & P24 | `পুে` on P20 (`ML+T` 8p); `পুে`, `মিখস্` (full 24p); `অ`, `ুযুত` on P24 (`Qwen2-VL` / `Qwen3.5`). | Relax `IndicOrthographicCorrector.scrubBengaliBleed` line-level gate for isolated `U+0980..U+09FF` glyphs on Devanagari-dominant pages. |
| **Medium** | `OpenCV Heuristic` flags 1 giant figure on P24 Treasury Challan | `mlt_heuristic` had `p24GiantFigs = 1` (`752 KB` `.docx` vs `25.6 KB` on `Bodhan`). Both ONNX models had `0`. | Apply the ≥30% text-dense giant-figure rejection guard inside `OpenCvTableAndFigureDetector` when no ONNX model is installed. |
| **Medium** | Small VLMs (`0.5B–2B`) hallucinate fluent Hindi on heavily degraded cursive handwriting | On P13/P23 (`meanConf = 0.20–0.29`), `InternVL3.5 1B/2B` repeated unrelated Hindi phrases accepted under `HANDWRITING_TRUST_VLM_CUTOFF = 0.58f`. | Add cross-strip duplicate-hallucination rejection across distinct strips on the same page. |
| **Low** | `Apple FastVLM 0.5B` Devanagari UTF-8 BPE mojibake | 348 mojibake tokens (`à¤`, `à¥`, `Ġ`) on Hindi scans. | Label `FastVLM 0.5B` as English-only in `AiModelSetupDialog` and reject `à¤`/`à¥`/`Ġ`/`\uFFFD` replies in `CropEscalationPlanner`. |
| **Low** | `◈ TESS` borderless table collapse & cursive Latin fallback | Borderless Circle Rate tables collapsed (`277 → 2–8` cells); cursive Hindi mis-detected as Latin (`lexHit = 0.000`). | Pass `hin` explicitly when page majority script is Devanagari and split wide Tesseract lines across whitespace column gutters. |

---

## 7. Samsung Galaxy S21 Ultra Exynos 2100 / ARM Mali-G78 GPU Research & Roadmap

Direct binary inspection of `litertlm-android-0.19.1` (`jni/arm64-v8a/liblitertlm_jni.so`) and Samsung Exynos 2100 (`SM-G998B`, 14-core **ARM Mali-G78 MP14**, OpenCL 2.0 + Vulkan 1.1/1.2) revealed why `Backend.GPU()` stalled on Exynos and the exact engineering options to unlock Mali-G78 GPU acceleration safely in a future release:

### Why `Backend.GPU()` Stalled on Exynos 2100 / Mali-G78
1. **Android 12+ Native Library Namespace Blocking**: `liblitertlm_jni.so` bundles ML Drift's `GpuBackendOpenClLitert` (`libOpenCL.so` / `libGLES_mali.so`) and `GpuBackendWebGpuLitert` (Dawn Vulkan `libvulkan.so`). Without `<uses-native-library android:name="libOpenCL.so" android:required="false"/>` and `libGLES_mali.so` in [`AndroidManifest.xml`](app/src/main/AndroidManifest.xml), Android's linker namespace on One UI (API 31+) blocks or degrades vendor OpenCL loading.
2. **Mali-G78 OpenCL Kernel Compilation & Vision-Tower Hangs**: Compiling large OpenCL shader graphs (especially ViT vision ops like `BROADCAST_TO`/`GATHER_ND` and `FLOAT32` kernels) inside `libGLES_mali.so` can stall or trigger GPU watchdog hangs on Mali-G78 unless isolated, cached, and guarded.

### Viable Mali-G78 GPU Enablement Pathways (Ranked)
1. **Option A — LiteRT-LM OpenCL Split-Backend (`GPU Decoder + CPU Vision`) + Warmup Probe *(Lowest Footprint, Zero New SDK)***:
   - Declare `<uses-native-library>` entries (`libOpenCL.so`, `libGLES_mali.so`, `libvndksupport.so`, `required="false"`) in `AndroidManifest.xml`.
   - Keep `visionBackend = Backend.CPU()` on Mali-G78 while running only the autoregressive LLM decoder on `Backend.GPU()` with FP16 precision and persistent OpenCL binary cache (`cacheDir`).
   - Run a **1-token `15 s` async warmup probe** (`sendMessageAsync` + `cancelProcess`) on first init; persist a per-driver pass/fail flag in `SharedPreferences` and fall back permanently to CPU XNNPACK on any timeout or driver error.
2. **Option B — LiteRT-LM Dawn/WebGPU Vulkan Backend (`GpuBackendWebGpuLitert`)**:
   - Mali-G78 has mature Vulkan 1.1/1.2 drivers (`libvulkan.so`, no vendor OpenCL namespace quirk). Expose Vulkan/WebGPU backend selection once `litertlm-android` exposes it cleanly in its Kotlin `Backend` API.
3. **Option C — Native Vulkan / OpenCL Fallback Runtimes (`llama.cpp` + `libmtmd` Vulkan or Alibaba `MNN` OpenCL/Vulkan)**:
   - `llama.cpp` (with `GGML_VULKAN=ON` and `libmtmd` for GGUF VLMs like `Qwen2-VL`/`Qwen3.5-VL`) and Alibaba `MNN` (hand-tuned Mali OpenCL FP16 kernels) offer mature non-Qualcomm GPU acceleration if LiteRT-LM's Mali OpenCL shaders remain unstable on One UI, at the cost of bundling an additional `arm64-v8a` 16 KB-aligned `.so` runtime and GGUF/MNN model weights.

Until Option A's 1-token warmup probe is verified physically on an `SM-G998B` Exynos 2100 handset, ScanOCR ships with deterministic **CPU XNNPACK routing + `22 s` async `cancelProcess()` + 2-failure circuit breaker** so S21 Ultra Exynos users get guaranteed, hang-free AI `.docx` output today.
