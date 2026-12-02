package com.example.scanocr

import com.example.scanocr.ai.AiModelManager
import com.example.scanocr.ai.AiModelRuntimeState
import com.example.scanocr.ai.AiModelType
import com.example.scanocr.ai.LayoutModelType
import com.example.scanocr.ai.ResumableModelDownloader
import com.example.scanocr.background.BackgroundProcessingManager
import com.example.scanocr.background.BackgroundProcessingTask
import com.example.scanocr.background.BackgroundTaskType
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Host-JVM unit tests verifying:
 * 1. Genuine HTTP Range (`206 Partial Content`) resumable downloads across:
 *    - sudden mid-stream network failure (automatic retry + resume from saved byte offset),
 *    - simulated app kill / pause (existing `.part` + `.meta` on disk resumed cleanly),
 *    - cross-path HTTP 302 redirects preserving the `Range` header,
 *    - HTTP 416 when `.part` is already 100% downloaded,
 *    - strict HTTPS enforcement blocking plain `http://` in production.
 * 2. Multi-task document processing tracking in [BackgroundProcessingManager].
 * 3. All 7 AI Vision & Neural Layout model URLs and metadata contracts.
 */
class ResumableDownloaderAndUiStateUnitTest {

    private fun buildSyntheticLitertPayload(sizeBytes: Int = 262_144): ByteArray {
        val bytes = ByteArray(sizeBytes) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }
        val magic = "LITERTLM".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, bytes, 0, magic.size)
        return bytes
    }

    private fun isSyntheticLitert(file: File): Boolean {
        if (!file.exists() || file.length() < 8L) return false
        val hdr = ByteArray(8)
        file.inputStream().use { it.read(hdr) }
        return String(hdr, Charsets.US_ASCII) == "LITERTLM"
    }

    @Test
    fun testResumableDownloaderRecoversFromMidStreamNetworkFailureViaHttp206() = runBlocking {
        val payload = buildSyntheticLitertPayload(262_144) // 256 KB
        val tempDir = Files.createTempDirectory("scanocr_dl_netfail_").toFile()
        val requestCount = AtomicInteger(0)
        val secondRangeHeader = AtomicReference<String?>(null)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/model.litertlm") { ex ->
            val n = requestCount.incrementAndGet()
            val rangeHdr = ex.requestHeaders.getFirst("Range")
            if (n == 1) {
                // First connection drops abruptly after sending only 64 KB out of 256 KB!
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.write(payload, 0, 65_536)
                ex.responseBody.flush()
                ex.close()
            } else {
                secondRangeHeader.set(rangeHdr)
                val start = rangeHdr?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                val remaining = payload.size - start
                ex.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                ex.sendResponseHeaders(206, remaining.toLong())
                ex.responseBody.write(payload, start, remaining)
                ex.responseBody.close()
            }
        }
        server.start()

        try {
            val port = server.address.port
            val finalFile = File(tempDir, "Qwen3.5-0.8B-VL_int8.litertlm")
            val retryEvents = mutableListOf<Boolean>()

            val outcome = ResumableModelDownloader.downloadResumable(
                downloadUrl = "http://127.0.0.1:$port/model.litertlm",
                targetDir = tempDir,
                modelId = "qwen3_5_0_8b_vl",
                displayName = "Qwen3.5 0.8B VL",
                finalFile = finalFile,
                validator = ::isSyntheticLitert,
                maxRetries = 3,
                retryDelayScaleMs = 0L, // Fast unit test backoff
                allowHttpForLocalTests = true,
                onProgress = { ev -> retryEvents.add(ev.isRetrying) }
            )

            assertTrue("Expected Success after auto-resume, got $outcome", outcome is ResumableModelDownloader.Outcome.Success)
            assertEquals("Must have made 2 HTTP requests (initial + Range resume)", 2, requestCount.get())
            assertEquals("Second request must resume at exact 65536 byte offset", "bytes=65536-", secondRangeHeader.get())
            assertTrue("Retry status event must be emitted", retryEvents.any { it })
            assertArrayEquals("Reassembled file must be byte-for-byte identical", payload, finalFile.readBytes())
            assertFalse("Part file must be cleaned up after promotion", ResumableModelDownloader.partFileFor(tempDir, "qwen3_5_0_8b_vl").exists())
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testResumableDownloaderResumesAcrossSimulatedAppRestartAndRedirect() = runBlocking {
        val payload = buildSyntheticLitertPayload(262_144)
        val tempDir = Files.createTempDirectory("scanocr_dl_restart_").toFile()
        val modelId = "bodhan_indic_ocr"

        // Simulate a prior app session that crashed/was killed after writing 102,400 bytes to disk
        val partFile = ResumableModelDownloader.partFileFor(tempDir, modelId)
        val metaFile = ResumableModelDownloader.metaFileFor(tempDir, modelId)
        partFile.writeBytes(payload.copyOfRange(0, 102_400))

        val observedCdnRange = AtomicReference<String?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/resolve/main/model.litertlm") { ex ->
            ex.responseHeaders.add("Location", "/cdn/final_model.litertlm")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/cdn/final_model.litertlm") { ex ->
            val rangeHdr = ex.requestHeaders.getFirst("Range")
            observedCdnRange.set(rangeHdr)
            val start = rangeHdr?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
            val remaining = payload.size - start
            ex.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
            ex.sendResponseHeaders(206, remaining.toLong())
            ex.responseBody.write(payload, start, remaining)
            ex.responseBody.close()
        }
        server.start()

        try {
            val port = server.address.port
            val initialUrl = "http://127.0.0.1:$port/resolve/main/model.litertlm"
            metaFile.writeText("url=$initialUrl\ntotal=${payload.size}\n")

            val partial = ResumableModelDownloader.getPartialInfo(tempDir, modelId)
            assertNotNull(partial)
            assertEquals(102_400L, partial!!.bytesDownloaded)
            assertEquals(payload.size.toLong(), partial.expectedTotalBytes)
            assertTrue(partial.progressFraction in 0.38f..0.40f)

            val finalFile = File(tempDir, "resumed_model.litertlm")
            val outcome = ResumableModelDownloader.downloadResumable(
                downloadUrl = initialUrl,
                targetDir = tempDir,
                modelId = modelId,
                displayName = "Bodhan Test",
                finalFile = finalFile,
                validator = ::isSyntheticLitert,
                allowHttpForLocalTests = true,
                onProgress = {}
            )

            assertTrue("Expected Success across 302 redirect + resume, got $outcome", outcome is ResumableModelDownloader.Outcome.Success)
            assertEquals("CDN hop after 302 must receive exact Range header", "bytes=102400-", observedCdnRange.get())
            assertArrayEquals(payload, finalFile.readBytes())
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testResumableDownloaderHandles416AlreadyCompleteAndBlocksPlainHttpInProd() = runBlocking {
        val payload = buildSyntheticLitertPayload(131_072)
        val tempDir = Files.createTempDirectory("scanocr_dl_416_").toFile()
        val modelId = "already_done"

        // Block plain http:// when allowHttpForLocalTests = false
        val blocked = ResumableModelDownloader.downloadResumable(
            downloadUrl = "http://example.com/model.litertlm",
            targetDir = tempDir,
            modelId = modelId,
            displayName = "Insecure",
            finalFile = File(tempDir, "insecure.litertlm"),
            validator = ::isSyntheticLitert,
            allowHttpForLocalTests = false,
            onProgress = {}
        )
        assertTrue("Production mode must reject http:// URLs", blocked is ResumableModelDownloader.Outcome.Failed)

        // Pre-populate 100% of bytes in .part and return HTTP 416 with exact total
        val partFile = ResumableModelDownloader.partFileFor(tempDir, modelId)
        partFile.writeBytes(payload)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/done.litertlm") { ex ->
            ex.responseHeaders.add("Content-Range", "bytes */${payload.size}")
            ex.sendResponseHeaders(416, -1)
            ex.close()
        }
        server.start()
        try {
            val port = server.address.port
            val finalFile = File(tempDir, "done.litertlm")
            val outcome = ResumableModelDownloader.downloadResumable(
                downloadUrl = "http://127.0.0.1:$port/done.litertlm",
                targetDir = tempDir,
                modelId = modelId,
                displayName = "Done",
                finalFile = finalFile,
                validator = ::isSyntheticLitert,
                allowHttpForLocalTests = true,
                onProgress = {}
            )
            assertTrue("HTTP 416 matching local .part byte count should promote directly", outcome is ResumableModelDownloader.Outcome.Success)
            assertArrayEquals(payload, finalFile.readBytes())
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testBackgroundProcessingManagerTracksMultipleActiveDocumentsCleanly() {
        BackgroundProcessingManager.updateTask(null)
        assertTrue(BackgroundProcessingManager.activeTasks.value.isEmpty())

        val t1 = BackgroundProcessingTask(
            id = "doc_1",
            type = BackgroundTaskType.OCR,
            documentName = "Photo.pdf",
            targetFileName = "Photo_OCR.docx",
            currentPage = 3,
            totalPages = 24,
            statusMessage = "OCR page 3 of 24..."
        )
        val t2 = BackgroundProcessingTask(
            id = "doc_2",
            type = BackgroundTaskType.TRANSLATION,
            documentName = "Affidavit.docx",
            targetFileName = "Affidavit_Translated_EN.docx",
            currentPage = 1,
            totalPages = 5,
            statusMessage = "Translating page 1 of 5..."
        )
        BackgroundProcessingManager.updateTask(t1)
        BackgroundProcessingManager.updateTask(t2)
        assertEquals(2, BackgroundProcessingManager.activeTasks.value.size)

        // Complete t1; clearCompletedTasks() must clear completed t1 while preserving running t2!
        BackgroundProcessingManager.updateTask(t1.copy(isCompleted = true, currentPage = 24))
        BackgroundProcessingManager.clearCompletedTasks()
        assertEquals(1, BackgroundProcessingManager.activeTasks.value.size)
        assertEquals("doc_2", BackgroundProcessingManager.activeTasks.value.first().id)

        BackgroundProcessingManager.dismissTask("doc_2")
        assertTrue(BackgroundProcessingManager.activeTasks.value.isEmpty())
        assertNull(BackgroundProcessingManager.activeTask.value)
    }

    @Test
    fun testAllSevenAppModelUrlsAndRuntimeStatesAreValid() {
        assertEquals(5, AiModelType.entries.size)
        assertEquals(2, LayoutModelType.entries.size)
        assertEquals(72, LayoutModelType.DOCLAYOUT_YOLO.approxSizeMb)
        assertEquals(72, AiModelManager.DOCLAYOUT_YOLO_APPROX_SIZE_MB)
        assertEquals(107, LayoutModelType.BODHAN_INDIC_OCR.approxSizeMb)

        for (m in AiModelType.entries) {
            assertTrue("${m.displayName} must use HTTPS", m.downloadUrl.startsWith("https://"))
            assertTrue("${m.displayName} must point to resolve/main/", m.downloadUrl.contains("/resolve/main/"))
        }
        for (l in LayoutModelType.entries) {
            assertTrue("${l.displayName} must use HTTPS", l.downloadUrl.startsWith("https://"))
            assertTrue("${l.displayName} must point to resolve/main/", l.downloadUrl.contains("/resolve/main/"))
        }
        // Verify distinct lifecycle states for AI Hub Status Box
        assertTrue(AiModelRuntimeState.entries.containsAll(
            listOf(
                AiModelRuntimeState.LOADING,
                AiModelRuntimeState.LOADED_STANDBY,
                AiModelRuntimeState.ACTIVE,
                AiModelRuntimeState.INSTALLED_NOT_LOADED,
                AiModelRuntimeState.DOWNLOADING,
                AiModelRuntimeState.PAUSED_RESUMABLE
            )
        ))
    }

    @Test
    fun testIsPdfFileDetectsPdfByExtensionAndMagicHeaderBytes() {
        val tempDir = Files.createTempDirectory("scanocr_pdf_magic_").toFile()
        try {
            // Extensionless PDF file (common from Google Drive / WhatsApp / SAF document providers)
            val extlessPdf = File(tempDir, "1000019283")
            extlessPdf.writeBytes("%PDF-1.7\n1 0 obj\n<< /Type /Catalog >>\nendobj\n".toByteArray(Charsets.US_ASCII))
            assertTrue("Extensionless file with %PDF- header must be detected as PDF", DocumentImportService.isPdfFile(extlessPdf, "1000019283"))

            // DOCX zip archive must NOT be detected as PDF
            val docxFile = File(tempDir, "sample.docx")
            docxFile.writeBytes(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 0, 0, 0, 0))
            assertFalse("DOCX archive must not be detected as PDF", DocumentImportService.isPdfFile(docxFile, "sample.docx"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testExynosMaliDevicesRouteToStableCpuBackendWhileQualcommKeepsGpu() {
        // Samsung Galaxy S21 Ultra Exynos 2100 (SM-G998B, Mali-G78 MP14) MUST prefer CPU-only XNNPACK to prevent Mali OpenCL hangs
        assertTrue(
            "Samsung S21 Ultra Exynos 2100 (SM-G998B) must route to CPU-only backend",
            com.example.scanocr.ai.AiInferenceService.shouldPreferCpuOnlyBackend(
                hardware = "exynos2100",
                board = "exynos2100",
                socManufacturer = "Samsung",
                socModel = "s5e9840",
                model = "SM-G998B",
                product = "p3sxxx",
                fingerprint = "samsung/p3sxxx/p3s:14/UP1A.231005.007/G998BXXU:user/release-keys"
            )
        )
        // Google Pixel Tensor (Mali GPU) must also route to CPU-only
        assertTrue(
            com.example.scanocr.ai.AiInferenceService.shouldPreferCpuOnlyBackend(
                hardware = "cheetah",
                board = "gs201",
                socManufacturer = "Google",
                socModel = "Tensor G2",
                model = "Pixel 7 Pro",
                product = "cheetah",
                fingerprint = "google/cheetah/cheetah:14/UP1A:user/release-keys"
            )
        )
        // Qualcomm Snapdragon 888 S21 Ultra (SM-G998U, Adreno 660) keeps GPU acceleration!
        assertFalse(
            "Qualcomm Snapdragon S21 Ultra (SM-G998U) should keep GPU acceleration",
            com.example.scanocr.ai.AiInferenceService.shouldPreferCpuOnlyBackend(
                hardware = "qcom",
                board = "lahaina",
                socManufacturer = "Qualcomm",
                socModel = "SM8350",
                model = "SM-G998U",
                product = "p3qsq",
                fingerprint = "samsung/p3qsq/p3q:14/UP1A:user/release-keys"
            )
        )
    }

    @Test
    fun testEarlyStreamingLoopDetectorCatchesRunawayVlmLoopsWithoutFalsePositives() {
        assertTrue(
            "Must catch Qwen3.5 </think> loop immediately",
            com.example.scanocr.ai.AiInferenceService.detectEarlyLoopInStreamingText(
                "<think>\n</think>\n</think>\n</think>\n</think>"
            )
        )
        assertTrue(
            "Must catch single-digit runaway loop (FastVLM 111111...)",
            com.example.scanocr.ai.AiInferenceService.detectEarlyLoopInStreamingText(
                "22 - 4111 1111111111111111111111111"
            )
        )
        assertTrue(
            "Must catch escaped underscore loop (\\_\\_\\_...)",
            com.example.scanocr.ai.AiInferenceService.detectEarlyLoopInStreamingText(
                "\\_\\_\\_\\_\\_\\_\\_\\_\\_\\_\\_\\_\\_\\_\\_\\_"
            )
        )
        assertTrue(
            "Must catch repeated Hindi phrase loop",
            com.example.scanocr.ai.AiInferenceService.detectEarlyLoopInStreamingText(
                "आपके अनुभूति के लिए आपके अनुभूति के लिए आपके अनुभूति के लिए "
            )
        )
        assertFalse(
            "Must NOT flag normal Hindi legal text",
            com.example.scanocr.ai.AiInferenceService.detectEarlyLoopInStreamingText(
                "माननीय उच्च न्यायालय इलाहाबाद के समक्ष व्यवहार प्रकीर्ण याचिका संख्या 5240 वर्ष 2006"
            )
        )
    }

    @Test
    fun testQwen35EnablesThinkingToggleToPreventThinkTagLoops() {
        assertTrue(
            "Qwen3.5 0.8B VL must set supportsThinkingToggle=true so enableThinking=false is sent",
            AiModelType.QWEN3_5_0_8B_VL.supportsThinkingToggle
        )
    }

    @Test
    fun testOption1MaliGpuBackendPlannerRoutingAndProbeCache() {
        // 1. AUTO_SAFE keeps Exynos/Mali on CPU and Snapdragon Adreno on GPU
        assertEquals(
            com.example.scanocr.ai.AiGpuBackendPlanner.PlannedBackendRoute.CPU_ONLY,
            com.example.scanocr.ai.AiGpuBackendPlanner.decideBackendRoute(
                mode = com.example.scanocr.ai.AiGpuExecutionMode.AUTO_SAFE,
                isEmulator = false,
                isExynosOrMali = true,
                preferCpuVisionBackend = false,
                cachedMaliProbe = null
            )
        )
        assertEquals(
            com.example.scanocr.ai.AiGpuBackendPlanner.PlannedBackendRoute.FULL_GPU_VISION,
            com.example.scanocr.ai.AiGpuBackendPlanner.decideBackendRoute(
                mode = com.example.scanocr.ai.AiGpuExecutionMode.AUTO_SAFE,
                isEmulator = false,
                isExynosOrMali = false,
                preferCpuVisionBackend = false,
                cachedMaliProbe = null
            )
        )
        // 2. Option 1 (MALI_SPLIT_GPU_PROBED) routes Exynos/Mali to SPLIT_GPU_FP16_CPU_VISION_PROBED when uncached or passed
        assertEquals(
            com.example.scanocr.ai.AiGpuBackendPlanner.PlannedBackendRoute.SPLIT_GPU_FP16_CPU_VISION_PROBED,
            com.example.scanocr.ai.AiGpuBackendPlanner.decideBackendRoute(
                mode = com.example.scanocr.ai.AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED,
                isEmulator = false,
                isExynosOrMali = true,
                preferCpuVisionBackend = false,
                cachedMaliProbe = null
            )
        )
        val failedProbe = com.example.scanocr.ai.AiGpuProbeRecord(passed = false, latencyMs = 15_000L, detail = "timeout")
        // 3. Cached FAILED probe skips Mali GPU automatically on future launches unless bypassProbeCache=true
        assertEquals(
            com.example.scanocr.ai.AiGpuBackendPlanner.PlannedBackendRoute.CPU_ONLY,
            com.example.scanocr.ai.AiGpuBackendPlanner.decideBackendRoute(
                mode = com.example.scanocr.ai.AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED,
                isEmulator = false,
                isExynosOrMali = true,
                preferCpuVisionBackend = false,
                cachedMaliProbe = failedProbe,
                bypassProbeCache = false
            )
        )
        assertEquals(
            com.example.scanocr.ai.AiGpuBackendPlanner.PlannedBackendRoute.SPLIT_GPU_FP16_CPU_VISION_PROBED,
            com.example.scanocr.ai.AiGpuBackendPlanner.decideBackendRoute(
                mode = com.example.scanocr.ai.AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED,
                isEmulator = false,
                isExynosOrMali = true,
                preferCpuVisionBackend = false,
                cachedMaliProbe = failedProbe,
                bypassProbeCache = true
            )
        )
        // 4. Emulators and FORCE_CPU always resolve to CPU_ONLY
        assertEquals(
            com.example.scanocr.ai.AiGpuBackendPlanner.PlannedBackendRoute.CPU_ONLY,
            com.example.scanocr.ai.AiGpuBackendPlanner.decideBackendRoute(
                mode = com.example.scanocr.ai.AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED,
                isEmulator = true,
                isExynosOrMali = true,
                preferCpuVisionBackend = false,
                cachedMaliProbe = null
            )
        )
        assertEquals(
            com.example.scanocr.ai.AiGpuBackendPlanner.PlannedBackendRoute.CPU_ONLY,
            com.example.scanocr.ai.AiGpuBackendPlanner.decideBackendRoute(
                mode = com.example.scanocr.ai.AiGpuExecutionMode.FORCE_CPU,
                isEmulator = false,
                isExynosOrMali = false,
                preferCpuVisionBackend = false,
                cachedMaliProbe = null
            )
        )
    }

    @Test
    fun testGpuExecutionModeAndThroughputBenchmarkJson() {
        for (mode in com.example.scanocr.ai.AiGpuExecutionMode.entries) {
            assertEquals(mode, com.example.scanocr.ai.AiGpuExecutionMode.fromId(mode.id))
        }
        assertEquals(
            com.example.scanocr.ai.AiGpuExecutionMode.AUTO_SAFE,
            com.example.scanocr.ai.AiGpuExecutionMode.fromId("unknown_mode")
        )
        val key = com.example.scanocr.ai.AiGpuBackendPlanner.probeCacheKey(
            "samsung/p3sxxx/p3s:14/UP1A:user/release-keys",
            "qwen2_vl_2b",
            1783808000L
        )
        assertTrue(key.startsWith("probe_samsung_p3sxxx"))
        assertTrue(key.endsWith("_qwen2_vl_2b_1783808000"))

        val bench = com.example.scanocr.ai.AiThroughputBenchmarkResult(
            runtimeName = "LiteRT-LM 0.19.1",
            backendLabel = "Mali Split GPU (FP16) + CPU Vision",
            modelDisplayName = "Qwen2-VL 2B",
            isMultimodal = true,
            initTimeSec = 2.41,
            ttftSec = 0.85,
            prefillTokens = 128,
            decodeTokens = 64,
            prefillTokPerSec = 150.59,
            decodeTokPerSec = 18.42,
            wallTimeMs = 4320L,
            outputPreview = "Hon'ble \"another\" judge"
        )
        val json = bench.toCompactJson()
        assertTrue(json.contains("\"decodeTokPerSec\":18.42"))
        assertTrue(json.contains("\"prefillTokPerSec\":150.59"))
        assertTrue(json.contains("Hon'ble \\\"another\\\" judge"))
        assertTrue(json.contains("\"error\":null"))
    }
}
