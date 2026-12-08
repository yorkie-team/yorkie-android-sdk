package dev.yorkie.core

import android.util.Base64
import com.connectrpc.ResponseMessage
import dev.yorkie.api.v1.DetachDocumentResponse
import dev.yorkie.core.MockYorkieService.Companion.TEST_KEY
import dev.yorkie.document.Document
import dev.yorkie.util.YorkieException
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Pins the flush a keepalive deactivate performs before `DeactivateClient` (JS `d906844c4`,
 * #1572), adapted to Android: `DeactivateClient` carries no change pack and the server refuses
 * a detach that lands after it, so documents holding unpushed operations are detached first.
 */
class KeepaliveDeactivateTest {

    @Before
    fun setUp() {
        mockkStatic(Base64::class)
        every { Base64.encodeToString(any(), any()) } answers {
            java.util.Base64.getEncoder().encodeToString(firstArg<ByteArray>())
        }
        every { Base64.decode(any<String>(), any()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>())
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Base64::class)
    }

    private class Recorder(val service: MockYorkieService) {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val detachedChangeCounts: MutableMap<String, Int> =
            Collections.synchronizedMap(mutableMapOf())

        /** Wall-clock millis at which each event in [events] was recorded. */
        val eventTimes: MutableList<Long> = Collections.synchronizedList(mutableListOf())

        /** Suspends a detach before it answers (simulates a slow or hung server). */
        var detachDelayMs: Long = 0L

        /** Answers every detach with this failure instead of success, when set. */
        var detachFailure: ResponseMessage<DetachDocumentResponse>? = null

        private fun record(event: String) {
            events += event
            eventTimes += System.currentTimeMillis()
        }

        init {
            service.detachDocumentHook = { request ->
                record("detach:${request.changePack.documentKey}")
                detachedChangeCounts[request.changePack.documentKey] =
                    request.changePack.changesCount
                if (detachDelayMs > 0) delay(detachDelayMs)
                detachFailure
            }
            service.deactivateClientHook = {
                record("deactivate")
                null
            }
        }
    }

    private suspend fun attached(
        service: MockYorkieService,
        vararg keys: String,
    ): Pair<Client, List<Document>> {
        val client = Client(
            host = "0.0.0.0",
            options = Client.Options(key = TEST_KEY, apiKey = TEST_KEY),
        )
        client.service = service
        client.activateAsync().await()
        val documents = keys.map { key ->
            Document(key).also {
                client.attachDocument(
                    it,
                    syncMode = Client.SyncMode.Manual,
                    disablePresence = true,
                ).await()
            }
        }
        return client to documents
    }

    private val keepalive = Client.DeactivateOptions(keepalive = true)

    @Test
    fun `a keepalive deactivate detaches every document first, carrying the changes`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            val (client, docs) = attached(recorder.service, "ka-dirty", "ka-clean")
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()

            val result = client.deactivateAsync(keepalive).await()

            assertTrue(result.isSuccess)
            // Every document leaves (the detaches run concurrently, so only the order of
            // DeactivateClient after all of them is deterministic).
            assertEquals(
                setOf("detach:ka-dirty", "detach:ka-clean"),
                recorder.events.dropLast(1).toSet(),
            )
            assertEquals("deactivate", recorder.events.last())
            assertEquals(3, recorder.events.size)
            assertEquals(1, recorder.detachedChangeCounts["ka-dirty"])

            client.close()
        }
    }

    @Test
    fun `a keepalive deactivate with nothing to send goes out alone`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            val (client, _) = attached(recorder.service, "ka-nothing")

            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("deactivate"), recorder.events)
            client.close()
        }
    }

    @Test
    fun `presence-only local changes do not trigger the flush`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            val client = Client(
                host = "0.0.0.0",
                options = Client.Options(key = TEST_KEY, apiKey = TEST_KEY),
            )
            client.service = recorder.service
            client.activateAsync().await()
            val document = Document("ka-presence-only")
            client.attachDocument(document, syncMode = Client.SyncMode.Manual).await()
            document.updateAsync { _, presence -> presence.put(mapOf("a" to "b")) }.await()
            assertTrue(document.hasLocalChanges())

            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("deactivate"), recorder.events)
            client.close()
        }
    }

    @Test
    fun `a plain deactivate never flushes`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            val (client, docs) = attached(recorder.service, "ka-plain")
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()

            assertTrue(client.deactivateAsync().await().isSuccess)

            assertEquals(listOf("deactivate"), recorder.events)
            client.close()
        }
    }

    @Test
    fun `a document whose push the server refused is left to DeactivateClient`() = runTest {
        runBlocking {
            val service = MockYorkieService()
            val recorder = Recorder(service)
            val (client, docs) = attached(service, "ka-refused")
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()
            service.writeRejectedPushPullKeys["ka-refused"] =
                YorkieException.Code.ErrDocumentSizeExceedsLimit
            // An explicit sync (not the loop) is refused: the mark must still be recorded.
            // Awaiting the explicit sync is the synchronization point: the refusal is
            // recorded before its result resolves.
            assertTrue(client.syncAsync(docs[0]).await().isFailure)
            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("deactivate"), recorder.events)
            client.close()
        }
    }

    @Test
    fun `DeactivateClient waits for a slow flushing detach`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            recorder.detachDelayMs = 400
            val (client, docs) = attached(recorder.service, "ka-slow")
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()

            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("detach:ka-slow", "deactivate"), recorder.events)
            val waited = recorder.eventTimes[1] - recorder.eventTimes[0]
            assertTrue(waited >= 350, "DeactivateClient went out ${waited}ms after the detach")
            client.close()
        }
    }

    @Test
    fun `DeactivateClient goes out once the flush bound passes on a hung detach`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            recorder.detachDelayMs = 5_000
            val (client, docs) = attached(recorder.service, "ka-hung")
            client.keepaliveFlushTimeoutMs = 300
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()

            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("detach:ka-hung", "deactivate"), recorder.events)
            val waited = recorder.eventTimes[1] - recorder.eventTimes[0]
            assertTrue(waited in 250..3_000, "bounded wait, was ${waited}ms")
            client.close()
        }
    }

    @Test
    fun `DeactivateClient is still sent when a flushing detach fails with a 401`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            recorder.detachFailure = ResponseMessage.Failure(
                cause = unauthenticatedConnectException(),
                headers = emptyMap(),
                trailers = emptyMap(),
            )
            val (client, docs) = attached(recorder.service, "ka-401")
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()

            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("detach:ka-401", "deactivate"), recorder.events)
            client.close()
        }
    }
}
