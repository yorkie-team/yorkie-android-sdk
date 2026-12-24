package dev.yorkie.document

import dev.yorkie.document.crdt.CrdtArray
import dev.yorkie.document.json.JsonArray
import dev.yorkie.document.json.JsonPrimitive
import dev.yorkie.document.operation.AddOperation
import dev.yorkie.document.operation.ArraySetOperation
import dev.yorkie.document.operation.MoveOperation
import dev.yorkie.document.operation.Operation
import dev.yorkie.document.time.TimeTicket
import dev.yorkie.helper.AdvClient
import dev.yorkie.helper.AdvServer
import dev.yorkie.helper.newAdvClients
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Ports JS `gc_producer_rule_test.ts` (yorkie-js-sdk v0.7.31, #1580; itself a port of Go's
 * `gc_producer_rule_test.go`): once a replica has SEEN a node dead it never names that node
 * in an operation it produces. Each case builds the window in which a peer has already
 * collected a node while the producer has seen its removal but not collected it yet
 * (yorkie#2443), then has the producer emit the operation that used to name the node.
 */
class GcProducerRuleTest {

    private suspend fun update(c: AdvClient, block: (JsonArray) -> Unit) {
        c.document.updateAsync { root, _ -> block(root.getAs<JsonArray>("arr")) }
            .await().getOrThrow()
    }

    private suspend fun sync(
        srv: AdvServer,
        gc: Boolean,
        vararg cs: AdvClient,
    ) {
        for (c in cs) srv.sync(c, gc)
    }

    private fun arrJson(c: AdvClient): String = crdtArr(c).toJson()

    private fun crdtArr(c: AdvClient): CrdtArray = c.document.getRootObject()["arr"] as CrdtArray

    private class Trio(val srv: AdvServer, val a: AdvClient, val b: AdvClient, val c: AdvClient)

    /** Three replicas that all hold arr = ["a", "b", "c"]. */
    private suspend fun newTrio(): Trio {
        val srv = AdvServer()
        val cs = newAdvClients(3)
        cs[0].document.updateAsync { root, _ ->
            root.setNewArray("arr").apply {
                put("a")
                put("b")
                put("c")
            }
        }.await().getOrThrow()
        repeat(2) { sync(srv, true, *cs.toTypedArray()) }
        return Trio(srv, cs[0], cs[1], cs[2])
    }

    /** Run after the removal reached the server: c collects it while a holds it uncollected. */
    private suspend fun window(t: Trio) {
        sync(t.srv, true, t.a, t.c, t.a, t.c)
        assertEquals(0, t.c.document.garbageLength, "c must have collected the removal")
        assertTrue(t.a.document.garbageLength > 0, "a must hold the removal uncollected")
    }

    /** Pushes a's change, has b and c apply it, then checks that all three converge. */
    private suspend fun deliver(t: Trio) {
        sync(t.srv, true, t.a, t.b, t.c, t.a, t.b, t.c)
        assertEquals(arrJson(t.a), arrJson(t.b))
        assertEquals(arrJson(t.a), arrJson(t.c))
    }

    private suspend fun pendingOps(c: AdvClient): List<Operation> {
        return c.document.createChangePack().changes.flatMap { it.operations }
    }

    private fun JsonArray.idAt(index: Int): TimeTicket = (get(index) as JsonPrimitive).id

    private suspend fun staleIdOfB(t: Trio): TimeTicket {
        return t.a.document.getRoot().getAs<JsonArray>("arr").idAt(1)
    }

    @Test
    fun `set on an unmoved element stays ArraySet`() = runTest {
        val t = newTrio()
        update(t.a) { it[1] = "B" }
        val ops = pendingOps(t.a)
        assertEquals(1, ops.size)
        assertIs<ArraySetOperation>(ops[0])
    }

    @Test
    fun `set on a moved element stays ArraySet`() = runTest {
        val t = newTrio()
        update(t.a) { it.moveAfterByIndex(2, 0) }
        update(t.a) { it[2] = 7 }
        val ops = pendingOps(t.a)
        assertEquals(2, ops.size)
        assertIs<MoveOperation>(ops[0])
        assertIs<ArraySetOperation>(ops[1])
    }

    private suspend fun namesNearestLiveSlot(op: (JsonArray, TimeTicket) -> Unit) {
        val t = newTrio()
        val stale = staleIdOfB(t)
        update(t.b) { it.removeAt(1) }
        sync(t.srv, true, t.b)
        window(t)
        // "a" is the nearest live element before the removed "b".
        val live = crdtArr(t.a).posCreatedAt(
            t.a.document.getRoot().getAs<JsonArray>("arr").idAt(0),
        )
        update(t.a) { op(it, stale) }
        val ops = pendingOps(t.a)
        assertEquals(1, ops.size)
        val prev = when (val o = ops[0]) {
            is AddOperation -> o.prevCreatedAt
            is MoveOperation -> o.prevCreatedAt
            else -> error("unexpected op $o")
        }
        assertEquals(live, prev)
        deliver(t)
    }

    @Test
    fun `insertBefore with a seen-removed anchor names the nearest live slot`() = runTest {
        namesNearestLiveSlot { arr, anchor -> arr.insertBefore(anchor, "z") }
    }

    @Test
    fun `moveBefore with a seen-removed anchor names the nearest live slot`() = runTest {
        namesNearestLiveSlot { arr, anchor -> arr.moveBefore(anchor, arr.idAt(1)) }
    }
}
