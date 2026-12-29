package dev.yorkie.document

import dev.yorkie.api.toByteString
import dev.yorkie.api.toCrdtObject
import dev.yorkie.document.crdt.CrdtArray
import dev.yorkie.document.json.JsonArray
import dev.yorkie.document.json.JsonObject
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
    fun `append after a seen tail removal anchors on the last live slot`() = runTest {
        val t = newTrio()
        update(t.b) { it.removeAt(2) }
        sync(t.srv, true, t.b)
        window(t)
        update(t.a) { it.put("d") }
        deliver(t)
        assertEquals("""["a","b","d"]""", arrJson(t.c))
    }

    @Test
    fun `moveLast after a seen tail removal anchors on the last live slot`() = runTest {
        val t = newTrio()
        update(t.b) { it.removeAt(2) }
        sync(t.srv, true, t.b)
        window(t)
        update(t.a) { it.moveLast(it.idAt(0)) }
        deliver(t)
        assertEquals("""["b","a"]""", arrJson(t.c))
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

    /** Maps each dead position slot of the array to its removedAt. */
    private fun deadSlots(arr: CrdtArray): Map<TimeTicket, TimeTicket?> {
        return arr.getAllRGANodes().filter { it.elementEntry == null }
            .associate { it.positionCreatedAt to it.positionRemovedAt }
    }

    @Test
    fun `LWW loser slot carries the winning move on every replica`() = runTest {
        val t = newTrio()
        // Concurrent moves of "a". Whichever loses leaves a dead slot whose removedAt must be
        // the winning move on both replicas, and in a snapshot.
        update(t.a) { it.moveAfterByIndex(2, 0) }
        update(t.b) { it.moveAfterByIndex(1, 0) }
        sync(t.srv, false, t.a, t.b, t.a)
        assertEquals(arrJson(t.a), arrJson(t.b))

        val arrA = crdtArr(t.a)
        val arrB = crdtArr(t.b)
        val slotsA = deadSlots(arrA).toMutableMap()
        val slotsB = deadSlots(arrB).toMutableMap()
        assertEquals(2, slotsA.size, "first slot and the loser slot")

        // A snapshot keeps each dead slot's removedAt.
        for (c in listOf(t.a, t.b)) {
            val restored = c.document.getRootObject().toByteString().toCrdtObject()
            assertEquals(deadSlots(crdtArr(c)), deadSlots(restored["arr"] as CrdtArray))
        }

        // The first slot dies with whichever move a replica applies first, so its removedAt
        // differs and either is sound. The loser slot must carry the winner on both.
        for (elem in arrA) {
            slotsA.remove(elem.createdAt)
            slotsB.remove(elem.createdAt)
        }
        assertEquals(1, slotsA.size)
        assertEquals(slotsA, slotsB)
    }

    private suspend fun noOpOfRemovedTarget(op: (JsonArray, TimeTicket) -> Unit) {
        val t = newTrio()
        val stale = staleIdOfB(t)
        update(t.b) { it.removeAt(1) }
        sync(t.srv, true, t.b)
        window(t)
        update(t.a) { op(it, stale) }
        assertEquals(0, pendingOps(t.a).size)
        deliver(t)
        assertEquals("""["a","c"]""", arrJson(t.c))
    }

    @Test
    fun `moveLast of a seen-removed target is a no-op`() = runTest {
        noOpOfRemovedTarget { arr, target -> arr.moveLast(target) }
    }

    @Test
    fun `moveFront of a seen-removed target is a no-op`() = runTest {
        noOpOfRemovedTarget { arr, target -> arr.moveFront(target) }
    }

    @Test
    fun `moveBefore of a seen-removed target is a no-op`() = runTest {
        noOpOfRemovedTarget { arr, target -> arr.moveBefore(arr.idAt(0), target) }
    }

    @Test
    fun `moveAfter of a seen-removed target is a no-op`() = runTest {
        noOpOfRemovedTarget { arr, target -> arr.moveAfter(arr.idAt(0), target) }
    }

    @Test
    fun `remove by id of a seen-removed target is a no-op`() = runTest {
        noOpOfRemovedTarget { arr, target -> arr.remove(target) }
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
    fun `put after a seen-removed anchor names the nearest live slot`() = runTest {
        namesNearestLiveSlot { arr, anchor -> arr.put("z", anchor) }
    }

    @Test
    fun `insertBefore with a seen-removed anchor names the nearest live slot`() = runTest {
        namesNearestLiveSlot { arr, anchor -> arr.insertBefore(anchor, "z") }
    }

    @Test
    fun `moveAfter with a seen-removed anchor names the nearest live slot`() = runTest {
        namesNearestLiveSlot { arr, anchor -> arr.moveAfter(anchor, arr.idAt(1)) }
    }

    @Test
    fun `moveBefore with a seen-removed anchor names the nearest live slot`() = runTest {
        namesNearestLiveSlot { arr, anchor -> arr.moveBefore(anchor, arr.idAt(1)) }
    }

    /**
     * The order change accepted upstream as K1. An append made after a seen tail removal
     * anchors on the last live slot, so it lands before a concurrent, older insert at that
     * slot. Without the rule it anchors on the tombstone and lands after it:
     * ["a","b","y","e"].
     */
    @Test
    fun `append order after a seen tail removal (K1)`() = runTest {
        val t = newTrio()
        update(t.b) { it.removeAt(2) }
        sync(t.srv, true, t.b)
        update(t.c) { it.put("y", it.idAt(1)) }
        sync(t.srv, true, t.a)
        update(t.a) { it.put("e") }
        deliver(t)
        assertEquals("""["a","b","e","y"]""", arrJson(t.c))
    }

    /**
     * An undo of a put whose element this replica has seen removed is skipped, as in
     * yorkie-js-sdk's RemoveOperation under OpSource.UndoRedo. Sending the RemoveOperation
     * would name a node c has already collected.
     */
    @Test
    fun `undo of a put whose element was seen removed is a no-op`() = runTest {
        val t = newTrio()
        update(t.a) { it.put("d") }
        repeat(2) { sync(t.srv, true, t.a, t.b, t.c) }
        update(t.b) { it.removeAt(3) }
        sync(t.srv, true, t.b)
        window(t)
        t.a.document.history.undoAsync().await().getOrThrow()
        assertTrue(pendingOps(t.a).isEmpty(), "the skipped undo must not emit an operation")
        deliver(t)
        assertEquals("""["a","b","c"]""", arrJson(t.c))
    }

    @Test
    fun `undo of a primitive copied to another object converges`() = runTest {
        val srv = AdvServer()
        val (a, b) = newAdvClients(2)
        a.document.updateAsync { root, _ -> root.setNewObject("o") }.await().getOrThrow()
        a.document.updateAsync { root, _ ->
            root["a"] = 1
            root.getAs<JsonObject>("o")["b"] = root.getAs<JsonPrimitive>("a")
        }.await().getOrThrow()
        a.document.history.undoAsync().await().getOrThrow()
        sync(srv, true, a, b)
        assertEquals("""{"o":{}}""", b.document.toJson())
        assertEquals(b.document.toJson(), a.document.toJson())
    }

    @Test
    fun `undo of an array item copied to an object field converges`() = runTest {
        val srv = AdvServer()
        val (a, b) = newAdvClients(2)
        a.document.updateAsync { root, _ -> root.setNewArray("arr") }.await().getOrThrow()
        a.document.updateAsync { root, _ ->
            val arr = root.getAs<JsonArray>("arr")
            arr.put(1)
            root["a"] = arr[0] as JsonPrimitive
        }.await().getOrThrow()
        a.document.history.undoAsync().await().getOrThrow()
        sync(srv, true, a, b)
        assertEquals("""{"arr":[]}""", b.document.toJson())
        assertEquals(b.document.toJson(), a.document.toJson())
    }
}
