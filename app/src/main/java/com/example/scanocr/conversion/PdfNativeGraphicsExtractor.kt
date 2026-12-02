package com.example.scanocr.conversion // Conversion package for PDF page geometry & native graphics extraction

import android.graphics.Rect // Pixel-space bounding boxes aligned with PdfRenderer bitmaps
import com.itextpdf.kernel.geom.Matrix // PDF Current Transformation Matrix (CTM)
import com.itextpdf.kernel.pdf.PdfDocument // iText7 PDF document handle
import com.itextpdf.kernel.pdf.PdfReader // iText7 PDF reader
import com.itextpdf.kernel.pdf.canvas.parser.EventType // Canvas render event types (RENDER_IMAGE, RENDER_PATH)
import com.itextpdf.kernel.pdf.canvas.parser.PdfCanvasProcessor // PDF content stream graphic parser
import com.itextpdf.kernel.pdf.canvas.parser.data.IEventData // Generic canvas event payload
import com.itextpdf.kernel.pdf.canvas.parser.data.ImageRenderInfo // Embedded XObject image bounds & CTM
import com.itextpdf.kernel.pdf.canvas.parser.data.PathRenderInfo // Vector path strokes (CAD drawings, vector maps)
import com.itextpdf.kernel.pdf.canvas.parser.listener.IEventListener // Canvas listener interface
import java.io.File // Input PDF file
import kotlin.math.abs // Diagonal vector check
import kotlin.math.max // Bounding union
import kotlin.math.min // Bounding union

/**
 * Physical page geometry and native embedded non-text visual graphic bounds (images & vector maps)
 * extracted from a PDF page via iText7.
 *
 * NOTE: This class NEVER extracts text. 100% of text extraction is performed exclusively by the
 * Google ML Kit OCR Architecture (`MlKitDocumentOcrEngine`).
 */
data class PdfPageGraphicsMetadata( // Physical page size (pt) + native embedded image/vector bounds (normalized 0..1)
    val pageWidthPt: Float = 595f, // Physical PDF width in typographic points (595 A4, 612 Legal, 842 Landscape)
    val pageHeightPt: Float = 842f, // Physical PDF height in typographic points
    val normalizedFigureBounds: List<FloatArray> = emptyList() // Each FloatArray(4) = [leftF, topF, rightF, bottomF] in 0..1 top-left coords
) {
    /**
     * Converts normalized `[0..1]` PDF figure coordinates into pixel [Rect]s for a rendered bitmap of
     * dimensions `[bitmapWidth] x [bitmapHeight]`.
     */
    fun toPixelRects(bitmapWidth: Int, bitmapHeight: Int): List<Rect> { // Project normalized PDF coords into raster pixels
        return toDeskewedPixelRects(bitmapWidth, bitmapHeight, appliedDeskewDegrees = 0f)
    } // Close toPixelRects

    /**
     * Projects normalized `[0..1]` PDF figure coordinates into raster pixel space AND rotates all
     * four corners around the page center by `-appliedDeskewDegrees` when the page bitmap was
     * deskewed, so native PDF figure bounds remain accurately aligned after deskewing!
     */
    fun toDeskewedPixelRects( // Affine-transformed native PDF figure rects surviving page deskew
        bitmapWidth: Int,
        bitmapHeight: Int,
        appliedDeskewDegrees: Float
    ): List<Rect> {
        if (normalizedFigureBounds.isEmpty() || bitmapWidth <= 0 || bitmapHeight <= 0) return emptyList()
        val cx = bitmapWidth * 0.5
        val cy = bitmapHeight * 0.5
        val needsRot = kotlin.math.abs(appliedDeskewDegrees) >= 0.4f
        // deskewBitmap rotates clockwise by -appliedDeskewDegrees (same sign convention in screen Y-down coords)
        val rad = Math.toRadians(-appliedDeskewDegrees.toDouble())
        val cosA = kotlin.math.cos(rad)
        val sinA = kotlin.math.sin(rad)

        return normalizedFigureBounds.mapNotNull { b ->
            if (b.size < 4) return@mapNotNull null
            val x1 = b[0].toDouble() * bitmapWidth
            val y1 = b[1].toDouble() * bitmapHeight
            val x2 = b[2].toDouble() * bitmapWidth
            val y2 = b[3].toDouble() * bitmapHeight
            if (!needsRot) {
                val l = x1.toInt().coerceIn(0, bitmapWidth - 1)
                val t = y1.toInt().coerceIn(0, bitmapHeight - 1)
                val r = x2.toInt().coerceIn(l + 1, bitmapWidth)
                val bt = y2.toInt().coerceIn(t + 1, bitmapHeight)
                if (r - l >= 32 && bt - t >= 32) {
                    Rect().apply { left = l; top = t; right = r; bottom = bt }
                } else null
            } else {
                val pts = arrayOf(doubleArrayOf(x1, y1), doubleArrayOf(x2, y1), doubleArrayOf(x2, y2), doubleArrayOf(x1, y2))
                var minX = Double.MAX_VALUE
                var minY = Double.MAX_VALUE
                var maxX = -Double.MAX_VALUE
                var maxY = -Double.MAX_VALUE
                for (p in pts) {
                    val dx = p[0] - cx
                    val dy = p[1] - cy
                    val rx = cx + dx * cosA - dy * sinA
                    val ry = cy + dx * sinA + dy * cosA
                    if (rx < minX) minX = rx
                    if (rx > maxX) maxX = rx
                    if (ry < minY) minY = ry
                    if (ry > maxY) maxY = ry
                }
                val l = minX.toInt().coerceIn(0, bitmapWidth - 1)
                val t = minY.toInt().coerceIn(0, bitmapHeight - 1)
                val r = maxX.toInt().coerceIn(l + 1, bitmapWidth)
                val bt = maxY.toInt().coerceIn(t + 1, bitmapHeight)
                if (r - l >= 32 && bt - t >= 32) {
                    Rect().apply { left = l; top = t; right = r; bottom = bt }
                } else null
            }
        }
    } // Close toDeskewedPixelRects
} // Close PdfPageGraphicsMetadata

/**
 * Lightweight iText7 PDF inspector extracting:
 * 1. Exact physical page dimensions (`pageWidthPt`, `pageHeightPt`) so `TypographyEstimator` and
 *    `PdfLayoutReconstructor` preserve A4, US Legal/Foolscap, and Landscape page sizes faithfully.
 * 2. Native embedded XObject images (`RENDER_IMAGE`) excluding full-page scan wrappers (`> 85%` area)
 *    and tiny decorative spacers (`< 1.8%` area).
 * 3. Non-horizontal vector drawing clusters (`RENDER_PATH`, e.g., CAD drawings, vector maps, charts).
 *
 * Never parses or replaces OCR text — all text extraction runs through Google ML Kit.
 */
object PdfNativeGraphicsExtractor { // Stateless iText7 PDF geometry & embedded graphics inspector

    /**
     * Streaming per-page iText7 metadata reader so large PDFs (100+ pages) never block page 1
     * waiting for all pages to be parsed upfront.
     */
    class PdfGraphicsSession(
        private val reader: PdfReader,
        private val pdfDoc: PdfDocument
    ) : java.io.Closeable {
        val pageCount: Int get() = pdfDoc.numberOfPages

        fun extractPageMetadata(pageNum1Based: Int): PdfPageGraphicsMetadata {
            return if (pageNum1Based in 1..pdfDoc.numberOfPages) {
                extractSinglePage(pdfDoc, pageNum1Based)
            } else {
                PdfPageGraphicsMetadata()
            }
        }

        override fun close() {
            try { pdfDoc.close() } catch (_: Throwable) {}
            try { reader.close() } catch (_: Throwable) {}
        }
    }

    fun openSession(pdfFile: File): PdfGraphicsSession? {
        if (!pdfFile.exists() || !pdfFile.isFile) return null
        return try {
            val reader = PdfReader(pdfFile)
            val doc = PdfDocument(reader)
            PdfGraphicsSession(reader, doc)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Inspects all pages of [pdfFile] once and returns a 0-based list of [PdfPageGraphicsMetadata].
     * Fails gracefully to empty list if the PDF is encrypted or unreadable by iText7.
     */
    fun extractAllPagesMetadata(pdfFile: File): List<PdfPageGraphicsMetadata> { // Inspect every page's physical pt size & embedded graphics
        val session = openSession(pdfFile) ?: return emptyList()
        return session.use { s ->
            (1..s.pageCount).map { s.extractPageMetadata(it) }
        }
    } // Close extractAllPagesMetadata

    private fun extractSinglePage(pdfDoc: PdfDocument, pIdx: Int): PdfPageGraphicsMetadata {
        val page = pdfDoc.getPage(pIdx)
        val box = page.pageSizeWithRotation
        val pw = box.width.coerceAtLeast(1f)
        val ph = box.height.coerceAtLeast(1f)
        val pageArea = pw * ph

        val imageRects = mutableListOf<FloatArray>()
        val diagonalPathRects = mutableListOf<FloatArray>()

        try {
            val listener = object : IEventListener {
                override fun getSupportedEvents(): Set<EventType> = setOf(
                    EventType.RENDER_IMAGE,
                    EventType.RENDER_PATH
                )

                override fun eventOccurred(data: IEventData?, type: EventType?) {
                    when (type) {
                        EventType.RENDER_IMAGE -> {
                            val info = data as? ImageRenderInfo ?: return
                            val ctm = info.imageCtm ?: return
                            val bounds = computeNormalizedCtmUnitSquare(ctm, box.left, box.bottom, pw, ph)
                            if (bounds != null) {
                                val areaFrac = (bounds[2] - bounds[0]) * (bounds[3] - bounds[1])
                                // Skip full-page / A4-framed scan photos (> 52% of page) and tiny spacers (< 1.5%)
                                if (areaFrac in 0.015f..0.52f &&
                                    (bounds[2] - bounds[0]) >= 0.08f &&
                                    (bounds[3] - bounds[1]) >= 0.05f
                                ) {
                                    imageRects.add(bounds)
                                }
                            }
                        }
                        EventType.RENDER_PATH -> {
                            val info = data as? PathRenderInfo ?: return
                            if (info.operation == PathRenderInfo.NO_OP) return
                            val path = info.path ?: return
                            val ctm = info.ctm ?: return
                            var minX = Float.MAX_VALUE
                            var minY = Float.MAX_VALUE
                            var maxX = -Float.MAX_VALUE
                            var maxY = -Float.MAX_VALUE
                            var hasDiagonalOrCurve = false
                            for (subpath in path.subpaths) {
                                for (seg in subpath.segments) {
                                    val pts = seg.basePoints
                                    if (pts.size >= 3) hasDiagonalOrCurve = true
                                    for (pt in pts) {
                                        val tx = (pt.x * ctm.get(Matrix.I11) + pt.y * ctm.get(Matrix.I21) + ctm.get(Matrix.I31)).toFloat()
                                        val ty = (pt.x * ctm.get(Matrix.I12) + pt.y * ctm.get(Matrix.I22) + ctm.get(Matrix.I32)).toFloat()
                                        if (tx < minX) minX = tx
                                        if (tx > maxX) maxX = tx
                                        if (ty < minY) minY = ty
                                        if (ty > maxY) maxY = ty
                                    }
                                    if (pts.size == 2) {
                                        val dx = abs(pts[1].x - pts[0].x)
                                        val dy = abs(pts[1].y - pts[0].y)
                                        if (dx > 4.0 && dy > 4.0) hasDiagonalOrCurve = true
                                    }
                                }
                            }
                            if (hasDiagonalOrCurve && maxX > minX && maxY > minY) {
                                val wPt = maxX - minX
                                val hPt = maxY - minY
                                val frac = (wPt * hPt) / pageArea
                                if (frac in 0.0005f..0.55f) {
                                    val nl = ((minX - box.left) / pw).coerceIn(0f, 1f)
                                    val nr = ((maxX - box.left) / pw).coerceIn(0f, 1f)
                                    val nt = (1f - (maxY - box.bottom) / ph).coerceIn(0f, 1f)
                                    val nb = (1f - (minY - box.bottom) / ph).coerceIn(0f, 1f)
                                    if (nr > nl && nb > nt) {
                                        diagonalPathRects.add(floatArrayOf(nl, nt, nr, nb))
                                    }
                                }
                            }
                        }
                        else -> Unit
                    }
                }
            }
            PdfCanvasProcessor(listener).processPageContent(page)
        } catch (_: Throwable) {
            // Ignore malformed page content stream while keeping accurate pageWidthPt/pageHeightPt
        }

        val clusteredVectors = clusterNormalizedRects(diagonalPathRects, gapTol = 0.045f)
            .filter { b ->
                val w = b[2] - b[0]
                val h = b[3] - b[1]
                val area = w * h
                w >= 0.14f && h >= 0.08f && area in 0.025f..0.72f
            }

        val mergedFigures = clusterNormalizedRects(imageRects + clusteredVectors, gapTol = 0.015f)
            .sortedBy { it[1] }
            .take(4)

        return PdfPageGraphicsMetadata(
            pageWidthPt = pw,
            pageHeightPt = ph,
            normalizedFigureBounds = mergedFigures
        )
    } // Close extractSinglePage

    private fun computeNormalizedCtmUnitSquare( // Transform unit image square [0..1]x[0..1] through PDF CTM
        ctm: Matrix,
        boxLeft: Float,
        boxBottom: Float,
        pw: Float,
        ph: Float
    ): FloatArray? {
        val corners = arrayOf(
            floatArrayOf(0f, 0f),
            floatArrayOf(1f, 0f),
            floatArrayOf(1f, 1f),
            floatArrayOf(0f, 1f)
        )
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (c in corners) {
            val x = c[0] * ctm.get(Matrix.I11) + c[1] * ctm.get(Matrix.I21) + ctm.get(Matrix.I31)
            val y = c[0] * ctm.get(Matrix.I12) + c[1] * ctm.get(Matrix.I22) + ctm.get(Matrix.I32)
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        if (maxX <= minX || maxY <= minY) return null
        val nl = ((minX - boxLeft) / pw).coerceIn(0f, 1f)
        val nr = ((maxX - boxLeft) / pw).coerceIn(0f, 1f)
        val nt = (1f - (maxY - boxBottom) / ph).coerceIn(0f, 1f)
        val nb = (1f - (minY - boxBottom) / ph).coerceIn(0f, 1f)
        return if (nr > nl && nb > nt) floatArrayOf(nl, nt, nr, nb) else null
    } // Close computeNormalizedCtmUnitSquare

    private fun clusterNormalizedRects(rects: List<FloatArray>, gapTol: Float): List<FloatArray> { // Iterative AABB union clustering
        if (rects.size <= 1) return rects
        val clusters = rects.map { it.copyOf() }.toMutableList()
        var merged = true
        while (merged) {
            merged = false
            outer@ for (i in 0 until clusters.size) {
                for (j in i + 1 until clusters.size) {
                    val a = clusters[i]
                    val b = clusters[j]
                    if (a[0] - gapTol <= b[2] && a[2] + gapTol >= b[0] &&
                        a[1] - gapTol <= b[3] && a[3] + gapTol >= b[1]
                    ) {
                        clusters[i] = floatArrayOf(
                            min(a[0], b[0]),
                            min(a[1], b[1]),
                            max(a[2], b[2]),
                            max(a[3], b[3])
                        )
                        clusters.removeAt(j)
                        merged = true
                        break@outer
                    }
                }
            }
        }
        return clusters
    } // Close clusterNormalizedRects
} // Close PdfNativeGraphicsExtractor
