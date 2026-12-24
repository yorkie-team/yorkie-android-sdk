package dev.yorkie.document

import dev.yorkie.document.json.JsonArray
import dev.yorkie.document.json.JsonPrimitive
import dev.yorkie.document.time.TimeTicket
import dev.yorkie.helper.AdvClient
import dev.yorkie.helper.AdvServer
import dev.yorkie.helper.newAdvClients
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Ports JS `gc_seen_dead_test.ts` (yorkie-js-sdk v0.7.31, #1580; yorkie#2443): once minVV
 * covers a removal, no replica may name the removed node again. Each scenario runs twice on
 * [AdvServer]: with collection off as the control, which must converge, and with collection
 * on, so a failure with collection on is caused by collection.
 */
class GcSeenDeadAnchorTest {

    private suspend fun update(c: AdvClient, block: (JsonArray) -> Unit) {
        c.document.updateAsync { root, _ -> block(root.getAs<JsonArray>("arr")) }
            .await().getOrThrow()
    }

    private suspend fun syncAll(
        srv: AdvServer,
        rounds: Int,
        gc: Boolean,
        vararg cs: AdvClient,
    ) {
        repeat(rounds) { for (c in cs) srv.sync(c, gc) }
    }

    private fun json(c: AdvClient) = c.document.toJson()

    private fun assertConverged(vararg cs: AdvClient) {
        for (c in cs.drop(1)) assertEquals(json(cs[0]), json(c))
    }

    private suspend fun seedArray(c: AdvClient, vararg values: String) {
        c.document.updateAsync { root, _ ->
            root.setNewArray("arr").apply { values.forEach { put(it) } }
        }.await().getOrThrow()
    }

    /** B's pushed removal is purged on C and seen, but not yet collected, on A. */
    private suspend fun seenWindow(
        srv: AdvServer,
        gc: Boolean,
        a: AdvClient,
        b: AdvClient,
        c: AdvClient,
    ) {
        for (x in listOf(a, c, a, b, c)) srv.sync(x, gc)
    }

    private suspend fun seenPaired(scenario: suspend (Boolean) -> Unit) {
        scenario(false)
        scenario(true)
    }

    private fun JsonArray.idAt(index: Int): TimeTicket = (get(index) as JsonPrimitive).id

    /**
     * I2 for the by-ID APIs. A captures the ticket of "b" before B removes it, sees the
     * removal, and then passes the stale ticket while C has already purged "b". A move of a
     * dead target is dropped, and a dead anchor re-resolves to its nearest live neighbour.
     */
    private suspend fun staleTicket(op: (JsonArray, TimeTicket) -> Unit) {
        seenPaired { gc ->
            val srv = AdvServer()
            val (a, b, c) = newAdvClients(3)
            seedArray(a, "a", "b", "c")
            syncAll(srv, 2, gc, a, b, c)

            val stale = a.document.getRoot().getAs<JsonArray>("arr").idAt(1)
            update(b) { it.removeAt(1) }
            srv.sync(b, gc)
            seenWindow(srv, gc, a, b, c)
            if (gc) {
                assertEquals(0, c.document.garbageLength, "C purged b")
                assertTrue(a.document.garbageLength > 0, "A holds b")
            }

            update(a) { op(it, stale) }
            syncAll(srv, 3, gc, a, b, c)
            assertConverged(a, b, c)
        }
    }

    @Test
    fun `stale ticket after a seen removal - insertBefore anchor`() = runTest {
        staleTicket { arr, stale -> arr.insertBefore(stale, "z") }
    }

    @Test
    fun `stale ticket after a seen removal - moveBefore anchor`() = runTest {
        staleTicket { arr, stale -> arr.moveBefore(stale, arr.idAt(0)) }
    }
}
