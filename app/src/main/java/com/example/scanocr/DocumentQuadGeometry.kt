package com.example.scanocr // Declare root package alongside ImageProcessor

import kotlin.math.abs // Absolute value helper for shoelace area and cross-product sign checks
import kotlin.math.acos // Inverse cosine for interior corner angle measurement
import kotlin.math.hypot // Euclidean distance helper for side lengths and corner drift
import kotlin.math.max // Maximum helper for side ratio computation
import kotlin.math.min // Minimum helper for side ratio computation

/**
 * Framework-free 2D point used by the document quad geometry helpers.
 * Kept independent of android.graphics.PointF so every rule below is unit-testable on the plain JVM.
 */
data class QuadPoint(val x: Float, val y: Float) // Immutable normalized (0..1) corner coordinate

/**
 * Pure geometric rules deciding whether four points form a believable document page,
 * plus a deterministic corner ordering that is robust to document rotation.
 */
object DocumentQuadGeometry { // Stateless singleton holding quad validation and ordering math

    /**
     * Orders four points as [Top-Left, Top-Right, Bottom-Right, Bottom-Left] using the sum/difference method.
     * Unlike sorting by Y then X, this stays correct for documents rotated up to nearly 45 degrees.
     */
    fun orderClockwise(pts: List<QuadPoint>): List<QuadPoint> { // Return canonical clockwise winding
        if (pts.size != 4) return pts // Leave malformed input untouched
        val tl = pts.minByOrNull { it.x + it.y }!! // Top-left has the smallest x+y sum
        val br = pts.maxByOrNull { it.x + it.y }!! // Bottom-right has the largest x+y sum
        val tr = pts.maxByOrNull { it.x - it.y }!! // Top-right has the largest x-y difference
        val bl = pts.minByOrNull { it.x - it.y }!! // Bottom-left has the smallest x-y difference
        val ordered = listOf(tl, tr, br, bl) // Assemble candidate ordering
        return if (ordered.toSet().size == 4) ordered else pts.sortedWith(compareBy({ it.y }, { it.x })).let { byY -> // Fall back when ties collapse two roles onto one point
            val top = byY.take(2).sortedBy { it.x } // Upper pair sorted left to right
            val bottom = byY.takeLast(2).sortedBy { it.x } // Lower pair sorted left to right
            listOf(top[0], top[1], bottom[1], bottom[0]) // Classic y-then-x ordering as safety net
        } // End fallback ordering
    } // End orderClockwise

    /**
     * Shoelace polygon area of an ordered quad in normalized units (1.0 equals the whole frame).
     */
    fun area(q: List<QuadPoint>): Float { // Compute absolute polygon area
        var sum = 0f // Accumulate cross terms
        for (i in q.indices) { // Walk every edge
            val a = q[i] // Current vertex
            val b = q[(i + 1) % q.size] // Next vertex wrapping around
            sum += a.x * b.y - b.x * a.y // Add shoelace cross term
        } // End edge loop
        return abs(sum) * 0.5f // Return half of absolute cross sum
    } // End area

    /**
     * True when every consecutive edge turns the same direction, which rejects bow-ties and concave dents.
     */
    fun isConvex(q: List<QuadPoint>): Boolean { // Check convexity via cross product signs
        if (q.size != 4) return false // Only quads are meaningful here
        var positive = 0 // Count left turns
        var negative = 0 // Count right turns
        for (i in 0 until 4) { // Visit each vertex
            val a = q[i] // Previous vertex
            val b = q[(i + 1) % 4] // Middle vertex
            val c = q[(i + 2) % 4] // Next vertex
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x) // Z component of edge cross product
            if (cross > 1e-6f) positive++ else if (cross < -1e-6f) negative++ // Tally turn direction
        } // End vertex loop
        return positive == 4 || negative == 4 // Convex only if all turns agree
    } // End isConvex

    /**
     * Interior angles in degrees at each vertex. X is scaled by aspect so normalized coordinates of a
     * non-square frame measure true pixel angles.
     */
    fun interiorAnglesDeg(q: List<QuadPoint>, aspect: Float): List<Float> { // Measure the four corner angles
        val angles = ArrayList<Float>(4) // Result list
        for (i in 0 until 4) { // Visit each vertex
            val prev = q[(i + 3) % 4] // Preceding vertex
            val cur = q[i] // Vertex being measured
            val next = q[(i + 1) % 4] // Following vertex
            val v1x = (prev.x - cur.x) * aspect // Vector to previous in pixel-proportional units
            val v1y = prev.y - cur.y // Vertical component to previous
            val v2x = (next.x - cur.x) * aspect // Vector to next in pixel-proportional units
            val v2y = next.y - cur.y // Vertical component to next
            val len = hypot(v1x, v1y) * hypot(v2x, v2y) // Product of vector magnitudes
            if (len < 1e-9f) { // Degenerate zero-length edge
                angles.add(0f) // Report zero angle so validation fails
            } else { // Normal vertex
                val cos = ((v1x * v2x + v1y * v2y) / len).coerceIn(-1f, 1f) // Cosine of interior angle clamped for acos
                angles.add(Math.toDegrees(acos(cos).toDouble()).toFloat()) // Convert to degrees
            } // End degenerate check
        } // End vertex loop
        return angles // Return all four angles
    } // End interiorAnglesDeg

    /**
     * Decides whether an ordered quad looks like a photographed sheet of paper rather than noise:
     * convex, between minArea and maxArea of the frame, near-rectangular angles, balanced opposite sides.
     */
    fun isPlausibleDocument( // Validate geometric plausibility of a candidate page quad
        q: List<QuadPoint>, // Ordered normalized corners [TL, TR, BR, BL]
        aspect: Float = 1f, // Frame width divided by height for true-angle measurement
        minAreaFraction: Float = 0.10f, // Smallest accepted share of the frame
        maxAreaFraction: Float = 0.97f // Largest accepted share, excluding the frame border itself
    ): Boolean { // Return true when the quad could be a document
        if (q.size != 4 || !isConvex(q)) return false // Require a convex four-sided shape
        val a = area(q) // Normalized area
        if (a < minAreaFraction || a > maxAreaFraction) return false // Reject tiny blobs and whole-frame borders
        val angles = interiorAnglesDeg(q, aspect) // Corner angles
        if (angles.any { it < 55f || it > 125f }) return false // Paper corners stay near 90 degrees even under perspective
        val top = hypot((q[1].x - q[0].x) * aspect, q[1].y - q[0].y) // Top edge length
        val right = hypot((q[2].x - q[1].x) * aspect, q[2].y - q[1].y) // Right edge length
        val bottom = hypot((q[2].x - q[3].x) * aspect, q[2].y - q[3].y) // Bottom edge length
        val left = hypot((q[3].x - q[0].x) * aspect, q[3].y - q[0].y) // Left edge length
        if (min(min(top, bottom), min(left, right)) < 0.08f) return false // Reject slivers
        val horizontalRatio = max(top, bottom) / max(min(top, bottom), 1e-6f) // Top versus bottom foreshortening
        val verticalRatio = max(left, right) / max(min(left, right), 1e-6f) // Left versus right foreshortening
        return horizontalRatio <= 2.2f && verticalRatio <= 2.2f // Allow strong but not absurd perspective
    } // End isPlausibleDocument

    /**
     * Mean Euclidean distance between matching corners of two ordered quads, in normalized units.
     */
    fun meanCornerDistance(a: List<QuadPoint>, b: List<QuadPoint>): Float { // Measure drift between quads
        if (a.size != 4 || b.size != 4) return Float.MAX_VALUE // Incomparable quads count as infinitely far
        var sum = 0f // Distance accumulator
        for (i in 0 until 4) sum += hypot(a[i].x - b[i].x, a[i].y - b[i].y) // Add per-corner distance
        return sum / 4f // Return average
    } // End meanCornerDistance
} // End DocumentQuadGeometry

/**
 * Temporal stabiliser for live preview corners. It suppresses sub-pixel jitter, low-pass filters small
 * motion, only accepts large jumps after several consistent frames, and briefly holds the last quad
 * through dropped detections so the on-screen outline stops flickering.
 * Intended for a single analysis thread.
 */
class QuadSmoother( // Stateful smoother for per-frame corner detections
    private val holdFrames: Int = 4, // Consecutive misses tolerated before the outline disappears
    private val lockThreshold: Float = 0.012f, // Drift below this is treated as jitter and ignored
    private val jumpThreshold: Float = 0.10f, // Drift above this needs confirmation across frames
    private val confirmFrames: Int = 3, // Agreeing frames required to accept a large jump
    private val alpha: Float = 0.45f // Blend weight of the new detection for moderate motion
) { // Begin QuadSmoother body
    private var current: List<QuadPoint>? = null // Quad currently shown to the user
    private var pending: List<QuadPoint>? = null // Candidate awaiting confirmation after a large jump
    private var pendingCount = 0 // Number of consecutive frames agreeing with pending
    private var missCount = 0 // Consecutive frames without any detection

    /**
     * Feeds the newest detection (or null) and returns the stabilised quad to display.
     */
    fun update(candidate: List<QuadPoint>?): List<QuadPoint>? { // Process one analyzer frame
        if (candidate == null || candidate.size != 4) { // No usable detection this frame
            missCount++ // Count the miss
            if (missCount > holdFrames) { // Held long enough
                current = null // Drop the outline
                pending = null // Forget unconfirmed jumps
                pendingCount = 0 // Reset confirmation counter
            } // End hold expiry
            return current // Keep showing the last quad while within hold window
        } // End null candidate handling
        missCount = 0 // Detection arrived so reset misses
        val shown = current // Snapshot displayed quad
        if (shown == null) { // First detection after nothing
            current = candidate // Accept immediately for fast response
            pending = null // Clear confirmation state
            pendingCount = 0 // Reset counter
            return current // Show it
        } // End first detection
        val drift = DocumentQuadGeometry.meanCornerDistance(shown, candidate) // Distance from displayed quad
        when { // Choose response by drift magnitude
            drift < lockThreshold -> { // Pure jitter
                pending = null // Cancel any pending jump
                pendingCount = 0 // Reset counter
            } // End jitter branch
            drift < jumpThreshold -> { // Ordinary motion such as hand drift
                current = shown.indices.map { i -> // Blend each corner toward the new detection
                    QuadPoint( // Build blended corner
                        shown[i].x + (candidate[i].x - shown[i].x) * alpha, // Low-pass X
                        shown[i].y + (candidate[i].y - shown[i].y) * alpha // Low-pass Y
                    ) // End blended corner
                } // End corner blend
                pending = null // Cancel any pending jump
                pendingCount = 0 // Reset counter
            } // End motion branch
            else -> { // Large jump such as a new page or a false positive
                val p = pending // Snapshot pending candidate
                if (p != null && DocumentQuadGeometry.meanCornerDistance(p, candidate) < jumpThreshold) { // Same new location again
                    pendingCount++ // Count confirming frame
                } else { // Different location than before
                    pending = candidate // Start tracking this candidate
                    pendingCount = 1 // First sighting
                } // End confirmation check
                if (pendingCount >= confirmFrames) { // Seen enough times
                    current = candidate // Accept the jump
                    pending = null // Clear pending
                    pendingCount = 0 // Reset counter
                } // End acceptance
            } // End jump branch
        } // End drift when
        return current // Return stabilised quad
    } // End update

    /**
     * Clears all history, for example when the camera restarts.
     */
    fun reset() { // Forget everything
        current = null // Drop displayed quad
        pending = null // Drop pending candidate
        pendingCount = 0 // Reset counter
        missCount = 0 // Reset miss counter
    } // End reset
} // End QuadSmoother

/**
 * Printable content frame derived from the 5th-percentile left and 95th-percentile right edges of
 * OCR lines across a page, isolating real text margins from uneven photo/scan borders.
 */
data class PrintableFrame( // Calibrated text-frame geometry in page pixel space
    val contentLeft: Float, // 5th-percentile left text boundary
    val contentRight: Float, // 95th-percentile right text boundary
    val frameCenter: Float, // True horizontal midpoint of printable text column
    val frameWidth: Float // Usable horizontal text span in pixels
) // Close PrintableFrame

/**
 * Converts ML Kit line geometry into DOCX point sizes that stay proportional to the original page,
 * immune to axis-aligned bounding-box bloat on slightly tilted scans and calibrated to real PDF
 * page dimensions (A4, Legal/Foolscap, or Landscape).
 */
object TypographyEstimator { // Stateless font size estimation & printable-frame helpers

    /**
     * Computes tilt-immune perpendicular glyph height in pixels from ML Kit's 4 oriented
     * [cornerPoints] (top-left, top-right, bottom-right, bottom-left).
     * Even a 3-degree tilt inflates an axis-aligned 1800px line Rect by +94px; Euclidean edge
     * length between corners measures the true font height regardless of scan skew.
     */
    fun orientedHeightFromCorners( // Pure-math perpendicular height from 4 corner coordinates
        x0: Int, y0: Int,
        x1: Int, y1: Int,
        x2: Int, y2: Int,
        x3: Int, y3: Int
    ): Float {
        val leftEdge = kotlin.math.hypot((x3 - x0).toDouble(), (y3 - y0).toDouble()).toFloat()
        val rightEdge = kotlin.math.hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()
        return (leftEdge + rightEdge) * 0.5f
    } // End orientedHeightFromCorners

    /**
     * Computes tilt-immune perpendicular glyph height from ML Kit's `line.cornerPoints` array,
     * falling back to median word-element height or raw bounding-box height if corners are absent.
     */
    fun orientedLineHeightPx( // Extract tilt-immune line height from Android Points or element heights
        cornerPoints: Array<android.graphics.Point>?,
        elementHeights: List<Int> = emptyList(),
        fallbackBoxHeight: Int = 0
    ): Float {
        if (cornerPoints != null && cornerPoints.size == 4) {
            val h = orientedHeightFromCorners(
                cornerPoints[0].x, cornerPoints[0].y,
                cornerPoints[1].x, cornerPoints[1].y,
                cornerPoints[2].x, cornerPoints[2].y,
                cornerPoints[3].x, cornerPoints[3].y
            )
            if (h > 4f) return h
        }
        if (elementHeights.isNotEmpty()) {
            val sorted = elementHeights.filter { it > 3 }.sorted()
            if (sorted.isNotEmpty()) return sorted[sorted.size / 2].toFloat()
        }
        return fallbackBoxHeight.coerceAtLeast(1).toFloat()
    } // End orientedLineHeightPx

    /**
     * Computes the page's real printable text frame using robust 5th/95th percentiles of line
     * bounds so centered titles and right-aligned dates classify accurately even when a scan has
     * asymmetric left/right photo margins.
     */
    fun computePrintableFrame( // Calibrate printable horizontal frame from line bounds
        lineLefts: List<Int>,
        lineRights: List<Int>,
        pageWidthPx: Int
    ): PrintableFrame {
        val safeW = pageWidthPx.coerceAtLeast(1).toFloat()
        if (lineLefts.size < 3 || lineRights.size < 3) {
            val left = safeW * 0.08f
            val right = safeW * 0.92f
            return PrintableFrame(left, right, safeW * 0.5f, (right - left).coerceAtLeast(1f))
        }
        val sortedL = lineLefts.sorted()
        val sortedR = lineRights.sorted()
        val p05Idx = ((sortedL.size - 1) * 0.05f).toInt().coerceIn(0, sortedL.lastIndex)
        val p95Idx = ((sortedR.size - 1) * 0.95f).toInt().coerceIn(0, sortedR.lastIndex)
        val rawLeft = sortedL[p05Idx].toFloat().coerceIn(0f, safeW * 0.45f)
        val rawRight = sortedR[p95Idx].toFloat().coerceIn(safeW * 0.55f, safeW)
        val frameW = (rawRight - rawLeft).coerceAtLeast(safeW * 0.30f)
        return PrintableFrame(
            contentLeft = rawLeft,
            contentRight = rawLeft + frameW,
            frameCenter = rawLeft + frameW * 0.5f,
            frameWidth = frameW
        )
    } // End computePrintableFrame

    /**
     * Estimates the body font size from the median tilt-immune OCR glyph height.
     * Uses the actual physical [pageWidthPt] (defaulting to 595pt A4 Portrait; e.g., 612pt Legal or
     * 842pt A4 Landscape when supplied). Devanagari glyph boxes include the shirorekha and lower
     * matras, so their box height is divided by a larger em factor.
     */
    fun estimateBodyPt(
        medianLineHeightPx: Float,
        pageWidthPx: Int,
        devanagariShare: Float,
        pageWidthPt: Float = 595f
    ): Float { // Return calibrated body size in points
        if (medianLineHeightPx <= 0f || pageWidthPx <= 0) return 11f // Default when geometry is unavailable
        val effectivePagePt = pageWidthPt.coerceIn(280f, 1400f)
        val ptPerPx = effectivePagePt / pageWidthPx.toFloat() // Points represented by one pixel
        val emFactor = if (devanagariShare > 0.3f) 1.3f else 1.0f // Glyph box height divided by em size
        val maxBodyPt = if (effectivePagePt > 650f) 16f else 13f // Preserve A4/Legal 9..13pt range; allow wider landscape scaling
        return (medianLineHeightPx * ptPerPx / emFactor).coerceIn(9f, maxBodyPt) // Keep body text in a sane printable range
    } // End estimateBodyPt

    /**
     * Scales a block's font size relative to the page body size using its mean tilt-immune line height.
     */
    fun blockPt(bodyPt: Float, blockAvgHeightPx: Float, medianLineHeightPx: Float): Int { // Return whole-point block font size
        if (medianLineHeightPx <= 0f || blockAvgHeightPx <= 0f) return bodyPt.toInt().coerceIn(8, 28) // Fall back to body size
        val ratio = (blockAvgHeightPx / medianLineHeightPx).coerceIn(0.6f, 3.0f) // Relative size versus body lines
        return Math.round(bodyPt * ratio).coerceIn(8, 28) // Round to whole points within printable bounds
    } // End blockPt
} // End TypographyEstimator
