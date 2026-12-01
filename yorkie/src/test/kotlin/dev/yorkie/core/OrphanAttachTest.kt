package dev.yorkie.core

import com.connectrpc.Code
import com.connectrpc.ConnectException
import com.connectrpc.ResponseMessage
import com.google.rpc.ErrorInfo
import dev.yorkie.api.v1.AttachDocumentResponse
import dev.yorkie.api.v1.DetachDocumentRequest
import dev.yorkie.api.v1.attachDocumentResponse
import dev.yorkie.api.v1.changePack
import dev.yorkie.api.v1.checkpoint
import dev.yorkie.core.MockYorkieService.Companion.TEST_ACTOR_ID
import dev.yorkie.document.Document
import dev.yorkie.util.YorkieException
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * An attach that reached the server but never got registered on the client must not leave the
 * server holding "this client is attached to K": every later attach of K by the same client is
 * refused with `ErrDocumentAlreadyAttached` until the client is deactivated.
 *
 * [FakeServer] is the server side of that: it records an attach when the RPC arrives, refuses a
 * second attach of the same key by the same client the way yorkie 0.7.29 does (FAILED_PRECONDITION,
 * code `ErrDocumentAlreadyAttached`, message `try attaching <docId> to <clientId>: document
 * already attached`), and forgets the attachment on a detach.
 */
class OrphanAttachTest {
    private lateinit var service: MockYorkieService
    private lateinit var client: Client
    private val server = FakeServer()

    @Before
    fun setUp() {
        service = MockYorkieService()
        client = Client(
            host = "0.0.0.0",
            options = Client.Options(
                key = MockYorkieService.TEST_KEY,
                apiKey = MockYorkieService.TEST_KEY,
            ),
        )
        client.service = service
    }

    @After
    fun tearDown() {
        client.close()
    }

    private inner class FakeServer {
        val attached = mutableSetOf<String>()
        val attachCalls = CopyOnWriteArrayList<String>()
        val detachRequests = CopyOnWriteArrayList<DetachDocumentRequest>()

        /** Called after the server recorded the attach; null lets the response through. */
        var afterRecord: (suspend () -> ResponseMessage<AttachDocumentResponse>?)? = null

        /** Makes the detach RPC fail with a transport error while true. */
        var failDetach = false

        /** Keeps refusing the key even after a detach, to prove the retry is not repeated. */
        var refuseAlways = false

        /** Replaces the attach response's change pack, e.g. with one the client cannot apply. */
        var responsePack: dev.yorkie.api.v1.ChangePack? = null

        /** The message the server puts in the already-attached refusal. */
        var refusalMessage: (String) -> String = { docId ->
            "try attaching $docId to $TEST_ACTOR_ID: document already attached"
        }

        fun install() {
            service.attachDocumentHook = hook@{ request ->
                val key = request.changePack.documentKey
                attachCalls += key
                if (key in attached || refuseAlways) {
                    return@hook alreadyAttached(refusalMessage(DOC_ID))
                }
                attached += key
                afterRecord?.invoke()?.let { return@hook it }
                ResponseMessage.Success(
                    attachDocumentResponse {
                        documentId = DOC_ID
                        changePack = responsePack ?: changePack {
                            documentKey = key
                            checkpoint = checkpoint { serverSeq = SERVER_SEQ }
                        }
                    },
                    emptyMap(),
                    emptyMap(),
                )
            }
            service.detachDocumentHook = hook@{ request ->
                detachRequests += request
                if (failDetach) {
                    return@hook ResponseMessage.Failure(
                        ConnectException(Code.UNAVAILABLE),
                        emptyMap(),
                        emptyMap(),
                    )
                }
                attached -= request.changePack.documentKey
                null
            }
        }
    }

    private fun <T> alreadyAttached(message: String): ResponseMessage<T> {
        val info = ErrorInfo.newBuilder()
            .putMetadata("code", "ErrDocumentAlreadyAttached")
            .build()
        val cause = mockk<ConnectException>(relaxed = true) {
            every { code } returns Code.FAILED_PRECONDITION
            every { this@mockk.message } returns message
            every { unpackedDetails(ErrorInfo::class) } returns listOf(info)
        }
        return ResponseMessage.Failure(cause, emptyMap(), emptyMap())
    }

    private fun <T> lostResponse(): ResponseMessage<T> =
        ResponseMessage.Failure(ConnectException(Code.UNAVAILABLE), emptyMap(), emptyMap())

    @Test
    fun `a later attach recovers a document the server kept after a lost attach response`() =
        runTest {
            runBlocking {
                client.activateAsync().await()
                server.install()
                server.afterRecord = { lostResponse() }

                // The server registered the attach, the response never arrived.
                assertTrue(client.attachDocument(Document(KEY)).await().isFailure)
                assertFalse(client.has(KEY))
                assertTrue(KEY in server.attached, "the server holds the attachment")
                server.afterRecord = null

                val document = Document(KEY)
                val result = client.attachDocument(document).await()

                assertTrue(result.isSuccess, "second attach: ${result.exceptionOrNull()}")
                assertTrue(client.has(KEY))
                assertEquals(ResourceStatus.Attached, document.getStatus())
                assertEquals(1, server.detachRequests.size, "the stale attachment was detached")
                val detach = server.detachRequests.single()
                assertEquals(DOC_ID, detach.documentId)
                assertEquals(TEST_ACTOR_ID, detach.clientId)
                assertFalse(detach.removeIfNotAttached)
                assertEquals(0, detach.changePack.changesCount, "no presence clear, no changes")
                assertEquals(0L, detach.changePack.checkpoint.serverSeq, "nothing known")
                assertEquals(
                    listOf(KEY, KEY, KEY),
                    server.attachCalls,
                    "lost attach, refused attach, retried attach",
                )
            }
        }

    @Test
    fun `an attach that fails after its response was received detaches that attachment`() =
        runTest {
            runBlocking {
                client.activateAsync().await()
                server.install()
                lateinit var attach: Deferred<*>
                val responded = CompletableDeferred<Unit>()
                server.afterRecord = {
                    // The caller gives up once the server has answered: the response is
                    // already in hand, but the attach is never registered.
                    attach.cancel()
                    responded.complete(Unit)
                    null
                }

                attach = client.attachDocument(Document(KEY))
                responded.await()
                attach.join()

                assertFalse(client.has(KEY))
                assertEquals(1, server.detachRequests.size, "orphan was detached")
                assertEquals(DOC_ID, server.detachRequests.single().documentId)
                assertEquals(
                    SERVER_SEQ,
                    server.detachRequests.single().changePack.checkpoint.serverSeq,
                    "the response's checkpoint, not a rebuild from seq 1",
                )
                assertFalse(server.detachRequests.single().removeIfNotAttached)
                assertFalse(KEY in server.attached, "the server forgot the attachment")
            }
        }

    @Test
    fun `a second refusal after a detach is surfaced, not retried`() = runTest {
        runBlocking {
            client.activateAsync().await()
            server.install()
            server.afterRecord = { lostResponse() }
            assertTrue(client.attachDocument(Document(KEY)).await().isFailure)
            server.afterRecord = null
            server.refuseAlways = true

            val result = client.attachDocument(Document(KEY)).await()

            assertTrue(result.isFailure)
            assertIs<ConnectException>(result.exceptionOrNull())
            assertEquals(3, server.attachCalls.size, "lost, refused, retried once")
            assertEquals(1, server.detachRequests.size)
            assertTrue(client.isActive)
        }
    }

    @Test
    fun `an unusable attach response detaches the attachment once`() = runTest {
        runBlocking {
            client.activateAsync().await()
            server.install()
            server.responsePack = changePack {
                documentKey = KEY
                snapshot = com.google.protobuf.ByteString.copyFromUtf8("not a snapshot")
            }

            val result = client.attachDocument(Document(KEY)).await()

            assertTrue(result.isFailure, "the unusable response fails the attach")
            assertFalse(client.has(KEY))
            assertEquals(1, server.detachRequests.size)
            assertEquals(DOC_ID, server.detachRequests.single().documentId)
            assertFalse(KEY in server.attached)
        }
    }

    @Test
    fun `an unparseable refusal is surfaced once without a detach or a retry`() = runTest {
        runBlocking {
            client.activateAsync().await()
            server.install()
            server.afterRecord = { lostResponse() }
            assertTrue(client.attachDocument(Document(KEY)).await().isFailure)
            server.afterRecord = null
            server.refusalMessage = { "document already attached" }

            val result = client.attachDocument(Document(KEY)).await()

            assertTrue(result.isFailure)
            assertIs<ConnectException>(result.exceptionOrNull())
            assertEquals(2, server.attachCalls.size, "no retry")
            assertTrue(server.detachRequests.isEmpty(), "no id to detach")
        }
    }

    @Test
    fun `a refusal naming another client is not detached`() = runTest {
        runBlocking {
            client.activateAsync().await()
            server.install()
            server.afterRecord = { lostResponse() }
            assertTrue(client.attachDocument(Document(KEY)).await().isFailure)
            server.afterRecord = null
            server.refusalMessage = { docId ->
                "try attaching $docId to ffffffffffffffffffffffff: document already attached"
            }

            assertTrue(client.attachDocument(Document(KEY)).await().isFailure)

            assertEquals(2, server.attachCalls.size)
            assertTrue(server.detachRequests.isEmpty())
        }
    }

    @Test
    fun `a failed recovery detach surfaces the refusal and never loops`() = runTest {
        runBlocking {
            client.activateAsync().await()
            server.install()
            server.afterRecord = { lostResponse() }
            assertTrue(client.attachDocument(Document(KEY)).await().isFailure)
            server.afterRecord = null
            server.failDetach = true

            val result = client.attachDocument(Document(KEY)).await()

            assertTrue(result.isFailure)
            assertEquals(2, server.attachCalls.size, "attach is not retried")
            assertEquals(1, server.detachRequests.size, "detach is tried once")
            assertTrue(client.isActive, "recovery never deactivates the client")
            assertFalse(client.has(KEY))
        }
    }

    @Test
    fun `a real attach error is not turned into a detach`() = runTest {
        runBlocking {
            client.activateAsync().await()
            server.install()
            service.attachDocumentHook = { request ->
                server.attachCalls += request.changePack.documentKey
                ResponseMessage.Failure(
                    ConnectException(Code.PERMISSION_DENIED),
                    emptyMap(),
                    emptyMap(),
                )
            }

            assertTrue(client.attachDocument(Document(KEY)).await().isFailure)

            assertEquals(1, server.attachCalls.size)
            assertTrue(server.detachRequests.isEmpty())
        }
    }

    @Test
    fun `an attach under a session that was replaced sends no detach`() = runTest {
        runBlocking {
            client.activateAsync().await()
            server.install()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.afterRecord = {
                entered.complete(Unit)
                release.await()
                null
            }
            val attach = client.attachDocument(Document(KEY))
            entered.await()
            // The old session's deactivation already dropped its attachments server-side.
            client.deactivateAsync().await()
            client.activateAsync().await()
            release.complete(Unit)

            val error = assertIs<YorkieException>(attach.await().exceptionOrNull())
            assertEquals(YorkieException.Code.ErrClientNotActivated, error.code)
            assertTrue(server.detachRequests.isEmpty())
        }
    }

    companion object {
        private const val KEY = "orphan-attach-key"
        private const val DOC_ID = "aaaaaaaaaaaaaaaaaaaaaaaa"
        private const val SERVER_SEQ = 7L
    }
}
