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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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

    /** Every [Document] a test creates; closed after the client's teardown. */
    private val createdDocuments = mutableListOf<Document>()

    @After
    fun tearDown() {
        createdDocuments.forEach { it.close() }
        createdDocuments.clear()
        unmockkStatic(Base64::class)
    }

    private fun newDocument(key: String): Document = Document(key).also { createdDocuments += it }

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
        docStore: DocStore? = null,
        syncMode: Client.SyncMode = Client.SyncMode.Manual,
    ): Pair<Client, List<Document>> {
        val client = Client(
            host = "0.0.0.0",
            options = Client.Options(key = TEST_KEY, apiKey = TEST_KEY, docStore = docStore),
        )
        client.service = service
        client.activateAsync().await()
        val documents = keys.map { key ->
            newDocument(key).also {
                client.attachDocument(
                    it,
                    syncMode = syncMode,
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
            val document = newDocument("ka-presence-only")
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

    /**
     * A [DocStore] over a [MemoryDocStore] that can fail its reads (the "latched off" case: the
     * client attaches fresh and never persists this session) or its appends (the first one
     * poisons the key's persist state).
     */
    private class FaultyDocStore(
        private val failLoad: Boolean = false,
        private val failAppend: Boolean = false,
        private val inner: DocStore = MemoryDocStore(),
    ) : DocStore {
        override suspend fun load(docKey: String): StoredDoc? {
            if (failLoad) throw java.io.IOException("store backend unavailable")
            return inner.load(docKey)
        }

        override suspend fun saveSnapshot(docKey: String, bytes: ByteArray) =
            inner.saveSnapshot(docKey, bytes)

        override suspend fun appendChange(docKey: String, change: StoredChange) {
            if (failAppend) throw java.io.IOException("append failed")
            inner.appendChange(docKey, change)
        }

        override suspend fun saveMeta(docKey: String, bytes: ByteArray) =
            inner.saveMeta(docKey, bytes)

        override suspend fun remove(docKey: String) = inner.remove(docKey)
    }

    private suspend fun <T> awaitCondition(block: () -> T?): T {
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            block()?.let { return it }
            check(System.currentTimeMillis() < deadline) { "condition not met within 5000ms" }
            withContext(Dispatchers.Default) { delay(20) }
        }
    }

    /** Reads the [Attachment] out of the client's private `attachments` map (as ResyncTest). */
    @Suppress("UNCHECKED_CAST")
    private fun Client.attachmentFor(documentKey: String): Attachment<out Attachable> {
        val field = Client::class.java.getDeclaredField("attachments")
        field.isAccessible = true
        return (field.get(this) as Map<String, Attachment<out Attachable>>).getValue(documentKey)
    }

    private fun storeKeyFor(docKey: String) = "$TEST_KEY/$TEST_KEY/$docKey"

    @Test
    fun `a document the offline store holds durably is left alone`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            val (client, docs) = attached(
                recorder.service,
                "ka-store-backed",
                docStore = FaultyDocStore(),
            )
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()
            assertEquals(false, client.persistStates[storeKeyFor("ka-store-backed")]?.poisoned)

            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("deactivate"), recorder.events)
            client.close()
        }
    }

    @Test
    fun `a document whose store is latched off is flushed`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            val (client, docs) = attached(
                recorder.service,
                "ka-store-latched",
                docStore = FaultyDocStore(failLoad = true),
            )
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()
            assertTrue(
                client.persistStates.isEmpty(),
                "an unreadable store never persists this session",
            )

            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("detach:ka-store-latched", "deactivate"), recorder.events)
            client.close()
        }
    }

    @Test
    fun `a document whose store is poisoned is flushed`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            val (client, docs) = attached(
                recorder.service,
                "ka-store-poisoned",
                docStore = FaultyDocStore(failAppend = true),
            )
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()
            awaitCondition {
                client.persistStates[storeKeyFor("ka-store-poisoned")]?.takeIf { it.poisoned }
            }

            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("detach:ka-store-poisoned", "deactivate"), recorder.events)
            client.close()
        }
    }

    @Test
    fun `a document whose push the server denied is left to DeactivateClient`() = runTest {
        runBlocking {
            val service = MockYorkieService()
            val recorder = Recorder(service)
            val (client, docs) = attached(
                service,
                "ka-denied",
                syncMode = Client.SyncMode.Realtime,
            )
            service.permissionDeniedPushPullKeys += "ka-denied"
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()
            // The sync loop parks the denied attachment (D2).
            awaitCondition { client.attachmentFor("ka-denied").pushDenied.takeIf { it } }

            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("deactivate"), recorder.events)
            client.close()
        }
    }

    @Test
    fun `a resyncing document is not flushed, nor is a clean one flushed on its account`() =
        runTest {
            runBlocking {
                val recorder = Recorder(MockYorkieService())
                val (client, docs) = attached(recorder.service, "ka-resync", "ka-resync-clean")
                docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()
                // The flag `resyncAsync` holds while it re-anchors the document, set directly:
                // a real resync detaches the document, which takes it out of the picture.
                client.attachmentFor("ka-resync").resyncing = true

                assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

                // Were the resyncing document counted as dirty, the clean one would leave too.
                assertEquals(listOf("deactivate"), recorder.events)
                client.close()
            }
        }

    @Test
    fun `a push refusal cleared by a later accepted push no longer exempts the document`() =
        runTest {
            runBlocking {
                val service = MockYorkieService()
                val recorder = Recorder(service)
                val (client, docs) = attached(service, "ka-refusal-cleared")
                docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()
                service.writeRejectedPushPullKeys["ka-refusal-cleared"] =
                    YorkieException.Code.ErrDocumentSizeExceedsLimit
                assertTrue(client.syncAsync(docs[0]).await().isFailure)
                service.writeRejectedPushPullKeys.remove("ka-refusal-cleared")
                assertTrue(client.syncAsync(docs[0]).await().isSuccess)
                docs[0].updateAsync { root, _ -> root["k2"] = 2 }.await()

                assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

                assertEquals(listOf("detach:ka-refusal-cleared", "deactivate"), recorder.events)
                client.close()
            }
        }

    @Test
    fun `a closed document does not keep DeactivateClient from being sent`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            val (client, docs) = attached(recorder.service, "ka-closed")
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()
            // Reading a closed document's pending changes throws CancellationException.
            docs[0].close()

            val result = client.deactivateAsync(keepalive).await()

            assertTrue(result.isSuccess)
            assertEquals(listOf("deactivate"), recorder.events)
            assertFalse(client.isActive)
            client.close()
        }
    }

    @Test
    fun `a closed document does not stop the others from being flushed`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            val (client, docs) = attached(recorder.service, "ka-closed-1", "ka-open-2")
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()
            docs[1].updateAsync { root, _ -> root["k"] = 2 }.await()
            docs[0].close()

            assertTrue(client.deactivateAsync(keepalive).await().isSuccess)

            assertEquals(listOf("detach:ka-open-2", "deactivate"), recorder.events)
            assertFalse(client.isActive)
            client.close()
        }
    }

    @Test
    fun `a hung document read is bounded by the same flush deadline`() = runTest {
        runBlocking {
            val recorder = Recorder(MockYorkieService())
            val (client, docs) = attached(recorder.service, "ka-hung-read")
            client.keepaliveFlushTimeoutMs = 300
            docs[0].updateAsync { root, _ -> root["k"] = 1 }.await()
            // An updater that blocks keeps the document's single-threaded dispatcher busy,
            // so the flush's pendingChanges() read cannot run until the latch is released.
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            docs[0].updateAsync { _, _ ->
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))

            try {
                val result = client.deactivateAsync(keepalive)
                // DeactivateClient goes out once the deadline passes, although the read never
                // returned; the client's own teardown after it still waits for the document.
                awaitCondition { recorder.events.takeIf { "deactivate" in it } }
                assertEquals(listOf("deactivate"), recorder.events)
                release.countDown()
                assertTrue(withTimeout(5_000) { result.await() }.isSuccess)
            } finally {
                release.countDown()
            }
            client.close()
        }
    }
}
