package io.github.mangi.eta.agent.videogen

import android.content.Context
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GeneratedVideoStoreTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        GeneratedVideoStore.clearAll(context)
    }

    @After
    fun tearDown() {
        GeneratedVideoStore.clearAll(context)
    }

    @Test
    fun saveLoadFindDeleteClearAndSessionTracking() {
        val temp = GeneratedVideoStore.createTempFile(context)
        temp.writeBytes(ByteArray(2048) { (it % 251).toByte() })

        val record = GeneratedVideoStore.saveStagedVideo(
            context = context,
            input = GeneratedVideoStagedInput(
                tempFile = temp,
                mimeType = "video/mp4",
                prompt = "cinematic mountain sunrise",
                action = "generate",
                backend = "gflow_mcp",
                model = "omni-1.2",
                aspectRatio = "16:9",
                resolution = "720p",
                remoteMediaId = "flow-vid-uuid-1",
                remoteProjectId = "flow-proj-1",
                remotePath = "D:\\AI\\gflow-cli\\output\\videos\\clip1.mp4",
                creditsSpent = 20,
            ),
            sessionKey = "conv-alpha",
        )

        assertTrue(record.id.startsWith("vid_"))
        assertFalse("Temp file should have been moved atomically", temp.exists())
        val savedFile = File(record.filePath)
        assertTrue(savedFile.isFile)
        assertEquals(2048L, record.bytes)
        assertEquals("flow-vid-uuid-1", record.remoteMediaId)
        assertEquals("flow-proj-1", record.remoteProjectId)
        assertEquals(20, record.creditsSpent)
        assertTrue(GeneratedVideoStore.isManagedGeneratedFile(context, savedFile))
        assertEquals(record.id, GeneratedVideoStore.latestGeneratedId("conv-alpha"))

        val loaded = GeneratedVideoStore.loadAll(context)
        assertEquals(1, loaded.size)
        assertEquals(record.id, loaded[0].id)
        assertEquals(record.remoteMediaId, GeneratedVideoStore.findById(context, record.id)?.remoteMediaId)
        assertEquals(2048L, GeneratedVideoStore.totalStorageBytes(context))

        // 外部私有文件不能通过 isManagedGeneratedFile 校验。
        val outside = File(context.filesDir, "outside_secret.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertFalse(GeneratedVideoStore.isManagedGeneratedFile(context, outside))
        outside.delete()

        assertTrue(GeneratedVideoStore.deleteById(context, record.id))
        assertFalse(savedFile.exists())
        assertNull(GeneratedVideoStore.findById(context, record.id))
        assertNull(GeneratedVideoStore.latestGeneratedId("conv-alpha"))
    }

    @Test
    fun beforeCommitCancellationRollsBackTempFileWithoutPollutingIndex() {
        val temp = GeneratedVideoStore.createTempFile(context)
        temp.writeBytes(ByteArray(512) { 7 })

        val error = runCatching {
            GeneratedVideoStore.saveStagedVideo(
                context = context,
                input = GeneratedVideoStagedInput(
                    tempFile = temp,
                    mimeType = "video/mp4",
                    prompt = "aborted",
                    action = "generate",
                    backend = "gflow_mcp",
                    model = "omni-1.2",
                ),
                beforeCommit = { throw IllegalStateException("cancelled") },
            )
        }.exceptionOrNull()

        assertNotNull(error)
        assertFalse("Temp file should be cleaned on rollback", temp.exists())
        assertTrue(GeneratedVideoStore.loadAll(context).isEmpty())
    }

    @Test
    fun activityPayloadRoundTripAndInitialFromArguments() {
        val initial = GeneratedVideoActivityPayload.initialFromArguments(
            """{"action":"chain","prompts":["first shot","second shot"],"aspect_ratio":"9:16","duration":6,"resolution":"720p","model":"omni-1.2"}""",
        )
        assertNotNull(initial)
        assertEquals("chain", initial!!.action)
        assertEquals("first shot → second shot", initial.prompt)
        assertEquals("9:16", initial.aspectRatio)
        assertEquals(6, initial.durationSec)
        assertEquals(2, initial.totalLinks)
        assertEquals("running", initial.status)

        val completed = initial.copy(
            status = "completed",
            creditsSpent = 40,
            completedLinks = 2,
            videos = listOf(
                GeneratedVideoActivityPayload.GeneratedVideoItem(
                    id = "vid_1",
                    filePath = "/files/generated_videos/vid_1.mp4",
                    width = 1280,
                    height = 720,
                    durationMs = 12_000L,
                    bytes = 4_000_000L,
                    remoteMediaId = "flow-1",
                ),
            ),
        )
        val decoded = GeneratedVideoActivityPayload.decode(completed.encode())
        assertEquals(completed, decoded)
    }
}
