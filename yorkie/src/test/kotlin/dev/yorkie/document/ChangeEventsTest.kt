package dev.yorkie.document

import android.util.Base64
import dev.yorkie.api.toChange
import dev.yorkie.api.toPBChange
import dev.yorkie.api.toStoredChange
import dev.yorkie.api.toStoredChangeBytes
import dev.yorkie.core.ResourceStatus
import dev.yorkie.document.change.CHANGE_EVENTS_CAPABILITY
import dev.yorkie.document.change.Change
import dev.yorkie.document.change.ChangeEvent
import dev.yorkie.document.change.ChangeEventInput
import dev.yorkie.document.change.ChangePack
import dev.yorkie.document.change.CheckPoint
import dev.yorkie.document.change.UpdateOptions
import dev.yorkie.document.operation.SetOperation
import dev.yorkie.document.time.VersionVector
import dev.yorkie.util.ChangeApplyError
import dev.yorkie.util.YorkieException
import dev.yorkie.util.YorkieException.Code.ErrDocumentNotAttached
import dev.yorkie.util.YorkieException.Code.ErrInvalidArgument
import dev.yorkie.util.YorkieException.Code.ErrUnimplemented
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test

private const val KEY = "change-events-test"
private const val ACTOR = "000000000000000000000001"
private const val PEER = "0123456789abcdef01234567"

/** Ports JS `change_events_test.ts` (yorkie-js-sdk#1599). */
class ChangeEventsTest {

    private val mention = ChangeEventInput(
        "comment.mention",
        mapOf("threadId" to "t1", "recipientUserIds" to listOf("u2")),
    )
    private val mentionEvent = ChangeEvent(
        "comment.mention",
        """{"threadId":"t1","recipientUserIds":["u2"]}""",
    )
    private val opened = mutableListOf<Document>()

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
        opened.forEach { it.close() }
        unmockkStatic(Base64::class)
    }

    private fun newDocument(
        actor: String? = ACTOR,
        options: Document.Options = Document.Options(),
    ) = Document(KEY, options).also {
        opened += it
        actor?.let(it::setActor)
    }

    private fun pack(
        capabilities: List<String>,
        checkPoint: CheckPoint = CheckPoint(0, 0u),
        changes: List<Change> = emptyList(),
    ) = ChangePack(
        KEY,
        checkPoint,
        changes,
        null,
        false,
        VersionVector(),
        epoch = 0,
        capabilities = capabilities,
    )

    private suspend fun Document.pending(): List<Change> = createChangePack().changes

    /** Hands the document a pack that acknowledges everything pushed so far. */
    private suspend fun Document.ack(vararg capabilities: String) {
        val lastSeq = pending().lastOrNull()?.id?.clientSeq ?: 0u
        applyChangePack(pack(capabilities.toList(), CheckPoint(0, lastSeq)))
    }

    /** A document attached to a server that advertises [capabilities]. */
    private suspend fun attachedDocument(
        vararg capabilities: String = arrayOf(CHANGE_EVENTS_CAPABILITY),
    ) = newDocument().also {
        it.ack(*capabilities)
        it.applyStatus(ResourceStatus.Attached)
    }

    private suspend fun Document.setK(vararg events: ChangeEventInput, message: String? = null) {
        updateAsync(UpdateOptions(message, events.toList())) { root, _ -> root["k"] = "v" }.await()
    }

    /** Asserts the update is refused with [code] before the updater runs. */
    private suspend fun assertRefused(
        document: Document,
        code: YorkieException.Code,
        events: List<ChangeEventInput>,
        name: String = "",
    ) {
        var ran = false
        val error = assertFailsWith<YorkieException>(name) {
            document.updateAsync(UpdateOptions(events = events)) { root, _ ->
                ran = true
                root["k"] = "v"
            }.await()
        }
        assertEquals(code, error.code, name)
        assertFalse(ran, name)
        assertTrue(document.pending().isEmpty(), name)
        assertEquals("{}", document.toJson(), name)
    }

    // --- options ---------------------------------------------------------

    @Test
    fun `the message overload attaches no events`() = runTest {
        val document = newDocument()
        document.updateAsync("set k") { root, _ -> root["k"] = "v" }.await()

        val change = document.pending().single()
        assertEquals("set k", change.message)
        assertEquals(emptyList(), change.events)
        assertEquals(0, change.toPBChange().eventsCount)
    }

    @Test
    fun `takes a message and events from the options`() = runTest {
        val document = attachedDocument()
        assertTrue(document.supportsChangeEvents())

        document.setK(mention, message = "mention")

        val change = document.pending().single()
        assertEquals("mention", change.message)
        assertEquals(listOf(mentionEvent), change.events)
        assertEquals("""{"k":"v"}""", document.toJson())
    }

    @Test
    fun `reads the events before the call returns`() = runTest {
        val document = attachedDocument()
        // Holds the document's dispatcher, so that the update under test cannot start yet.
        val release = CountDownLatch(1)
        val blocker = document.updateAsync { root, _ ->
            release.await(10, TimeUnit.SECONDS)
            root["blocker"] = 1
        }
        val payload = mutableMapOf("userId" to "u1")
        val events = mutableListOf(ChangeEventInput("comment.mention", payload))

        val update = document.updateAsync(UpdateOptions(events = events)) { root, _ ->
            root["k"] = "v"
        }
        payload["userId"] = "u2"
        events.clear()
        release.countDown()
        blocker.await()
        update.await()

        assertEquals(
            listOf(ChangeEvent("comment.mention", """{"userId":"u1"}""")),
            document.pending().last().events,
        )
    }

    @Test
    fun `options without events are a plain update`() = runTest {
        // Not attached and with no capability known: neither is needed without events.
        val document = newDocument()
        document.setK(message = "only a message")
        document.setK()

        assertEquals(listOf("only a message", null), document.pending().map { it.message })
        assertTrue(document.pending().all { it.events.isEmpty() })
    }

    @Test
    fun `skipHistory in the options records no undo`() = runTest {
        val document = attachedDocument()
        document.updateAsync(
            UpdateOptions(events = listOf(mention), skipHistory = true),
        ) { root, _ -> root["k"] = "v" }.await()

        assertFalse(document.history.canUndo())
        assertEquals(listOf(mentionEvent), document.pending().single().events)
    }

    // --- validation ------------------------------------------------------

    @Test
    fun `rejects an invalid event before running the updater`() = runTest {
        fun payload(value: Any?) = listOf(ChangeEventInput("a", value))
        fun type(value: String) = listOf(ChangeEventInput(value, 1))
        fun nested(levels: Int) = (1..levels).fold<Int, Any?>(null) { inner, _ -> listOf(inner) }
        val cyclic = mutableListOf<Any>()
        cyclic.add(cyclic)

        mapOf(
            "more than 10 events" to List(11) { ChangeEventInput("a", 1) },
            "an empty type" to type(""),
            "a type longer than 64" to type("a".repeat(65)),
            "an uppercase type" to type("Comment.mention"),
            "a type starting with a dot" to type(".mention"),
            "a type with a space" to type("comment mention"),
            "a type ending with a newline" to type("mention\n"),
            "a type outside ASCII" to type("é"),
            "a function payload" to payload({ 1 }),
            "an object payload" to payload(Any()),
            "a map with a key that is not a String" to payload(mapOf(1 to "a")),
            "a NaN payload" to payload(Double.NaN),
            "an infinite payload" to payload(listOf(Float.POSITIVE_INFINITY)),
            "a cyclic payload" to payload(cyclic),
            "a payload nested too deeply" to payload(nested(101)),
            "a payload nested deep enough to overflow the stack" to payload(nested(100_000)),
            "a payload over 4096 bytes" to payload("x".repeat(4095)),
            // 1366 three-byte characters plus the quotes are 4100 bytes, not 1368.
            "a payload over 4096 bytes in UTF-8" to payload("가".repeat(1366)),
            "an invalid event after a valid one" to listOf(mention, ChangeEventInput("", 1)),
        ).forEach { (name, events) ->
            assertRefused(attachedDocument(), ErrInvalidArgument, events, name)
        }
    }

    @Test
    fun `accepts the limits exactly`() = runTest {
        val document = attachedDocument()
        document.setK(
            // A string of 4094 characters serializes to exactly 4096 bytes.
            ChangeEventInput("a".repeat(64), "x".repeat(4094)),
            ChangeEventInput("a", (1..100).fold<Int, Any?>(null) { inner, _ -> listOf(inner) }),
            *Array(8) { ChangeEventInput("$it._-", it) },
        )

        val events = document.pending().single().events
        assertEquals(10, events.size)
        assertEquals(4096, events[0].payload.length)
    }

    @Test
    fun `serializes a payload as JSON`() = runTest {
        val shared = listOf(1)
        val document = attachedDocument()
        listOf(
            null to "null",
            true to "true",
            12L to "12",
            1.5 to "1.5",
            arrayOf("a", null) to """["a",null]""",
            emptyMap<String, Any>() to "{}",
            // The same container twice is not a cycle.
            listOf(shared, shared) to "[[1],[1]]",
            mapOf("a\"b" to mapOf("c" to listOf(1, false))) to """{"a\"b":{"c":[1,false]}}""",
            "q\" b\\ s/ \n\r\t \u0001 가 \uD83D\uDE00" to
                "\"q\\\" b\\\\ s/ \\n\\r\\t \\u0001 가 \uD83D\uDE00\"",
            "\uD83D" to "\"\\ud83d\"",
        ).forEach { (payload, json) ->
            document.setK(ChangeEventInput("a", payload))
            assertEquals(json, document.pending().last().events.single().payload)
        }
    }

    @Test
    fun `rejects events when the updater records no change`() = runTest {
        val document = attachedDocument()
        val error = assertFailsWith<YorkieException> {
            document.updateAsync(UpdateOptions(events = listOf(mention))) { _, _ -> }.await()
        }
        assertEquals(ErrInvalidArgument, error.code)
        assertTrue(document.pending().isEmpty())
    }

    @Test
    fun `rejects events when only a dropped presence was recorded`() = runTest {
        val document = newDocument(options = Document.Options(disablePresence = true))
        document.ack(CHANGE_EVENTS_CAPABILITY)
        document.applyStatus(ResourceStatus.Attached)

        val error = assertFailsWith<YorkieException> {
            document.updateAsync(UpdateOptions(events = listOf(mention))) { _, presence ->
                presence.put(mapOf("c" to "1"))
            }.await()
        }
        assertEquals(ErrInvalidArgument, error.code)
        assertTrue(document.pending().isEmpty())
    }

    // --- capability ------------------------------------------------------

    @Test
    fun `refuses events while the document is not attached`() = runTest {
        val document = newDocument()
        assertFalse(document.supportsChangeEvents())
        assertRefused(document, ErrDocumentNotAttached, listOf(mention))
    }

    @Test
    fun `refuses events when the server lacks the capability`() = runTest {
        val document = attachedDocument(ChangePack.PRESENCE_PATCH_CAPABILITY)
        assertFalse(document.supportsChangeEvents())
        assertRefused(document, ErrUnimplemented, listOf(mention))
    }

    @Test
    fun `follows the latest pack the server returned`() = runTest {
        val document = attachedDocument()

        // A reply from a server without the capability (a rolling downgrade) turns it off.
        document.ack()
        assertFalse(document.supportsChangeEvents())
        document.ack(CHANGE_EVENTS_CAPABILITY)
        assertTrue(document.supportsChangeEvents())

        document.applyStatus(ResourceStatus.Detached)
        assertFalse(document.supportsChangeEvents())
    }

    @Test
    fun `learns the capability from an acknowledged push too`() = runTest {
        val document = attachedDocument(*emptyArray())
        assertFalse(document.supportsChangeEvents())

        document.acknowledgePushedChanges(pack(listOf(CHANGE_EVENTS_CAPABILITY)))
        assertTrue(document.supportsChangeEvents())
        document.acknowledgePushedChanges(pack(emptyList()))
        assertFalse(document.supportsChangeEvents())
    }

    @Test
    fun `shows a pack's capability to subscribers notified while applying it`() = runTest {
        val document = attachedDocument(*emptyArray())
        val peer = newDocument(PEER)
        peer.setK()

        val seen = async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
            document.events.filterIsInstance<Document.Event.RemoteChange>().first()
            document.supportsChangeEvents()
        }
        document.applyChangePack(
            pack(listOf(CHANGE_EVENTS_CAPABILITY), changes = peer.pending()),
        )
        assertTrue(withContext(Dispatchers.Default) { withTimeout(5_000) { seen.await() } })
    }

    @Test
    fun `keeps the previous capability when a pack fails to apply`() = runTest {
        val document = attachedDocument(*emptyArray())
        val peer = newDocument(PEER)
        peer.setK()
        val change = peer.pending().single()
        val operation = spyk(change.operations.single() as SetOperation)
        every { operation.execute(any(), any(), any()) } throws IllegalStateException("boom")

        assertFailsWith<ChangeApplyError> {
            document.applyChangePack(
                pack(
                    listOf(CHANGE_EVENTS_CAPABILITY),
                    changes = listOf(change.copy(operations = listOf(operation))),
                ),
            )
        }
        assertFalse(document.supportsChangeEvents())
    }

    @Test
    fun `forgets the capability on an in-place restore`() = runTest {
        val document = attachedDocument()
        document.restoreFromBytes(document.toBytes())
        assertEquals(ResourceStatus.Attached, document.getStatus())
        assertFalse(document.supportsChangeEvents())
    }

    @Test
    fun `forgets the capability when appended changes are restored`() = runTest {
        val source = newDocument()
        source.setK()
        val document = attachedDocument()
        document.restoreAppendedChanges(source.pending())
        assertEquals(ResourceStatus.Attached, document.getStatus())
        assertFalse(document.supportsChangeEvents())
    }

    @Test
    fun `forgets the capability on a re-anchor`() = runTest {
        val document = attachedDocument()
        document.resetForReanchor()
        assertEquals(ResourceStatus.Attached, document.getStatus())
        assertFalse(document.supportsChangeEvents())
    }

    // --- encoding --------------------------------------------------------

    @Test
    fun `encodes events on push and leaves them out on pull`() = runTest {
        val document = attachedDocument()
        document.setK(mention, ChangeEventInput("thread.resolved", "x"), message = "m")

        val pbChange = document.pending().single().toPBChange()
        assertEquals(
            listOf("comment.mention" to mentionEvent.payload, "thread.resolved" to "\"x\""),
            pbChange.eventsList.map { it.type to it.payload },
        )

        // A pulled change never exposes events, even if a server sent some.
        val decoded = pbChange.toChange()
        assertEquals("m", decoded.message)
        assertEquals(emptyList(), decoded.events)
    }

    @Test
    fun `keeps events on a pending change across offline persistence`() = runTest {
        val document = attachedDocument()
        document.setK(mention)

        // The per-change log path.
        val stored = document.pending().single().toStoredChangeBytes().toStoredChange()
        val replayed = newDocument()
        replayed.restoreAppendedChanges(listOf(stored))
        assertEquals(listOf(mentionEvent), replayed.pending().single().events)

        // The whole-document envelope path.
        val restored = Document.fromBytes(KEY, document.toBytes()).also { opened += it }
        assertEquals(listOf(mentionEvent), restored.pending().single().events)

        // The capability is not persisted: it is learned again on attach.
        assertFalse(restored.supportsChangeEvents())
    }

    @Test
    fun `keeps events when pending changes are re-issued to another actor`() = runTest {
        // The replayed log of a never-synced document, moved to the actor the attach assigned.
        val source = attachedDocument()
        source.setK(mention)
        val change = source.pending().single()

        assertEquals(PEER, change.copy(id = change.id.setActor(PEER)).id.actor)
        source.setActor(PEER)
        assertEquals(listOf(mentionEvent), source.pending().single().events)
        assertEquals(PEER, source.pending().single().id.actor)
    }

    @Test
    fun `does not send events again on undo or redo`() = runTest {
        val document = attachedDocument()
        document.setK(mention)
        document.history.undoAsync().await().getOrThrow()
        document.history.redoAsync().await().getOrThrow()

        assertEquals(
            listOf(listOf(mentionEvent), emptyList(), emptyList()),
            document.pending().map { it.events },
        )
        assertEquals(listOf(1, 0, 0), document.pending().map { it.toPBChange().eventsCount })
    }
}
