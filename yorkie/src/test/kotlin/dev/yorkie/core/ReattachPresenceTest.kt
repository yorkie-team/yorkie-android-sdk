package dev.yorkie.core

import com.connectrpc.Code
import com.connectrpc.ConnectException
import com.connectrpc.ResponseMessage
import com.google.rpc.ErrorInfo
import dev.yorkie.api.toPBChange
import dev.yorkie.api.v1.attachDocumentResponse
import dev.yorkie.api.v1.changePack
import dev.yorkie.api.v1.checkpoint
import dev.yorkie.core.MockYorkieService.Companion.TEST_ACTOR_ID
import dev.yorkie.core.MockYorkieService.Companion.TEST_KEY
import dev.yorkie.core.MockYorkieService.Companion.TEST_USER_ID
import dev.yorkie.document.Document
import dev.yorkie.document.change.Change
import dev.yorkie.document.change.ChangeID
import dev.yorkie.document.presence.PresenceChange
import dev.yorkie.document.time.VersionVector
import dev.yorkie.util.YorkieException
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * A new [Document] of a key the same [Client] attached before reuses the client's actor, so the
 * attach response carries that actor's earlier changes: the Put of its first session and the Clear
 * its detach minted. The response also acknowledges the new document's presence seed, so the
 * seed is dropped from the local changes while the Clear is applied after it. Without a repair
 * the document ends up with no presence of its own for the whole session
 * (`myPresence` is empty) although the server holds it.
 */
class ReattachPresenceTest {

    private lateinit var service: MockYorkieService
    private lateinit var client: Client

    @Before
    fun setUp() {
        service = spyk(MockYorkieService())
        client = Client(
            options = Client.Options(
                key = TEST_KEY,
                apiKey = TEST_KEY,
                metadata = mapOf("user-id" to TEST_USER_ID),
            ),
            host = "0.0.0.0",
        )
        client.service = service
    }

    @After
    fun tearDown() {
        client.close()
    }

    private fun ownChange(serverSeq: Long, presence: PresenceChange) = Change(
        ChangeID(0u, serverSeq, TEST_ACTOR_ID, VersionVector.INITIAL_VERSION_VECTOR, serverSeq),
        emptyList(),
        presence,
    ).toPBChange()

    /** An attach response with the earlier session's changes, acknowledging the seed (clientSeq 1). */
    private fun answerWithEarlierSession(vararg earlier: PresenceChange) {
        service.attachDocumentHook = { request ->
            ResponseMessage.Success(
                attachDocumentResponse {
                    changePack = changePack {
                        documentKey = request.changePack.documentKey
                        checkpoint = checkpoint {
                            serverSeq = 10
                            clientSeq = 1
                        }
                        earlier.forEachIndexed { index, presence ->
                            changes.add(ownChange(index + 2L, presence))
                        }
                    }
                    documentId = request.changePack.documentKey
                    // Echoed back, as the real server persists and returns it.
                    disablePresence = request.disablePresence
                },
                emptyMap(),
                emptyMap(),
            )
        }
    }

    @Test
    fun `keeps the own presence when the response clears it after the seed`() = runTest {
        answerWithEarlierSession(
            PresenceChange.Put(mapOf("name" to "old")),
            PresenceChange.Clear,
        )
        val document = Document("reattach-presence")
        client.activateAsync().await()

        val result = client.attachDocument(
            document,
            initialPresence = mapOf("name" to "new", "color" to "red"),
            syncMode = Client.SyncMode.Manual,
        ).await()

        assertNotNull(result.getOrNull())
        assertEquals(mapOf("name" to "new", "color" to "red"), document.myPresence)
        assertEquals(
            mapOf("name" to "new", "color" to "red"),
            document.allPresences.value[document.changeID.actor],
        )
        // The repair is a plain presence put: nothing to undo.
        assertFalse(document.history.canUndo())
        document.close()
        client.deactivateAsync().await()
    }

    @Test
    fun `does not put again when the response leaves the presence in place`() = runTest {
        answerWithEarlierSession() // nothing earlier: the seed is all there is
        val document = Document("reattach-presence-plain")
        client.activateAsync().await()

        client.attachDocument(
            document,
            initialPresence = mapOf("name" to "new"),
            syncMode = Client.SyncMode.Manual,
        ).await().getOrThrow()

        assertEquals(mapOf("name" to "new"), document.myPresence)
        assertEquals(false, document.hasLocalChanges())
        document.close()
        client.deactivateAsync().await()
    }

    @Test
    fun `leaves a document without presence alone`() = runTest {
        answerWithEarlierSession(PresenceChange.Clear)
        val document = Document("reattach-presence-off")
        client.activateAsync().await()

        client.attachDocument(
            document,
            initialPresence = mapOf("name" to "new"),
            syncMode = Client.SyncMode.Manual,
            disablePresence = true,
        ).await().getOrThrow()

        assertEquals(emptyMap(), document.myPresence)
        assertTrue(document.isPresenceDisabled())
        assertFalse(document.hasLocalChanges(), "no presence change may be put when disabled")
        document.close()
        client.deactivateAsync().await()
    }

    @Test
    fun `leaves a document alone when the request opts out but the server answers with presence`() =
        runTest {
            answerWithEarlierSession(PresenceChange.Clear)
            val echo = service.attachDocumentHook
            service.attachDocumentHook = { request ->
                // The server keeps the first attach's value (presence on) and answers with it.
                val response = echo!!(request)
                val success = response as ResponseMessage.Success
                ResponseMessage.Success(
                    success.message.toBuilder().setDisablePresence(false).build(),
                    emptyMap(),
                    emptyMap(),
                )
            }
            val document = Document("reattach-presence-optout")
            client.activateAsync().await()

            client.attachDocument(
                document,
                initialPresence = mapOf("name" to "new"),
                syncMode = Client.SyncMode.Manual,
                disablePresence = true,
            ).await().getOrThrow()

            assertFalse(document.allPresences.value.containsKey(document.changeID.actor))
            assertFalse(document.hasLocalChanges(), "an opted-out attach must not put presence")
            document.close()
            client.deactivateAsync().await()
        }

    @Test
    fun `an explicit empty initial presence is put back as an empty entry`() = runTest {
        answerWithEarlierSession(PresenceChange.Clear)
        val document = Document("reattach-presence-empty")
        client.activateAsync().await()

        client.attachDocument(document, syncMode = Client.SyncMode.Manual).await().getOrThrow()

        assertEquals(emptyMap(), document.allPresences.value[document.changeID.actor])
        assertTrue(document.allPresences.value.containsKey(document.changeID.actor))
        document.close()
        client.deactivateAsync().await()
    }

    @Test
    fun `attachDocument returns a YorkieException when the server says already attached`() =
        runTest {
            service.attachDocumentHook = {
                ResponseMessage.Failure(
                    mockk<ConnectException>(relaxed = true) {
                        every { code } returns Code.FAILED_PRECONDITION
                        every { message } returns "document is already attached"
                        every { unpackedDetails(ErrorInfo::class) } returns listOf(
                            ErrorInfo.newBuilder()
                                .putMetadata("code", "ErrDocumentAlreadyAttached")
                                .build(),
                        )
                    },
                    emptyMap(),
                    emptyMap(),
                )
            }
            client.activateAsync().await()

            val result = client.attachDocument(
                Document("already-attached"),
                syncMode = Client.SyncMode.Manual,
            ).await()

            val error = result.exceptionOrNull()
            assertTrue(error is YorkieException, "got: $error")
            assertEquals(YorkieException.Code.ErrDocumentAlreadyAttached, error.code)
            assertEquals("document is already attached", error.errorMessage)
            assertTrue(client.isActive, "the client stays active")
            client.deactivateAsync().await()
        }
}
