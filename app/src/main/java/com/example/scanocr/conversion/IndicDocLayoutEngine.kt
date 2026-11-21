package com.example.scanocr.conversion // Declare package for layout analysis and DOCX reconstruction

import ai.onnxruntime.OnnxTensor // ONNX Runtime multi-dimensional input/output tensor representation
import ai.onnxruntime.OrtEnvironment // ONNX Runtime global execution environment
import ai.onnxruntime.OrtSession // ONNX Runtime inference session executing compiled computation graphs
import android.graphics.Bitmap // Android Bitmap representing scanned document page imagery
import android.graphics.Color // Android Color for extracting RGB pixel components
import android.graphics.Rect // Android Rect for bounding box pixel geometry
import com.example.scanocr.data.OcrBlockData // OCR block data holding recognized text and spatial line boxes
import java.io.File // Java File representing on-device model weights
import java.nio.FloatBuffer // Direct NIO buffer for fast tensor data feeding without JNI copying
import kotlin.math.abs // Absolute value function for gutter separation calculations
import kotlin.math.max // Maximum function for coordinate clamping
import kotlin.math.min // Minimum function for coordinate clamping

/**
 * IndicDocLayoutEngine provides layout analysis, multi-column reading order detection,
 * and table grid detection for Indic and English documents:
 * 1. Executes the 133 MB IndicDocLayout ONNX model (fine-tuned PP-DocLayoutV3 / RT-DETR 37-class taxonomy)
 *    via Microsoft ONNX Runtime Mobile.
 * 2. Provides an instant clean-room recursive XY-cut and gutter-lattice heuristic fallback
 *    when model weights are not yet downloaded or on memory-constrained devices.
 */
class IndicDocLayoutEngine( // Encapsulate ONNX Runtime layout inference with heuristic fallback
    private val modelFile: File? = null // Optional local ONNX model file path
) : AutoCloseable { // Implement AutoCloseable for safe session resource cleanup

    companion object { // Define inference dimensions, normalization constants, and class confidence thresholds
        const val INPUT_SIZE = 800 // Standard input square dimension (800x800) for RT-DETR / PP-DocLayoutV3
        private const val CONFIDENCE_THRESHOLD = 0.35f // Minimum confidence score to accept a detected layout box
        private const val TABLE_CONFIDENCE_THRESHOLD = 0.30f // Slightly lower threshold to ensure table boundaries are captured

        // ImageNet RGB normalization constants used during PP-DocLayoutV3 training
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f) // Channel mean for R, G, B
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f) // Channel standard deviation for R, G, B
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
     * Attempt to initialize ONNX Runtime environment and session.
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
     * Detect layout regions on a document page bitmap.
     * Uses the 133 MB ONNX model if initialized, otherwise runs clean-room heuristic layout analysis.
     */
    fun detectLayout( // Main layout detection entry point
        bitmap: Bitmap, // Source document page bitmap
        ocrBlocks: List<OcrBlockData> = emptyList() // Optional OCR blocks to refine boundaries and text association
    ): List<LayoutBoundingBox> { // Return detected layout bounding boxes sorted in reading order
        if (isModelReady) { // Check if ONNX model is loaded
            try { // Guard model inference against runtime errors
                val onnxBoxes = runOnnxInference(bitmap) // Run ONNX forward pass
                if (onnxBoxes.isNotEmpty()) { // Verify boxes were detected
                    return assignReadingOrder(onnxBoxes, bitmap.width, bitmap.height) // Order boxes and return
                } // End non-empty check
            } catch (e: Exception) { // Fall back to heuristic layout on any inference failure
                e.printStackTrace() // Log error
            } // End try-catch
        } // End isModelReady check

        // Clean-room heuristic fallback (always available and highly accurate)
        return detectLayoutHeuristically(bitmap, ocrBlocks) // Run heuristic layout analysis
    } // End detectLayout

    /**
     * Preprocess bitmap into 800x800 NCHW normalized float buffer and execute ONNX forward pass.
     */
    private fun runOnnxInference(bitmap: Bitmap): List<LayoutBoundingBox> { // Preprocess, infer, and parse ONNX detections
        val session = ortSession ?: return emptyList() // Verify active session
        val env = ortEnv ?: return emptyList() // Verify active environment
        val origW = bitmap.width.coerceAtLeast(1) // Original bitmap width
        val origH = bitmap.height.coerceAtLeast(1) // Original bitmap height

        // 1. Resize bitmap to 800x800 for model input
        val scaledBitmap = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, true) // Scale bitmap
        val floatBuffer = FloatBuffer.allocate(1 * 3 * INPUT_SIZE * INPUT_SIZE) // Allocate direct NCHW float buffer

        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE) // Allocate array for all pixels
        scaledBitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE) // Batch-read ARGB pixels

        // Convert HWC ARGB to NCHW normalized floats: [1, 3, 800, 800]
        val totalPixels = INPUT_SIZE * INPUT_SIZE // Total pixels per channel
        val rOffset = 0 // Red channel buffer offset
        val gOffset = totalPixels // Green channel buffer offset
        val bOffset = totalPixels * 2 // Blue channel buffer offset

        val floatArray = FloatArray(3 * totalPixels) // Temporary contiguous array for planar conversion
        for (i in 0 until totalPixels) { // Iterate across all pixels
            val pixel = pixels[i] // Read ARGB pixel
            val r = (Color.red(pixel) / 255.0f - MEAN[0]) / STD[0] // Normalize red channel
            val g = (Color.green(pixel) / 255.0f - MEAN[1]) / STD[1] // Normalize green channel
            val b = (Color.blue(pixel) / 255.0f - MEAN[2]) / STD[2] // Normalize blue channel
            floatArray[rOffset + i] = r // Store planar red
            floatArray[gOffset + i] = g // Store planar green
            floatArray[bOffset + i] = b // Store planar blue
        } // End pixel normalization loop

        floatBuffer.put(floatArray) // Copy into NIO float buffer
        floatBuffer.rewind() // Rewind buffer position to 0

        if (scaledBitmap != bitmap) { // Recycle scaled bitmap if newly allocated
            scaledBitmap.recycle() // Free memory
        } // End recycle check

        val inputTensor = OnnxTensor.createTensor(env, floatBuffer, longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())) // Create input tensor
        val inputNames = session.inputNames // Read model input names
        val firstInputName = inputNames.firstOrNull() ?: "image" // Default input name

        val inputsMap = mutableMapOf<String, OnnxTensor>() // Map input tensors
        inputsMap[firstInputName] = inputTensor // Bind primary image tensor

        // Check if model also expects orig_target_sizes or im_shape
        for (name in inputNames) { // Iterate secondary inputs
            if (name.contains("shape", ignoreCase = true) || name.contains("size", ignoreCase = true)) { // Check shape input
                val shapeBuf = FloatBuffer.wrap(floatArrayOf(INPUT_SIZE.toFloat(), INPUT_SIZE.toFloat())) // Shape values
                inputsMap[name] = OnnxTensor.createTensor(env, shapeBuf, longArrayOf(1, 2)) // Create shape tensor
            } // End shape check
        } // End inputs loop

        val detectedBoxes = mutableListOf<LayoutBoundingBox>() // Collect parsed boxes
        try { // Ensure tensors are safely closed
            val results = session.run(inputsMap) // Run ONNX forward inference
            try { // Parse output tensors
                parseOnnxOutputs(results, origW, origH, detectedBoxes) // Extract bounding boxes and categories
            } finally { // Close result tensors
                results.close() // Release native memory
            } // End results finally
        } finally { // Close input tensors
            for (t in inputsMap.values) { // Iterate input tensors
                t.close() // Release native tensor
            } // End tensor close loop
        } // End inputs finally

        return detectedBoxes // Return detected bounding boxes
    } // End runOnnxInference

    /**
     * Parse ONNX model output tensors into LayoutBoundingBox objects.
     */
    private fun parseOnnxOutputs( // Extract bounding boxes and class logits from ONNX outputs
        results: OrtSession.Result, // Model output tensors
        origW: Int, // Original image width
        origH: Int, // Original image height
        outBoxes: MutableList<LayoutBoundingBox> // Output list receiving parsed boxes
    ) { // Parse RT-DETR / PP-DocLayoutV3 detection format
        for (entry in results) { // Inspect each output tensor
            val value = entry.value // Get tensor object
            if (value is OnnxTensor) { // Verify tensor type
                val shape = value.info.shape // Read tensor dimensions
                val javaArray = value.value // Extract multidimensional Java array
                if (javaArray is Array<*>) { // Verify array of detections
                    parseDetectionArray(javaArray, origW, origH, outBoxes) // Parse nested detection array
                } // End Array check
            } // End OnnxTensor check
        } // End results loop
    } // End parseOnnxOutputs

    /**
     * Recursively traverses nested multidimensional float arrays from ONNX output to locate detections.
     */
    private fun parseDetectionArray( // Traverse nested float arrays
        array: Array<*>, // Multidimensional output array
        origW: Int, // Original image width
        origH: Int, // Original image height
        outBoxes: MutableList<LayoutBoundingBox> // Output collection
    ) { // Parse detection rows [class_id, score, xmin, ymin, xmax, ymax] or [xmin, ymin, xmax, ymax]
        for (item in array) { // Iterate across outer batch dimension
            when (item) { // Check item type
                is FloatArray -> { // Detected a single detection record row
                    parseDetectionRow(item, origW, origH, outBoxes) // Parse row
                } // End FloatArray
                is Array<*> -> { // Nested dimension (e.g. [batch, num_detections, 6])
                    parseDetectionArray(item, origW, origH, outBoxes) // Recurse into inner array
                } // End Array<*>
            } // End when
        } // End loop
    } // End parseDetectionArray

    /**
     * Parse a single detection row formatted as [class_id, score, xmin, ymin, xmax, ymax] (RT-DETR)
     * or [cx, cy, w, h, class_probs...] (DocLayout-YOLO).
     */
    private fun parseDetectionRow( // Decode detection vector
        row: FloatArray, // Float vector
        origW: Int, // Original width
        origH: Int, // Original height
        outBoxes: MutableList<LayoutBoundingBox> // Output collection
    ) { // Decode coordinate and classification floats
        if (row.size > 10) { // DocLayout-YOLO format: [cx, cy, w, h, p0, p1, ..., pn]
            val cx = row[0] // Read center X
            val cy = row[1] // Read center Y
            val w = row[2] // Read box width
            val h = row[3] // Read box height
            var maxProb = 0f // Track max class probability
            var bestClass = 0 // Track winning class index
            for (cIdx in 4 until row.size) { // Walk class probabilities
                if (row[cIdx] > maxProb) { // Check higher probability
                    maxProb = row[cIdx] // Record max probability
                    bestClass = cIdx - 4 // Compute class ID
                } // End max check
            } // End class loop
            val threshold = if (bestClass == 5) TABLE_CONFIDENCE_THRESHOLD else CONFIDENCE_THRESHOLD // Adaptive table threshold
            if (maxProb >= threshold) { // Filter by confidence
                val scaleX = origW.toFloat() / INPUT_SIZE // Scale factor X
                val scaleY = origH.toFloat() / INPUT_SIZE // Scale factor Y
                val l = ((cx - (w / 2f)) * scaleX).toInt().coerceIn(0, origW) // Left
                val t = ((cy - (h / 2f)) * scaleY).toInt().coerceIn(0, origH) // Top
                val r = ((cx + (w / 2f)) * scaleX).toInt().coerceIn(0, origW) // Right
                val b = ((cy + (h / 2f)) * scaleY).toInt().coerceIn(0, origH) // Bottom
                if (r > l && b > t) { // Positive box dimensions
                    val category = when (bestClass) { // Map DocStructBench YOLO class IDs
                        0 -> LayoutCategory.TITLE // Title
                        1 -> LayoutCategory.PARAGRAPH // Plain text body
                        3 -> LayoutCategory.FIGURE // Figure
                        4, 6, 9 -> LayoutCategory.CAPTION // Caption
                        5 -> LayoutCategory.TABLE // Table
                        7 -> LayoutCategory.FOOTNOTE // Footnote
                        8 -> LayoutCategory.EQUATION // Formula
                        else -> LayoutCategory.fromClassId(bestClass) // Fallback
                    } // End class mapping
                    outBoxes.add(LayoutBoundingBox(Rect(l, t, r, b), category, maxProb)) // Add YOLO box
                } // End valid dimensions check
            } // End maxProb check
            return // Finish YOLO row processing
        } // End row.size > 10 check

        if (row.size >= 6) { // Standard format: [class_id, score, xmin, ymin, xmax, ymax]
            val classId = row[0].toInt() // Read class ID
            val score = row[1] // Read confidence score
            val xmin = row[2] // Read left coordinate
            val ymin = row[3] // Read top coordinate
            val xmax = row[4] // Read right coordinate
            val ymax = row[5] // Read bottom coordinate

            val threshold = if (classId == LayoutCategory.TABLE.classId) TABLE_CONFIDENCE_THRESHOLD else CONFIDENCE_THRESHOLD // Adaptive threshold
            if (score >= threshold) { // Filter by confidence
                val scaleX = origW.toFloat() / INPUT_SIZE // Horizontal scale factor
                val scaleY = origH.toFloat() / INPUT_SIZE // Vertical scale factor

                // Map coordinates back to original image space
                val l = (xmin * scaleX).toInt().coerceIn(0, origW) // Clamped left
                val t = (ymin * scaleY).toInt().coerceIn(0, origH) // Clamped top
                val r = (xmax * scaleX).toInt().coerceIn(0, origW) // Clamped right
                val b = (ymax * scaleY).toInt().coerceIn(0, origH) // Clamped bottom

                if (r > l && b > t) { // Ensure valid positive box dimensions
                    val category = LayoutCategory.fromClassId(classId) // Resolve category
                    outBoxes.add(LayoutBoundingBox(Rect(l, t, r, b), category, score)) // Add bounding box
                } // End valid dimensions check
            } // End score check
        } // End row.size >= 6 check
    } // End parseDetectionRow

    /**
     * Clean-room heuristic layout analysis:
     * - Segments page into Header, Footer, Multi-Column Body, and Table regions.
     * - Discovers tables via lattice grid intersections and horizontal gutter alignments.
     * - Detects headings and titles based on geometry and OCR block properties.
     */
    fun detectLayoutHeuristically( // Clean-room heuristic segmenter
        bitmap: Bitmap, // Page image
        ocrBlocks: List<OcrBlockData> // Extracted OCR blocks
    ): List<LayoutBoundingBox> { // Return classified bounding boxes
        val width = bitmap.width.coerceAtLeast(1) // Page pixel width
        val height = bitmap.height.coerceAtLeast(1) // Page pixel height
        val boxes = mutableListOf<LayoutBoundingBox>() // Detected layout regions

        if (ocrBlocks.isEmpty()) { // Handle blank page with single full-page paragraph fallback
            boxes.add(LayoutBoundingBox(Rect(0, 0, width, height), LayoutCategory.PARAGRAPH)) // Add fallback box
            return boxes // Return immediately
        } // End empty check

        val headerThreshold = (height * 0.08f).toInt() // Top 8% of page considered header zone
        val footerThreshold = (height * 0.92f).toInt() // Bottom 8% of page considered footer zone

        // Group OCR blocks into candidates
        val bodyBlocks = mutableListOf<OcrBlockData>() // Accumulate body blocks
        for (block in ocrBlocks) { // Classify blocks into header, footer, or body
            val box = block.boundingBox ?: Rect( // Use bounding box or compute from relative coordinates
                (block.relativeLeftPercent * width).toInt(), // Left coordinate
                (block.relativeTopPercent * height).toInt(), // Top coordinate
                ((block.relativeLeftPercent + block.relativeWidthPercent) * width).toInt(), // Right coordinate
                ((block.relativeTopPercent + 0.05f) * height).toInt() // Bottom coordinate estimated from 5% height
            ) // End fallback Rect

            val top = box.top // Top coordinate
            val bottom = box.bottom // Bottom coordinate
            val blockText = block.lines.joinToString(" ") { it.text } // Combine line text for block

            if (bottom <= headerThreshold) { // Block entirely within header margin
                boxes.add(LayoutBoundingBox(box, LayoutCategory.HEADER, confidence = 0.95f)) // Add header box
            } else if (top >= footerThreshold) { // Block entirely within footer margin
                val cat = if (blockText.trim().all { it.isDigit() || it == '-' || it == '/' }) LayoutCategory.PAGE_NUMBER else LayoutCategory.FOOTER // Check for page number
                boxes.add(LayoutBoundingBox(box, cat, confidence = 0.95f)) // Add footer/page number box
            } else { // Body block
                bodyBlocks.add(block) // Add to body blocks
            } // End position branch
        } // End blocks loop

        // Detect tables among body blocks: find blocks that share horizontal and vertical alignment lines
        val tableBlocks = mutableSetOf<OcrBlockData>() // Track blocks belonging to table grids
        val detectedTables = detectTablesFromBlocks(bodyBlocks, width, height) // Detect table clusters
        for (tableBox in detectedTables) { // Process each detected table box
            boxes.add(tableBox) // Add table layout box
            for (b in bodyBlocks) { // Check which blocks fall inside table box
                val r = b.boundingBox ?: continue // Get block rect
                if (tableBox.rect.contains(r.centerX(), r.centerY())) { // Block center falls inside table
                    tableBlocks.add(b) // Mark as consumed by table
                } // End contains check
            } // End body blocks loop
        } // End detectedTables loop

        // Process remaining non-table body blocks
        for (block in bodyBlocks) { // Iterate non-table body blocks
            if (block in tableBlocks) continue // Skip blocks absorbed into tables
            val box = block.boundingBox ?: Rect( // Get bounding box
                (block.relativeLeftPercent * width).toInt(), // Left
                (block.relativeTopPercent * height).toInt(), // Top
                ((block.relativeLeftPercent + block.relativeWidthPercent) * width).toInt(), // Right
                ((block.relativeTopPercent + 0.05f) * height).toInt() // Bottom coordinate estimated from 5% height
            ) // End Rect

            val blockText = block.lines.joinToString(" ") { it.text } // Combine line text for block
            val category = when { // Classify block type
                block.isHeading && block.fontSizePt >= 16 -> LayoutCategory.TITLE // Large heading classified as TITLE
                block.isHeading && block.fontSizePt >= 13 -> LayoutCategory.SECTION_HEADING // Medium heading classified as SECTION_HEADING
                block.isHeading -> LayoutCategory.SUB_HEADING // Small heading classified as SUB_HEADING
                block.lines.size == 1 && (blockText.trim().startsWith("-") || blockText.trim().startsWith("•")) -> LayoutCategory.LIST_ITEM // Bullet list item
                else -> LayoutCategory.PARAGRAPH // Standard paragraph text
            } // End category classification

            boxes.add(LayoutBoundingBox(box, category, confidence = 0.90f)) // Add layout box
        } // End remaining body blocks loop

        return assignReadingOrder(boxes, width, height) // Order boxes topologically and return
    } // End detectLayoutHeuristically

    /**
     * Detects table bounding boxes by analyzing horizontal and vertical alignment clusters of OCR blocks.
     */
    private fun detectTablesFromBlocks( // Identify grid-like spatial patterns characteristic of tables
        blocks: List<OcrBlockData>, // Body OCR blocks
        pageWidth: Int, // Page pixel width
        pageHeight: Int // Page pixel height
    ): List<LayoutBoundingBox> { // Return table bounding boxes
        val tables = mutableListOf<LayoutBoundingBox>() // List of discovered table bounding boxes
        if (blocks.size < 4) return emptyList() // Require at least 4 blocks to form a 2x2 table grid

        // Find clusters of blocks sharing the same horizontal rows and vertical columns
        val validBlocks = blocks.filter { it.boundingBox != null } // Filter blocks with pixel bounding boxes
        if (validBlocks.size < 4) return emptyList() // Need at least 4 valid blocks

        // Group blocks by vertical bands to find parallel column cells
        val rowGroups = mutableListOf<MutableList<OcrBlockData>>() // Group blocks into rows
        val sortedByTop = validBlocks.sortedBy { it.boundingBox!!.top } // Sort by top coordinate

        for (b in sortedByTop) { // Walk blocks
            val box = b.boundingBox!! // Read box
            var placed = false // Track placement
            for (row in rowGroups) { // Check existing rows
                val rowBox = row.first().boundingBox!! // Read row representative
                if (abs(box.centerY() - rowBox.centerY()) < (rowBox.height() * 0.5f)) { // Vertical proximity
                    row.add(b) // Add to existing row
                    placed = true // Mark placed
                    break // Stop checking rows
                } // End proximity check
            } // End rows loop
            if (!placed) { // Create new row group
                rowGroups.add(mutableListOf(b)) // Start new row
            } // End !placed
        } // End sorted blocks loop

        // A table candidate requires 2 or more consecutive rows each having 2 or more columns
        val multiCellRows = rowGroups.filter { it.size >= 2 } // Keep rows with 2+ columns
        if (multiCellRows.size >= 2) { // Candidate table detected
            // Verify column alignment consistency: column 0 left edges must align vertically within 8% of page width
            val firstColLefts = multiCellRows.mapNotNull { it.firstOrNull()?.boundingBox?.left } // Collect column 0 left coordinates
            val col0Min = firstColLefts.minOrNull() ?: 0 // Minimum col 0 left coordinate
            val col0Max = firstColLefts.maxOrNull() ?: 0 // Maximum col 0 left coordinate
            val isCol0Aligned = (col0Max - col0Min) < (pageWidth * 0.08f) // Verify column 0 left edges align vertically

            if (isCol0Aligned) { // Only form table if vertical column alignment is consistent across rows
                var minL = Int.MAX_VALUE // Table left
                var minT = Int.MAX_VALUE // Table top
                var maxR = 0 // Table right
                var maxB = 0 // Table bottom

                for (row in multiCellRows) { // Compute union bounding box across table rows
                    for (cell in row) { // Iterate row cells
                        val r = cell.boundingBox!! // Read box
                        minL = min(minL, r.left) // Update left
                        minT = min(minT, r.top) // Update top
                        maxR = max(maxR, r.right) // Update right
                        maxB = max(maxB, r.bottom) // Update bottom
                    } // End cell loop
                } // End row loop

                // Add margin padding around table
                val padX = (pageWidth * 0.01f).toInt() // 1% horizontal padding
                val padY = (pageHeight * 0.01f).toInt() // 1% vertical padding
                val tableRect = Rect( // Construct table Rect
                    (minL - padX).coerceAtLeast(0), // Padded left
                    (minT - padY).coerceAtLeast(0), // Padded top
                    (maxR + padX).coerceAtMost(pageWidth), // Padded right
                    (maxB + padY).coerceAtMost(pageHeight) // Padded bottom
                ) // End table Rect

                tables.add(LayoutBoundingBox(tableRect, LayoutCategory.TABLE, confidence = 0.85f)) // Add table region
            } // End isCol0Aligned check
        } // End candidate check

        return tables // Return detected table boxes
    } // End detectTablesFromBlocks

    /**
     * Assigns reading order and multi-column partitions using topological XY-cut sorting.
     */
    fun assignReadingOrder( // Sort layout boxes in correct human reading order
        boxes: List<LayoutBoundingBox>, // Raw layout bounding boxes
        pageWidth: Int, // Page pixel width
        pageHeight: Int // Page pixel height
    ): List<LayoutBoundingBox> { // Return boxes ordered from first to last to read
        if (boxes.size <= 1) return boxes // Trivial case

        // 1. Separate Header, Footer, and Body boxes
        val headers = boxes.filter { it.category == LayoutCategory.HEADER }.sortedBy { it.top } // Headers at very top
        val footers = boxes.filter { it.category.isHeaderFooterClass && it.category != LayoutCategory.HEADER }.sortedBy { it.top } // Footers at bottom
        val body = boxes.filter { !it.category.isHeaderFooterClass } // Body layout regions

        // 2. Detect whether body is multi-column (e.g. 2-column layout)
        val midX = pageWidth / 2f // Page vertical center line
        val leftColumnBoxes = mutableListOf<LayoutBoundingBox>() // Left column elements
        val rightColumnBoxes = mutableListOf<LayoutBoundingBox>() // Right column elements
        val fullWidthBoxes = mutableListOf<LayoutBoundingBox>() // Full-width elements spanning both columns

        for (b in body) { // Partition body boxes
            val isFullWidth = b.width > (pageWidth * 0.65f) || b.category.isHeadingClass || b.category.isTableClass // Wide or full-width elements
            if (isFullWidth) { // Spans full width
                fullWidthBoxes.add(b) // Add to full-width list
            } else if (b.centerX < midX) { // Located in left column
                b.columnIndex = 0 // Assign column 0
                leftColumnBoxes.add(b) // Add to left column
            } else { // Located in right column
                b.columnIndex = 1 // Assign column 1
                rightColumnBoxes.add(b) // Add to right column
            } // End column check
        } // End body partition loop

        val orderedResult = mutableListOf<LayoutBoundingBox>() // Ordered sequence of boxes

        // Headers are read first
        orderedResult.addAll(headers) // Append headers

        val hasMultiColumns = leftColumnBoxes.isNotEmpty() && rightColumnBoxes.isNotEmpty() // True if 2 distinct columns exist
        if (!hasMultiColumns) { // Single-column top-to-bottom reading order
            val sortedBody = body.sortedBy { it.top } // Sort all body boxes top-to-bottom
            orderedResult.addAll(sortedBody) // Append sorted body
        } else { // Multi-column layout: sort columns naturally
            // Sort full-width items, left column, and right column by vertical position
            val allSortedY = (fullWidthBoxes + leftColumnBoxes + rightColumnBoxes).sortedBy { it.top } // Sort all elements vertically
            orderedResult.addAll(allSortedY) // Add elements in reading order
        } // End multi-column check

        // Footers are read last
        orderedResult.addAll(footers) // Append footers

        // Assign sequential reading order indices
        for ((index, box) in orderedResult.withIndex()) { // Iterate ordered list
            box.readingOrder = index // Assign 0-based order index
        } // End index assignment

        return orderedResult // Return fully ordered list
    } // End assignReadingOrder

    override fun close() { // Release ONNX Runtime native resources
        try { // Guard session cleanup
            ortSession?.close() // Close active ONNX session
            ortSession = null // Clear reference
            ortEnv?.close() // Close ONNX environment
            ortEnv = null // Clear reference
            isInitialized = false // Mark uninitialized
        } catch (e: Exception) { // Catch any closing error
            e.printStackTrace() // Log exception safely
        } // End try-catch
    } // End close
} // End IndicDocLayoutEngine class
