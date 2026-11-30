# ScanOCR Architecture & Technical Specification 📐

This document outlines the detailed system architecture, component contracts, data pipelines, and technical design decisions powering the **ScanOCR** Android application.

---

## 🏛️ System Component Architecture

```mermaid
graph TB
    subgraph UI_Layer ["Jetpack Compose UI (Material 3)"]
        ScanScreen[ScanScreen.kt<br/>CameraX Viewfinder + Live HUD]
        ReviewScreen[ScannedPagesReviewScreen.kt<br/>Interactive Quad Crop & Filters]
        ViewerScreen[FormatAccurateDocumentViewerScreen.kt<br/>Multi-Format Preview & Search]
        GalleryScreen[GalleryScreen.kt<br/>Document Storage & Export]
        ModelDialog[AiModelSetupDialog.kt<br/>Compact <2 GB VLM Model Hub]
    end

    subgraph State_Coordination ["ViewModel & Coordination Layer"]
        CameraVM[CameraViewModel.kt<br/>StateFlow & Coroutine Dispatchers]
        BackgroundMgr[BackgroundProcessingManager.kt<br/>Non-blocking Coroutine Pipeline]
    end

    subgraph Core_Engines ["Core Native & ML Engines"]
        CV[ImageProcessor.kt<br/>OpenCV 4.12.0 C++ SIMD]
        MLKitOCR[OcrService.kt<br/>Google ML Kit Latin & Devanagari]
        VLM[AiInferenceService.kt<br/><2 GB VLMs via LiteRT-LM 0.19.1]
        MLTranslate[TranslationService.kt<br/>Google ML Kit Translate - Zero AI]
        LangDetect[LanguageDetector.kt<br/>Multi-Page Script & Language ID]
    end

    subgraph Document_Reconstruction ["Document Reconstruction Engines"]
        PDFGen[PdfGenerationService.kt<br/>iText7 Android Sandwich PDF]
        DOCXGen[PdfLayoutReconstructor.kt<br/>Editable-First OOXML + OpenCV Tables/Figures]
    end

    UI_Layer --> State_Coordination
    State_Coordination --> Core_Engines
    State_Coordination --> Document_Reconstruction
```

---

## 🔄 1. Live Camera & Edge Detection Pipeline

The camera subsystem captures high-resolution frames while maintaining a 60 FPS live preview.

```mermaid
sequenceDiagram
    autonumber
    participant UI as ScanScreen (Compose)
    participant CamX as CameraX (PreviewView)
    participant CV as ImageProcessor (OpenCV 4.12.0)
    participant VM as CameraViewModel

    CamX->>UI: Stream live preview frames
    CamX->>CV: Stream YUV_420_888 Y-plane buffer (luminance only)
    CV->>CV: Find document contours & geometric convex hull
    CV-->>UI: Return normalized DocumentQuadGeometry
    UI->>UI: Draw animated emerald bounding quad on HUD
    UI->>CamX: User triggers shutter capture
    CamX->>VM: Full-resolution capture Bitmap
    VM->>CV: detectDocumentCorners(rawBitmap)
    CV->>CV: warpPerspective(rawBitmap, detectedQuad)
    CV-->>VM: Rectified unskewed Bitmap
    VM-->>UI: Deliver ScannedPageData to Review Screen
```

### Key Technical Optimizations:
- **Zero-Bitmap Luminance Processing**: Real-time corner detection queries only the Y-channel (`ImageProxy.planes[0].buffer`) without decoding RGB pixels, eliminating Garbage Collection (GC) pressure.
- **Debounced Corner Tracking**: Quad updates are smoothed across consecutive frames to prevent jitter during camera motion.
- **Perspective Matrix Inversion**: When the user drags corner pins in `PerspectiveCropDialog`, an inverse transform calculates the exact sub-pixel source crop.

---

## 🔬 2. Image Enhancement Filter Pipeline

ScanOCR provides 6 non-destructive filters implemented with native OpenCV and JVM fallbacks:

```mermaid
flowchart LR
    In[Rectified Bitmap] --> Presets{Enhancement Filter}
    Presets -->|ORIGINAL| F0[Passthrough unmodified colors]
    Presets -->|MAGIC_COLOR| F1[Convert to Lab -> CLAHE on L-channel -> BGR]
    Presets -->|ENHANCED| F2[Grayscale -> Precomputed S-curve LUT -> Dark Ink Crush]
    Presets -->|BLACK_AND_WHITE| F3[Gaussian Blur -> Adaptive Gaussian Thresholding]
    Presets -->|GRAYSCALE| F4[Monochrome -> CLAHE Equalization -> Laplacian Sharpen]
    Presets -->|COLOR| F5[Convert to HSV -> Saturation & Linear Contrast Boost]
```

### Precomputed S-Curve LUT:
The `ENHANCED` filter applies an optimized 256-entry lookup table:
$$\text{output} = \text{clamp}\left((\text{input} - 105.0) \times 1.85 + 128.0, 0, 255\right)$$
Dark ink pixels ($<100$) are crushed to rich black, while off-white paper gray ($\ge 174$) is pushed to pure white ($255$).

---

## 🧠 3. Structure-Preserving On-Device Hybrid Devanagari OCR Pipeline (Zero Cloud)

ScanOCR combines high-DPI shadow-flattened preprocessing, Google ML Kit native paragraph block OCR, and selective compact (<2 GB) on-device Vision-Language Model escalation for handwriting and severely degraded crops (patched in-place so paragraph & table geometry never fragments into text boxes):

```mermaid
flowchart TD
    Capture[High-DPI Scan / PDF ~2800px] --> Prep[OpenCV Lab Shadow Flattening + Mild CLAHE]
    Prep --> Stage1[Stage 1: Google ML Kit<br/>Latin & Devanagari + Native Paragraph Blocks + Confidence]

    Stage1 --> Gate{Low Confidence / Malformed Akshara /<br/>Handwriting & <2 GB VLM Loaded?}
    Gate -->|Yes| Strips[CropEscalationPlanner<br/>Group 1-5 Adjacent Weak Lines into Strips]
    Strips --> VLM[Stage 2: <2 GB VLM via LiteRT-LM 0.19.1<br/>Qwen2-VL 2B / InternVL3.5 2B-1B / FastVLM 0.5B]
    VLM --> Validate[Hallucination, <think>/<thought> & Refusal Guard]
    Gate -->|No| FastPath[Original ML Kit Blocks Preserved]

    Validate --> Patch[In-Place Block Patching<br/>Zero Text-Box Fragmentation]
    FastPath --> Corrector
    Patch --> Corrector[Confidence-Gated IndicOrthographicCorrector<br/>+ Expanded Hindi & Marathi Lexicon]
    Corrector --> FinalOCR[Final Structured Document Model + Trace]
```

### Key Hybrid Pipeline Components:
1. **High-DPI PDF Rasterization (`PdfRenderSizer`)**: Scales phone-scanned small-point PDFs (e.g. `288×432 pt`) up to ~2800 px long side (OOM-capped) so thin Devanagari matras and tiny photocopy text remain crisp.
2. **OpenCV Illumination Flattening (`ImageProcessor.prepareForOcr`)**: Estimates smooth background illumination via 1/4-scale morphological closing + Gaussian blur, divides Lab lightness to erase diagonal camera shadows, and applies gentle CLAHE (`1.6`).
3. **Google ML Kit Native Block OCR (`OcrService`)**: Runs parallel Latin & Devanagari recognizers with real per-line confidence extraction while keeping ML Kit's clean paragraph blocks, alignment, justification, headings, and calibrated typography intact.
4. **Compact (<2 GB) LiteRT-LM Vision Escalation (`AiInferenceService`)**: Escalates ONLY low-confidence, malformed-Devanagari, or handwritten line strips (1–5 lines per strip) to ungated **<2 GB** `.litertlm` models (`Qwen2-VL 2B`, `InternVL3.5 2B / 1B`, `Apple FastVLM 0.5B`) and patches upgraded text **in-place** inside ML Kit's original blocks.
5. **Confidence-Gated Post-Correction (`IndicOrthographicCorrector` + `HindiLexicon`)**: Normalizes Unicode NFC, repairs detached matras/halants and photocopy `'T'→'ा'` artifacts, and applies Hindi + Marathi lexicon disambiguation without overwriting high-confidence recognitions.

---

## 🌐 4. Decoupled Machine Translation Architecture (100% ML Kit — Zero AI)

To guarantee maximum privacy, reliability, and security:
- **Zero AI Leakage & Zero Cloud OCR**: On-device Vision-Language Models are strictly restricted to offline OCR transcription on weak/handwritten crops. They **never** perform translation or call cloud APIs.
- **Google ML Kit Translation Engine**: All translation operations use `com.google.mlkit:translate` and `com.google.mlkit:language-id`, with multi-page language voting (`TranslationTextChunker`), sentence-aware chunking (`<= 360` chars on `।`, `॥`, `.`, `?`, `!`, `;`), and non-destructive run-aware DOCX translation (`DocxRunTranslator`) preserving drawings, breaks, tabs, nested tables, headers, footers, and styles.
- **Model Isolation**: Language translation models (e.g., Hindi <-> English) are downloaded and stored independently in ML Kit's verified sandbox.

---

## 📄 5. Multi-Format Document Reconstruction

ScanOCR reconstructs physical paper scans into two distinct digital formats:

### Searchable Sandwich PDF (iText7 Android)
- **Layer 1 (Visual Layer)**: High-resolution scanned and enhanced page image drawn at exact physical dimensions (e.g., A4 at 72 points/inch).
- **Layer 2 (Invisible Text Layer)**: OCR text rendered directly over the corresponding image words using transparent text render mode (`PdfCanvas.setTextRenderingMode(3)`).
- **Result**: The PDF looks like an authentic scan but allows seamless text selection, copy-pasting, and global text search in any PDF viewer.

### Format-Accurate Editable-First DOCX (Apache POI OOXML + OpenCV)
- **Editable-First Layout**: Omits giant full-page scan photos by default (`embedFullPageImage = false`) and embeds only cropped interior non-text figures/maps/diagrams (`OpenCvTableAndFigureDetector.detectNonTextFigureRegions`) inline at their real Y position.
- **OpenCV Ruled Tables & X-Column Alignment**: Detects physical ruled grids via OpenCV morphology (`detectRuledTables`) and aligns borderless tables by horizontal X-projection intervals (`DocxLayoutGeometry`), preserving empty cells and writing fixed `<w:tblLayout w:type="fixed"/>` + `<w:tblGrid>` / `<w:tcW>` widths.
- **Native Complex-Script Devanagari Typography**: `OoxmlStyleHelper` writes valid single font names (`w:rFonts w:cs="Nirmala UI"`), matching `w:szCs` / `w:bCs`, and `w:lang w:bidi="hi-IN"` / `"mr-IN"`.
- **Right Tab Stops & Multi-Column XY-Cut**: Emits native `<w:tabs><w:tab w:val="right"/></w:tabs>` for split rows and reads multi-column bands left-column top-to-bottom before right-column.
- **Aalto XML Integration**: Replaces standard JVM XML parsers with high-performance Android-compatible non-blocking XML processing.

---

## 🛡️ 6. Android 15+ 16 KB Page Size Compatibility

Modern 64-bit Android devices utilize 16 KB virtual memory pages to increase memory throughput and reduce launch latency.

### The 16 KB Alignment Requirement:
For any native `.so` library to load under a 16 KB kernel without memory faults:
1. Every `PT_LOAD` segment in the ELF header must satisfy:
   $$\text{p\_vaddr} \pmod{16384} == \text{p\_offset} \pmod{16384}$$
2. The segment alignment attribute must be `align 2**14` ($16,384$ bytes) or higher.

### Implemented Dependencies & Verified Status:
| Library Name | Version | ELF Segment Alignment | Verification Tool |
| :--- | :--- | :--- | :--- |
| `androidx.camera:camera-*` | `1.4.1` | `2**14` (16 KB) | `llvm-objdump -p` |
| `org.opencv:opencv` | `4.12.0` | `2**14` (16 KB) | `llvm-objdump -p` |
| `com.microsoft.onnxruntime` | `1.22.0` | `2**14` (16 KB) | `llvm-objdump -p` |
| `com.google.ai.edge.litertlm:litertlm-android` | `0.19.1` | `2**14` (16 KB) | `llvm-objdump -p` |
| `com.google.mediapipe:tasks-genai` | `0.10.35` | `2**14` (16 KB) | `llvm-objdump -p` |
| `com.google.mlkit:text-recognition` | `16.0.1` | `2**14` (16 KB) | `llvm-objdump -p` |
| `com.google.mlkit:translate` | `17.0.3` | `2**14` (16 KB) | `llvm-objdump -p` |
