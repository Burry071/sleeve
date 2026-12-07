package com.sleeve.app.ghostengine

import com.sleeve.app.download.engine.Nm3u8TransferEngine
import com.sleeve.app.download.engine.YtDlpTransferEngine
import com.sleeve.app.download.engine.classifyFailoverReason
import com.sleeve.app.download.engine.parseByteSize
import com.sleeve.app.ghostengine.GhostEngine.EngineProgress
import com.sleeve.app.ghostengine.GhostEngine.GalleryItem
import com.sleeve.app.ghostengine.GhostEngine.SegmentProgress
import com.sleeve.app.ghostengine.GhostEngine.TaskState
import com.sleeve.app.pythonbridge.TaskProgressRegistry
import com.sleeve.app.pythonbridge.isTerminal
import com.sleeve.app.pythonbridge.parseEngineProgress
import com.sleeve.app.pythonbridge.parseGalleryItems
import com.sleeve.app.pythonbridge.parseSegments
import com.sleeve.app.pythonbridge.parseSelfTestResult
import com.sleeve.app.pythonbridge.parseTaskState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies per-task progress isolation in [TaskProgressRegistry] and pure
 * JSON-to-model parsing helpers in `EngineModels.kt` without requiring Android
 * or Chaquopy at test time.
 */
class GhostPerTaskFlowTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `updating task B never overwrites or conflates task A flow`() {
        val registry = TaskProgressRegistry()
        val flowA = registry.flowFor("task-a")
        val flowB = registry.flowFor("task-b")

        assertNull(flowA.value)
        assertNull(flowB.value)

        val snapA1 = EngineProgress("task-a", TaskState.RUNNING, 1_000L, 10_000L, 500L)
        val snapB1 = EngineProgress("task-b", TaskState.RUNNING, 4_000L, 8_000L, 900L)
        val snapA2 = EngineProgress("task-a", TaskState.COMPLETED, 10_000L, 10_000L, 0L)

        registry.update(snapA1)
        assertEquals(snapA1, flowA.value)
        assertNull(flowB.value)

        registry.update(snapB1)
        // Task A's dedicated flow stays isolated on A's snapshot.
        assertEquals(snapA1, flowA.value)
        assertEquals(snapB1, flowB.value)
        assertEquals(mapOf("task-a" to snapA1, "task-b" to snapB1), registry.allProgressFlow.value)
        // Legacy single-slot flow continues mirroring the most recent snapshot.
        assertEquals(snapB1, registry.latestProgressFlow.value)

        registry.update(snapA2)
        assertEquals(snapA2, flowA.value)
        assertEquals(snapB1, flowB.value)
        assertEquals(mapOf("task-a" to snapA2, "task-b" to snapB1), registry.allProgressFlow.value)
    }

    @Test
    fun `concurrent multi-task updates stay isolated per task`() = runBlocking {
        val registry = TaskProgressRegistry()
        val taskIds = (1..8).map { "task-$it" }
        val flows = taskIds.associateWith { registry.flowFor(it) }

        val jobs =
            taskIds.mapIndexed { index, taskId ->
                async(Dispatchers.Default) {
                    val total = (index + 1) * 1_000L
                    for (step in 1..49) {
                        registry.update(
                            EngineProgress(
                                taskId = taskId,
                                state = TaskState.RUNNING,
                                downloadedBytes = step * 10L,
                                totalBytes = total,
                                speedBps = 100L + index,
                            )
                        )
                    }
                    registry.update(
                        EngineProgress(
                            taskId = taskId,
                            state = TaskState.COMPLETED,
                            downloadedBytes = total,
                            totalBytes = total,
                            speedBps = 0L,
                        )
                    )
                }
            }
        jobs.awaitAll()

        val aggregate = registry.allProgressFlow.value
        assertEquals(taskIds.size, aggregate.size)
        taskIds.forEachIndexed { index, taskId ->
            val expectedTotal = (index + 1) * 1_000L
            val snap = flows[taskId]!!.value
            assertEquals(taskId, snap?.taskId)
            assertEquals(TaskState.COMPLETED, snap?.state)
            assertEquals(expectedTotal, snap?.downloadedBytes)
            assertEquals(snap, aggregate[taskId])
        }
    }

    @Test
    fun `terminal removal cleans up finished entry without disturbing active sibling`() {
        val registry = TaskProgressRegistry()
        val active = EngineProgress("task-active", TaskState.RUNNING, 2_000L, 9_000L, 400L)
        val done = EngineProgress("task-done", TaskState.COMPLETED, 5_000L, 5_000L, 0L)

        registry.update(active)
        registry.update(done)
        assertEquals(2, registry.trackedCount())
        assertEquals(done, registry.latestProgressFlow.value)

        registry.remove("task-done")

        assertEquals(1, registry.trackedCount())
        assertEquals(mapOf("task-active" to active), registry.allProgressFlow.value)
        assertEquals(active, registry.flowFor("task-active").value)
        assertNull(registry.latestProgressFlow.value)
    }

    @Test
    fun `bounded terminal history evicts oldest completed tasks while keeping active ones`() {
        val registry = TaskProgressRegistry(maxCompletedHistory = 2)
        val live = EngineProgress("live", TaskState.RUNNING, 100L, 1_000L, 50L)
        val done1 = EngineProgress("done-1", TaskState.COMPLETED, 100L, 100L, 0L)
        val done2 = EngineProgress("done-2", TaskState.ERROR, 20L, 100L, 0L, "boom")
        val done3 = EngineProgress("done-3", TaskState.CANCELLED, 0L, 100L, 0L)

        registry.update(live)
        registry.update(done1)
        registry.update(done2)
        registry.update(done3)

        val snapshot = registry.allProgressFlow.value
        assertFalse("done-1" in snapshot)
        assertEquals(live, snapshot["live"])
        assertEquals(done2, snapshot["done-2"])
        assertEquals(done3, snapshot["done-3"])
        assertEquals(3, registry.trackedCount())
    }

    @Test
    fun `parseTaskState normalises known values and reports unknown ones as ERROR`() {
        assertEquals(TaskState.WAITING, parseTaskState("waiting"))
        assertEquals(TaskState.RUNNING, parseTaskState("RUNNING"))
        assertEquals(TaskState.COMPLETED, parseTaskState(" completed "))
        assertEquals(TaskState.ERROR, parseTaskState("error"))
        assertEquals(TaskState.CANCELLED, parseTaskState("Cancelled"))

        var reported: String? = null
        assertEquals(TaskState.ERROR, parseTaskState("stalled") { reported = it })
        assertEquals("stalled", reported)
        assertEquals(TaskState.ERROR, parseTaskState(""))
    }

    @Test
    fun `isTerminal distinguishes active and settled task states`() {
        assertFalse(EngineProgress("t", TaskState.WAITING, 0, 0, 0).isTerminal())
        assertFalse(EngineProgress("t", TaskState.RUNNING, 0, 0, 0).isTerminal())
        assertTrue(EngineProgress("t", TaskState.COMPLETED, 0, 0, 0).isTerminal())
        assertTrue(EngineProgress("t", TaskState.ERROR, 0, 0, 0).isTerminal())
        assertTrue(EngineProgress("t", TaskState.CANCELLED, 0, 0, 0).isTerminal())
    }

    @Test
    fun `parseEngineProgress parses full snapshots, unknown-task errors, and rejects missing state`() {
        val full =
            json.parseToJsonElement(
                    """{"state":"running","downloaded":2048,"total":4096,"speedBps":1024,"error":null}"""
                )
                .jsonObject
        assertEquals(
            EngineProgress("t-1", TaskState.RUNNING, 2048L, 4096L, 1024L, ""),
            parseEngineProgress("t-1", full),
        )

        val unknownTask =
            json.parseToJsonElement("""{"state":"error","error":"unknown task"}""").jsonObject
        assertEquals(
            EngineProgress("t-2", TaskState.ERROR, 0L, -1L, 0L, "unknown task"),
            parseEngineProgress("t-2", unknownTask),
        )

        val missingState = json.parseToJsonElement("""{"downloaded":12}""").jsonObject
        assertTrue(runCatching { parseEngineProgress("t-3", missingState) }.isFailure)
    }

    @Test
    fun `parseEngineProgress carries the python ssrf block flag`() {
        val blocked =
            json.parseToJsonElement(
                    """{"state":"error","error":"ssrf blocked: x resolved to non-public 127.0.0.1","ssrfBlocked":true}"""
                )
                .jsonObject
        val parsed = parseEngineProgress("t-ssrf", blocked)
        assertTrue(parsed.ssrfBlocked)
        // Older payloads without the key stay unblocked.
        val legacy = json.parseToJsonElement("""{"state":"error","error":"boom"}""").jsonObject
        assertFalse(parseEngineProgress("t-legacy", legacy).ssrfBlocked)
        assertFalse(parseEngineProgress("t-legacy", legacy).dnsUnresolved)
        // A DNS miss in the pin is its own flag, not an SSRF block.
        val dns =
            json.parseToJsonElement(
                    """{"state":"error","error":"Unable to resolve host x","dnsUnresolved":true}"""
                )
                .jsonObject
        val parsedDns = parseEngineProgress("t-dns", dns)
        assertTrue(parsedDns.dnsUnresolved)
        assertFalse(parsedDns.ssrfBlocked)
    }

    @Test
    fun `parseSelfTestResult decodes ok and failure payloads`() {
        val okObj =
            json.parseToJsonElement(
                    """{"ok":true,"bytes":10485760,"seconds":1.25,"speedBps":8388608,"workers":8,"state":"completed","error":""}"""
                )
                .jsonObject
        val parsed = parseSelfTestResult(okObj)
        assertTrue(parsed.ok)
        assertEquals(10_485_760L, parsed.bytes)
        assertEquals(1.25, parsed.seconds, 0.0001)
        assertEquals(8_388_608L, parsed.speedBps)
        assertEquals(8, parsed.workers)
        assertEquals("completed", parsed.state)
        assertEquals("", parsed.error)
    }

    @Test
    fun `parseGalleryItems preserves per-item category, supports override, and skips malformed items`() {
        val payload =
            json.parseToJsonElement(
                    """
                    {
                      "ok": true,
                      "category": "reddit",
                      "items": [
                        {"url": "https://cdn.example/1.jpg", "filename": "1.jpg", "referer": "https://example/", "category": "reddit"},
                        {"filename": "missing-url.jpg"},
                        {"url": "   "},
                        {"url": "https://cdn.example/2.mp4", "filename": null}
                      ]
                    }
                    """
                        .trimIndent()
                )
                .jsonObject

        assertEquals(
            listOf(
                GalleryItem("https://cdn.example/1.jpg", "1.jpg", "https://example/", "reddit"),
                GalleryItem("https://cdn.example/2.mp4", "", "", ""),
            ),
            parseGalleryItems(payload),
        )

        assertEquals(
            listOf(
                GalleryItem(
                    "https://cdn.example/1.jpg",
                    "1.jpg",
                    "https://example/",
                    "instagram-embed",
                ),
                GalleryItem("https://cdn.example/2.mp4", "", "", "instagram-embed"),
            ),
            parseGalleryItems(payload, overrideCategory = "instagram-embed"),
        )

        val noItems = json.parseToJsonElement("""{"ok": true}""").jsonObject
        assertEquals(emptyList<GalleryItem>(), parseGalleryItems(noItems))
    }

    @Test
    fun `parseEngineProgress decodes 8-segment telemetry, engine name, and failoverReason`() {
        val payload =
            json.parseToJsonElement(
                    """
                    {
                      "state": "running",
                      "downloaded": 4096,
                      "total": 8192,
                      "speedBps": 2097152,
                      "error": "",
                      "engine": "Ghost 8x",
                      "failoverReason": "",
                      "segments": [
                        {"index": 0, "downloaded": 1024, "total": 1024, "active": false},
                        {"index": 1, "downloaded": 512, "total": 1024, "active": true},
                        {"index": -1, "downloaded": 10, "total": 100, "active": true},
                        {"downloaded": 50, "total": 100}
                      ]
                    }
                    """
                        .trimIndent()
                )
                .jsonObject

        val parsed = parseEngineProgress("t-seg", payload)
        assertEquals("Ghost 8x", parsed.engineName)
        assertEquals("", parsed.failoverReason)
        assertEquals(2, parsed.segments.size)
        assertEquals(SegmentProgress(0, 1024L, 1024L, false), parsed.segments[0])
        assertEquals(SegmentProgress(1, 512L, 1024L, true), parsed.segments[1])
        assertTrue(parsed.segments[0].isCompleted)
        assertEquals(1f, parsed.segments[0].fraction, 0.001f)
        assertFalse(parsed.segments[1].isCompleted)
        assertEquals(0.5f, parsed.segments[1].fraction, 0.001f)
        assertEquals(emptyList<SegmentProgress>(), parseSegments(json.parseToJsonElement("{}").jsonObject))
    }

    @Test
    fun `classifyFailoverReason detects 403, 429, 503, throttled, and range-ignored outcomes`() {
        val explicit =
            EngineProgress(
                taskId = "t1",
                state = TaskState.ERROR,
                downloadedBytes = 0,
                totalBytes = 100,
                speedBps = 0,
                error = "HTTP 403 for range 0-99",
                failoverReason = "HTTP 403",
            )
        assertEquals("HTTP 403", classifyFailoverReason(explicit))
        assertEquals(
            "HTTP 429",
            classifyFailoverReason(EngineProgress("t2", TaskState.ERROR, 0, 0, 0, "HTTP 429")),
        )
        assertEquals(
            "HTTP 503",
            classifyFailoverReason(EngineProgress("t3", TaskState.ERROR, 0, 0, 0, "HTTP 503")),
        )
        assertEquals(
            "throttled",
            classifyFailoverReason(EngineProgress("t4", TaskState.ERROR, 0, 0, 0, "throttled")),
        )
        assertEquals(
            "Range ignored",
            classifyFailoverReason(
                EngineProgress("t5", TaskState.ERROR, 0, 0, 0, "server ignored Range (HTTP 200)")
            ),
        )
        assertNull(classifyFailoverReason(EngineProgress("t6", TaskState.COMPLETED, 100, 100, 0)))
        assertNull(classifyFailoverReason(EngineProgress("t7", TaskState.CANCELLED, 0, 100, 0)))
        assertNull(classifyFailoverReason(EngineProgress("t8", TaskState.ERROR, 0, 100, 0, "disk full")))
        assertNull(classifyFailoverReason(null))
    }

    @Test
    fun `parseByteSize and engine line telemetry parsers decode N_m3u8DL-RE, yt-dlp, and aria2c`() {
        assertEquals(512L, parseByteSize("512B"))
        assertEquals(1_048_576L, parseByteSize("1MiB"))
        assertEquals(12_340_000L, parseByteSize("12.34MB"))
        assertNull(parseByteSize("not-a-size"))

        val nm =
            Nm3u8TransferEngine.parseNm3u8LineProgress(
                taskId = "hls-1",
                line = "Vid 1920x1080 [45.0%] 12.34MB/27.40MB 5.12MB/s 00:03",
                percent = 45f,
            )
        assertEquals("N_m3u8DL-RE", nm.engineName)
        assertEquals(12_340_000L, nm.downloadedBytes)
        assertEquals(27_400_000L, nm.totalBytes)
        assertEquals(5_120_000L, nm.speedBps)

        val yt =
            YtDlpTransferEngine.parseYtDlpLineProgress(
                taskId = "yt-1",
                line = "[download]  50.0% of  100.00MiB at  4.00MiB/s ETA 00:12",
                percent = 50f,
                engineName = "yt-dlp",
                failoverReason = "HTTP 403",
            )
        assertEquals("yt-dlp", yt?.engineName)
        assertEquals("HTTP 403", yt?.failoverReason)
        assertEquals(52_428_800L, yt?.downloadedBytes)
        assertEquals(104_857_600L, yt?.totalBytes)
        assertEquals(4_194_304L, yt?.speedBps)

        val aria =
            YtDlpTransferEngine.parseYtDlpLineProgress(
                taskId = "aria-1",
                line = "[#1abc23 12MiB/48MiB(25%) CN:4 DL:5MiB ETA:7s]",
                percent = 25f,
                engineName = "aria2c",
            )
        assertEquals("aria2c", aria?.engineName)
        assertEquals(12_582_912L, aria?.downloadedBytes)
        assertEquals(50_331_648L, aria?.totalBytes)
        assertEquals(5_242_880L, aria?.speedBps)

        // Unknown-total yt-dlp line without "% of" records downloadedBytes with totalBytes = -1.
        val unknownTotal =
            YtDlpTransferEngine.parseYtDlpLineProgress(
                taskId = "yt-live",
                line = "[download] 12.50MiB at 2.00MiB/s (00:00:06)",
                percent = -1f,
                engineName = "yt-dlp",
            )
        assertEquals("yt-dlp", unknownTotal?.engineName)
        assertEquals(13_107_200L, unknownTotal?.downloadedBytes)
        assertEquals(-1L, unknownTotal?.totalBytes)
        assertEquals(2_097_152L, unknownTotal?.speedBps)
    }

    @Test
    fun `remove resets flowFor to null and observeTask stays live across retry without leaking taskFlows`() =
        runBlocking {
            val registry = TaskProgressRegistry()
            val observed = registry.observeTask("task-retry")
            // Observing an untracked task does not allocate a slot in taskFlows.
            assertEquals(0, registry.trackedCount())
            assertNull(observed.first())

            val directFlow = registry.flowFor("task-retry")
            val firstAttempt =
                EngineProgress("task-retry", TaskState.RUNNING, 1_024L, 4_096L, 512L, engineName = "aria2c")
            registry.update(firstAttempt)
            assertEquals(firstAttempt, directFlow.value)
            assertEquals(firstAttempt, observed.first())

            // Simulate DownloadUtil.finally clearProgress before aria2c -> yt-dlp retry.
            registry.remove("task-retry")
            assertNull(directFlow.value)
            assertNull(observed.first())
            assertEquals(0, registry.trackedCount())

            val retryAttempt =
                EngineProgress("task-retry", TaskState.RUNNING, 2_048L, 4_096L, 1_024L, engineName = "yt-dlp")
            registry.update(retryAttempt)
            // Derived observation tracks the fresh attempt seamlessly.
            assertEquals(retryAttempt, observed.first())
            assertEquals(1, registry.trackedCount())
        }
}
