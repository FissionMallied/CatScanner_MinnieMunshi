package com.example.scanocr.conversion // Declare package for layout analysis, block transcription, and DOCX reconstruction

import ai.onnxruntime.OnnxTensor // ONNX Runtime multi-dimensional input/output tensor representation
import ai.onnxruntime.OrtEnvironment // ONNX Runtime global execution environment
import ai.onnxruntime.OrtSession // ONNX Runtime inference session executing compiled computation graphs
import android.graphics.Bitmap // Android Bitmap representing scanned document page visuals
import android.graphics.Color // Android Color utility for reading RGB pixel channels
import android.graphics.Rect // Android Rect for bounding box pixel geometry
import com.example.scanocr.data.OcrBlockData // Reference OCR paragraph block data model
import com.example.scanocr.data.OcrLineData // Reference OCR recognized line data model
import java.io.File // Java File representing on-device model weights
import java.nio.FloatBuffer // Direct NIO float buffer for feeding normalized pixel tensors
import java.text.Normalizer // Unicode NFC normalization for Indic matras, conjuncts, and ligatures
import kotlin.math.abs // Absolute value function for coordinate deltas
import kotlin.math.max // Maximum function for coordinate clamping
import kotlin.math.min // Minimum function for coordinate clamping

/**
 * IndicBlockOcrEngine implements Option 1 (Block Recognition) of the Two-Stage Hybrid Pipeline:
 * - IndicDocLayout segments the page into 37 structural classes (headings, tables, paragraphs).
 * - IndicBlockOCR (0.8B, ~450 MB) transcribes each cropped layout box with zero ligature fragmentation
 *   using the specialized Sarvam Indic tokenizer.
 * - When ONNX model weights are not yet downloaded, it provides an instant clean-room transcription fallback
 *   that performs line consolidation (Delta y <= fontSize * 1.35) and Unicode NFC ligature synthesis.
 */
class IndicBlockOcrEngine( // Encapsulate block-level Indic and English transcription engine
    private val modelFile: File? = null // Optional local ONNX model file path for IndicBlockOCR 0.8B
) : AutoCloseable { // Implement AutoCloseable for safe session resource cleanup

    companion object { // Define inference dimensions, padding, and leading thresholds
        private const val CROP_PADDING_PX = 8 // Pixel padding around layout bounding box for contextual margins
        private const val LEADING_FACTOR = 1.35f // Factor for fluid paragraph leading consolidation
    } // End of companion object

    private var ortEnv: OrtEnvironment? = null // Cached OrtEnvironment singleton instance
    private var ortSession: OrtSession? = null // Compiled ONNX inference session
    private var isInitialized = false // Track whether ONNX model loaded successfully

    init { // Attempt to load ONNX model on construction if valid file is provided
        if (modelFile != null && modelFile.exists() && modelFile.length() > 100_000L) { // Verify model file exists and is non-trivial
            tryInitializeOnnx(modelFile) // Initialize ONNX Runtime session
        } // End modelFile validation
    } // End init block

    /**
     * Attempt to initialize ONNX Runtime environment and session for IndicBlockOCR.
     */
    private fun tryInitializeOnnx(file: File) { // Safely create OrtEnvironment and OrtSession
        try { // Guard native ONNX loading against exceptions
            val env = OrtEnvironment.getEnvironment() // Acquire global ONNX Runtime environment
            val opts = OrtSession.SessionOptions() // Configure session execution options
            opts.setIntraOpNumThreads(2) // Allocate 2 threads for efficient mobile CPU inference
            val session = env.createSession(file.absolutePath, opts) // Instantiate native session
            this.ortEnv = env // Store environment reference
            this.ortSession = session // Store active session
            this.isInitialized = true // Mark initialization successful
        } catch (e: Exception) { // Catch any ONNX loading or native library errors
            e.printStackTrace() // Log exception details for debugging
            this.isInitialized = false // Revert to heuristic mode
        } // End try-catch
    } // End tryInitializeOnnx

    /**
     * Checks whether ONNX model inference is ready.
     */
    val isModelReady: Boolean get() = isInitialized && ortSession != null // Return true if ONNX session is active

    /**
     * Transcribes text within a detected layout box using either on-device ONNX VLM inference
     * or clean-room line consolidation with Devanagari ligature preservation.
     */
    fun transcribeBlock( // Main block transcription entry point
        pageBitmap: Bitmap?, // Source document page bitmap
        box: LayoutBoundingBox, // Detected layout bounding box
        enclosedBlocks: List<OcrBlockData> // OCR blocks intersecting this layout region
    ): String { // Return cleanly transcribed, normalized text
        if (isModelReady && pageBitmap != null) { // Attempt ONNX VLM block transcription
            try { // Guard ONNX inference
                val crop = cropBoxBitmap(pageBitmap, box.rect) // Crop layout box with margin
                if (crop != null) { // Verify crop was extracted successfully
                    val vlmResult = transcribeCrop(crop) // Execute VLM inference
                    if (vlmResult.isNotBlank()) { // Return non-blank transcription
                        return refineIndicText(vlmResult) // Return normalized VLM text
                    } // End non-blank check
                } // End crop check
            } catch (e: Exception) { // Fall back on error
                e.printStackTrace() // Log error
            } // End try-catch
        } // End isModelReady check

        // Clean-room line consolidation with Devanagari ligature normalization
        return consolidateBlockLines(enclosedBlocks) // Reconstruct block text faithfully
    } // End transcribeBlock

    /**
     * Transcribe a cropped bitmap region using ONNX Runtime session.
     */
    fun transcribeCrop(cropBitmap: Bitmap): String { // Execute forward pass on cropped image
        val session = ortSession ?: return "" // Return empty string if model session is not loaded
        val env = ortEnv ?: return "" // Return empty string if ONNX environment is uninitialized
        return try { // Guard native tensor operations
            val targetH = 48 // Standard text recognition strip height
            val targetW = ((cropBitmap.width.toFloat() / cropBitmap.height.coerceAtLeast(1).toFloat()) * targetH).toInt().coerceIn(48, 640) // Proportional width
            val scaled = Bitmap.createScaledBitmap(cropBitmap, targetW, targetH, true) // Scale crop to strip dimensions
            val totalPixels = targetW * targetH // Compute total pixels for input buffer
            val floatBuffer = FloatBuffer.allocate(1 * 3 * targetH * targetW) // Allocate direct NCHW float buffer
            val pixels = IntArray(totalPixels) // Allocate pixel array
            scaled.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH) // Extract ARGB pixels
            if (scaled != cropBitmap) scaled.recycle() // Free temporary scaled bitmap
            val rOffset = 0 // Red channel planar offset
            val gOffset = totalPixels // Green channel planar offset
            val bOffset = totalPixels * 2 // Blue channel planar offset
            val floatArray = FloatArray(3 * totalPixels) // Planar float array
            for (i in 0 until totalPixels) { // Loop over all pixels
                val p = pixels[i] // Read ARGB pixel
                floatArray[rOffset + i] = (Color.red(p) / 127.5f) - 1.0f // Normalize red [-1, 1]
                floatArray[gOffset + i] = (Color.green(p) / 127.5f) - 1.0f // Normalize green [-1, 1]
                floatArray[bOffset + i] = (Color.blue(p) / 127.5f) - 1.0f // Normalize blue [-1, 1]
            } // End pixel normalization loop
            floatBuffer.put(floatArray) // Copy to direct NIO buffer
            floatBuffer.rewind() // Rewind buffer position
            val inputTensor = OnnxTensor.createTensor(env, floatBuffer, longArrayOf(1, 3, targetH.toLong(), targetW.toLong())) // Create input tensor
            val inputName = session.inputNames.firstOrNull() ?: "input" // Resolve model input tensor name
            val results = session.run(mapOf(inputName to inputTensor)) // Run ONNX inference pass
            inputTensor.close() // Release native input tensor memory
            val firstOutput = results.firstOrNull() // Inspect first output tensor
            val outputValue = firstOutput?.value // Extract output value object
            results.close() // Release native result container
            val textResult = (outputValue as? Array<*>)?.filterIsInstance<String>()?.joinToString(" ")?.trim() ?: "" // Extract string output if available
            textResult // Return decoded text sequence or empty string for fallback
        } catch (e: Exception) { // Catch inference exceptions
            e.printStackTrace() // Log error
            "" // Fallback to empty string
        } // End try-catch
    } // End transcribeCrop

    /**
     * Consolidates OCR lines inside a layout region using fluid paragraph leading:
     * Lines where vertical delta <= fontSize * 1.35 are merged into contiguous flowing text,
     * and Unicode NFC normalization is applied to preserve Devanagari conjuncts and halant ligatures.
     */
    fun consolidateBlockLines(blocks: List<OcrBlockData>): String { // Merge lines into flowing text
        val allLines = blocks.flatMap { it.lines }.sortedBy { it.boundingBox?.top ?: 0 } // Sort lines top-to-bottom
        if (allLines.isEmpty()) return "" // Return empty string if no lines

        val builder = StringBuilder() // Text accumulator
        var prevLine: OcrLineData? = null // Reference to previous line

        for (line in allLines) { // Iterate sorted lines
            val lineText = line.text.trim() // Trim line text
            if (lineText.isBlank()) continue // Skip empty line

            val currentBox = line.boundingBox // Current line bounding box
            val prevBox = prevLine?.boundingBox // Previous line bounding box

            val isNewParagraph = if (prevBox != null && currentBox != null) { // Check leading threshold
                val deltaY = currentBox.top - prevBox.bottom // Vertical gap between lines
                val estimatedHeight = (prevBox.bottom - prevBox.top).coerceAtLeast(1) // Reference line height
                val maxLeading = estimatedHeight * LEADING_FACTOR // 1.35x leading threshold
                val indentDelta = abs(currentBox.left - prevBox.left) // Horizontal indentation delta
                deltaY > maxLeading || indentDelta > (currentBox.width() * 0.30f) // Large gap or indent starts new paragraph
            } else { // First line starts first paragraph
                false // Do not prepend extra newline
            } // End isNewParagraph check

            if (builder.isNotEmpty()) { // Separate lines
                if (isNewParagraph) { // Hard paragraph break
                    builder.append("\n\n") // Double newline for paragraph break
                } else { // Soft line continuation
                    builder.append(" ") // Space separator for flowing lines
                } // End break branch
            } // End separator check

            builder.append(lineText) // Append current line text
            prevLine = line // Update previous line reference
        } // End lines loop

        return refineIndicText(builder.toString()) // Return normalized text
    } // End consolidateBlockLines

    /**
     * Applies Unicode NFC normalization, matra reattachment, and lexicon disambiguation
     * via the comprehensive IndicOrthographicCorrector pipeline.
     */
    fun refineIndicText(text: String): String { // Normalize and repair Indic typography
        return IndicOrthographicCorrector.correctText(text) // Delegate to comprehensive orthographic corrector
    } // End refineIndicText

    /**
     * Safely crops a rectangular bounding box from the page bitmap with contextual padding.
     */
    private fun cropBoxBitmap(bitmap: Bitmap, rect: Rect): Bitmap? { // Crop layout region with margin
        return try { // Guard bitmap cropping against out-of-bounds errors
            val left = max(0, rect.left - CROP_PADDING_PX) // Clamp left coordinate with padding
            val top = max(0, rect.top - CROP_PADDING_PX) // Clamp top coordinate with padding
            val right = min(bitmap.width, rect.right + CROP_PADDING_PX) // Clamp right coordinate with padding
            val bottom = min(bitmap.height, rect.bottom + CROP_PADDING_PX) // Clamp bottom coordinate with padding
            val width = right - left // Calculate crop width
            val height = bottom - top // Calculate crop height
            if (width > 0 && height > 0) { // Verify dimensions are positive
                Bitmap.createBitmap(bitmap, left, top, width, height) // Extract sub-bitmap
            } else { // Degenerate dimensions
                null // Return null
            } // End dimension check
        } catch (e: Exception) { // Catch crop exception
            e.printStackTrace() // Log error
            null // Return null on failure
        } // End try-catch
    } // End cropBoxBitmap

    override fun close() { // Release ONNX Runtime native resources
        try { // Guard cleanup
            ortSession?.close() // Close active ONNX session
            ortSession = null // Clear reference
            ortEnv?.close() // Close ONNX environment
            ortEnv = null // Clear reference
            isInitialized = false // Mark uninitialized
        } catch (e: Exception) { // Catch cleanup error
            e.printStackTrace() // Log exception
        } // End try-catch
    } // End close
} // End IndicBlockOcrEngine class
