package dev.yorkie.document

import dev.yorkie.document.json.JsonArray
import dev.yorkie.document.json.JsonObject
import dev.yorkie.helper.crossSync
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Regression pin for the data shape of the chat example (`examples/chat`, ported from yorkie-js-sdk
 * `examples/react-chat`, #1557): a reaction is the key `reactions[emoji][userId]`, and every
 * message is created with one empty object per emoji so that two replicas reacting for the first
 * time at the same instant both survive.
 *
 * This is the Android counterpart of the JS example's `merge.test.ts` (two replicas exchanging
 * changes without a server). It does not add SDK behaviour: it re-exercises generic concurrent
 * object-set semantics that the example relies on, and it cannot import the example code. It lives
 * here because the pack exchange (`createChangePack`, `applyChangePack`) is internal to this module.
 */
class ChatReactionMergeTest {

    private val actor1 = "000000000000000000000001"
    private val actor2 = "000000000000000000000002"

    /** The message shape of the example: `reactions` holds one empty object per emoji. */
    private fun JsonObject.addMessage(precreateEmoji: Boolean) {
        val messages = getOrNull("messages") as JsonArray
        val message = messages.putNewObject()
        message["id"] = "seed"
        val reactions = message.setNewObject("reactions")
        if (precreateEmoji) reactions.setNewObject(THUMBS_UP)
    }

    private fun JsonObject.reactionsOfSeed(): JsonObject {
        val message = (getOrNull("messages") as JsonArray).first() as JsonObject
        return message.getOrNull("reactions") as JsonObject
    }

    /** The example's `toggleReaction`: set or delete `reactions[emoji][userId]`. */
    private fun JsonObject.toggle(userId: String) {
        val people = reactionsOfSeed().getOrNull(THUMBS_UP) as? JsonObject ?: return
        if (userId in people.keys) people.remove(userId) else people[userId] = true
    }

    private fun JsonObject.reactors(): Set<String> =
        (reactionsOfSeed().getOrNull(THUMBS_UP) as JsonObject).keys.toSet()

    private suspend fun replicas(precreateEmoji: Boolean): Pair<Document, Document> {
        val a = Document("merge")
        val b = Document("merge")
        a.setActor(actor1)
        b.setActor(actor2)
        a.updateAsync { root, _ ->
            root.setNewArray("messages")
            root.addMessage(precreateEmoji)
        }.await()
        crossSync(a, b)
        return a to b
    }

    @Test
    fun `counts two first reactions made at the same time`() = runTest {
        val (a, b) = replicas(precreateEmoji = true)
        a.updateAsync { root, _ -> root.toggle("ari") }.await()
        b.updateAsync { root, _ -> root.toggle("ben") }.await()
        crossSync(a, b)

        assertEquals(setOf("ari", "ben"), a.getRoot().reactors())
        assertEquals(setOf("ari", "ben"), b.getRoot().reactors())
        a.close()
        b.close()
    }

    @Test
    fun `keeps a reaction added while another is removed`() = runTest {
        val (a, b) = replicas(precreateEmoji = true)
        a.updateAsync { root, _ -> root.toggle("ari") }.await()
        crossSync(a, b)

        a.updateAsync { root, _ -> root.toggle("ari") }.await()
        b.updateAsync { root, _ -> root.toggle("ben") }.await()
        crossSync(a, b)

        assertEquals(setOf("ben"), a.getRoot().reactors())
        assertEquals(setOf("ben"), b.getRoot().reactors())
        a.close()
        b.close()
    }

    /**
     * Negative control: when the emoji object is created by the first reaction, two concurrent
     * first reactions both set the same key and one object (with its reaction) is lost. This is the
     * reason the example creates the objects up front.
     */
    @Test
    fun `loses one of two first reactions when the emoji object is created lazily`() = runTest {
        val (a, b) = replicas(precreateEmoji = false)
        suspend fun react(doc: Document, userId: String) = doc.updateAsync { root, _ ->
            val reactions = root.reactionsOfSeed()
            reactions.setNewObject(THUMBS_UP)[userId] = true
        }.await()
        react(a, "ari")
        react(b, "ben")
        crossSync(a, b)

        val onA = a.getRoot().reactors()
        assertEquals(1, onA.size)
        assertEquals(onA, b.getRoot().reactors())
        a.close()
        b.close()
    }

    private companion object {
        const val THUMBS_UP = "👍"
    }
}
