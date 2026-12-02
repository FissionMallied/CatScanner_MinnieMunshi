package com.example.scanocr.conversion // Declare conversion package for layout analysis and DOCX reconstruction

import android.graphics.Rect // Android Rect representing pixel coordinates of layout bounding boxes
import com.example.scanocr.ocr.BoxBounds // Pure-Kotlin bounding box interoperability
import kotlin.math.max // Compute maximum coordinate for intersection bounds
import kotlin.math.min // Compute minimum coordinate for intersection bounds

/**
 * Supported layout category classes for IndicDocLayout (PP-DocLayoutV3 / RT-DETR 37-class taxonomy).
 * Classifies document regions to preserve visual reading order, headings, tables, and columns.
 */
enum class LayoutCategory( // Enumerate layout element classes recognized by IndicDocLayout and heuristic segmenter
    val classId: Int, // 0-based integer class ID from the 37-class ONNX output layer
    val label: String, // Canonical lowercase label string
    val isHeadingClass: Boolean = false, // Flag indicating whether this class represents a heading/title
    val isTableClass: Boolean = false, // Flag indicating whether this class represents a tabular grid
    val isHeaderFooterClass: Boolean = false // Flag indicating whether this class is page header, footer, or page number
) { // Open LayoutCategory enum constants
    PARAGRAPH(0, "paragraph"), // Standard body paragraph text block
    TITLE(1, "title", isHeadingClass = true), // Primary document title
    HEADER(2, "header", isHeaderFooterClass = true), // Page header running head
    FOOTER(3, "footer", isHeaderFooterClass = true), // Page footer text
    PAGE_NUMBER(4, "page_number", isHeaderFooterClass = true), // Page numbering digit or string
    TABLE(5, "table", isTableClass = true), // Tabular grid container
    TABLE_CELL(6, "table_cell", isTableClass = true), // Individual table cell
    FIGURE(7, "figure"), // Image, illustration, or graphic element
    CAPTION(8, "caption"), // Figure or table descriptive caption
    LIST_ITEM(9, "list_item"), // Bullet point or numbered list item
    EQUATION(10, "equation"), // Mathematical or chemical formula
    FOOTNOTE(11, "footnote"), // Explanatory footnote at bottom of page
    CODE(12, "code"), // Monospace source code snippet
    SECTION_HEADING(13, "section_heading", isHeadingClass = true), // Major section heading
    SUB_HEADING(14, "sub_heading", isHeadingClass = true), // Minor subsection heading
    AUTHOR(15, "author"), // Author or contributor attribution
    ABSTRACT(16, "abstract"), // Document abstract summary block
    REFERENCE(17, "reference"), // Bibliographic reference entry
    INDEX(18, "index"), // Index keyword entry
    TOC(19, "toc"), // Table of contents row
    STAMP(20, "stamp"), // Official rubber stamp impression
    SIGNATURE(21, "signature"), // Handwritten or digital signature
    MCQ(22, "mcq"), // Multiple choice question block
    QUESTION(23, "question"), // Exam or form question prompt
    ANSWER(24, "answer"), // Answer response block
    KEY_VALUE(25, "key_value"), // Form key-value metadata pair
    CHART(26, "chart"), // Data chart or graph visualization
    SEAL(27, "seal"), // Government or institutional seal
    SEPARATOR(28, "separator"), // Horizontal or vertical divider line
    ADDRESS(29, "address"), // Postal or contact address block
    DATE(30, "date"), // Document issuance or receipt date
    WATERMARK(31, "watermark"), // Transparent background watermark
    BARCODE(32, "barcode"), // 1D barcode graphic
    QR_CODE(33, "qr_code"), // 2D QR matrix barcode
    SIDEBAR(34, "sidebar"), // Side callout box or marginalia
    PAGE_BORDER(35, "page_border"), // Outer decorative page border
    UNKNOWN(36, "unknown"); // Unclassified or ambiguous layout box

    companion object { // Provide O(1) lookup helpers for class ID and label resolution
        private val byIdMap: Map<Int, LayoutCategory> = entries.associateBy { it.classId } // Index entries by classId
        private val byLabelMap: Map<String, LayoutCategory> = entries.associateBy { it.label.lowercase() } // Index entries by label

        fun fromClassId(id: Int): LayoutCategory = byIdMap[id] ?: UNKNOWN // Resolve integer class ID in O(1) time

        fun fromLabel(label: String?): LayoutCategory { // Resolve label string in O(1) time
            if (label.isNullOrBlank()) return UNKNOWN // Return UNKNOWN on null or blank label
            return byLabelMap[label.lowercase()] ?: UNKNOWN // Look up lowercase label or return UNKNOWN
        } // Close fromLabel
    } // Close companion object
} // Close LayoutCategory enum

/**
 * Represents a detected document layout bounding box with reading order and confidence score.
 */
data class LayoutBoundingBox( // Immutable data class holding detected region geometry and semantics
    val left: Int, // Left pixel boundary coordinate
    val top: Int, // Top pixel boundary coordinate
    val right: Int, // Right pixel boundary coordinate
    val bottom: Int, // Bottom pixel boundary coordinate
    val category: LayoutCategory, // Recognized layout element category
    val confidence: Float = 1.0f, // Detection confidence score between 0.0f and 1.0f
    var readingOrder: Int = 0, // Sequential reading order index (0-based)
    var columnIndex: Int = 0 // Multi-column partition index (0 for left/single, 1 for right, etc.)
) { // Open LayoutBoundingBox body
    constructor( // Secondary constructor taking Android Rect for seamless framework interoperability
        rect: Rect, // Android Rect bounding box
        category: LayoutCategory, // Recognized layout element category
        confidence: Float = 1.0f, // Detection confidence score
        readingOrder: Int = 0, // Sequential reading order index
        columnIndex: Int = 0 // Multi-column partition index
    ) : this(rect.left, rect.top, rect.right, rect.bottom, category, confidence, readingOrder, columnIndex) // Delegate to primary constructor

    val rect: Rect get() = Rect(left, top, right, bottom) // Expose Android Rect property
    fun toBoxBounds(): BoxBounds = BoxBounds(left, top, right, bottom) // Pure-Kotlin BoxBounds conversion (100% JVM-safe)
    val width: Int get() = max(0, right - left) // Compute pixel width without framework stub dependency
    val height: Int get() = max(0, bottom - top) // Compute pixel height without framework stub dependency
    val centerX: Float get() = (left + right) / 2f // Shortcut accessor for horizontal center
    val centerY: Float get() = (top + bottom) / 2f // Shortcut accessor for vertical center

    /**
     * Checks if this bounding box has significant vertical overlap with another box.
     */
    fun overlapsVerticallyWith(other: LayoutBoundingBox, threshold: Float = 0.35f): Boolean { // Compute vertical overlap ratio
        val topMax = max(this.top, other.top) // Compute highest top coordinate
        val bottomMin = min(this.bottom, other.bottom) // Compute lowest bottom coordinate
        val overlapHeight = max(0, bottomMin - topMax) // Calculate positive overlap height
        val minHeight = min(this.height, other.height).coerceAtLeast(1) // Determine shorter box height
        return (overlapHeight.toFloat() / minHeight) >= threshold // Compare vertical overlap ratio against threshold
    } // Close overlapsVerticallyWith

    /**
     * Checks if this bounding box contains a point.
     */
    fun contains(x: Int, y: Int): Boolean { // Test point containment using direct coordinates
        return x in left..right && y in top..bottom // Direct coordinate range check
    } // Close contains

    /**
     * Checks if this bounding box intersects with given pixel coordinates.
     */
    fun intersects(otherLeft: Int, otherTop: Int, otherRight: Int, otherBottom: Int): Boolean { // Test coordinate intersection
        return this.left < otherRight && this.right > otherLeft && this.top < otherBottom && this.bottom > otherTop // Standard AABB intersection
    } // Close intersects

    /**
     * Checks if this bounding box intersects with another rectangle.
     */
    fun intersects(other: Rect): Boolean { // Test rectangle intersection without framework stub dependency
        return intersects(other.left, other.top, other.right, other.bottom) // Delegate to coordinate intersection
    } // Close intersects
} // Close LayoutBoundingBox data class
