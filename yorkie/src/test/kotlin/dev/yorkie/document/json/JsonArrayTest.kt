package dev.yorkie.document.json

import dev.yorkie.document.change.ChangeContext
import dev.yorkie.document.change.ChangeID
import dev.yorkie.document.crdt.CrdtArray
import dev.yorkie.document.crdt.CrdtObject
import dev.yorkie.document.crdt.CrdtPrimitive
import dev.yorkie.document.crdt.CrdtRoot
import dev.yorkie.document.crdt.ElementRht
import dev.yorkie.document.operation.AddOperation
import dev.yorkie.document.operation.MoveOperation
import dev.yorkie.document.time.TimeTicket
import dev.yorkie.util.YorkieException
import dev.yorkie.util.totalDataSize
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class JsonArrayTest {

    private lateinit var target: JsonArray

    @Before
    fun setUp() {
        val obj = CrdtObject(TimeTicket.InitialTimeTicket, memberNodes = ElementRht())
        val array = CrdtArray(TimeTicket.InitialTimeTicket)
        target = JsonArray(
            ChangeContext(ChangeID.InitialChangeID, CrdtRoot(obj)),
            array,
        )
    }

    @Test
    fun `should put values and elements`() {
        val jsonPrimitive = JsonPrimitive(CrdtPrimitive("json", TimeTicket.InitialTimeTicket))
        target.apply {
            put(false)
            put(0)
            put(1L)
            put(2.0)
            put("string")
            put("byte array".toByteArray())
            put(Date(1_000))
            put(jsonPrimitive)
            putNewArray().put(1)
            putNewObject().setNewArray("array")
        }
        assertTrue(target.any { (it as? JsonPrimitive)?.value == "json" })
        assertEquals(
            """[false,0,1,2.0,"string","Ynl0ZSBhcnJheQ==","1970-01-01T00:00:01.000Z"""" +
                ""","json",[1],{"array":[]}]""".trimMargin(),
            target.toJson(),
        )
    }

    @Test
    fun `should put values and elements with prevCreatedAt`() {
        val inserted = listOf(
            target.putNewArray(),
            target.putNewObject().apply {
                set("k1", "v1")
            },
        )
        assertEquals("""[[],{"k1":"v1"}]""", target.toJson())
        assertTrue(target.containsAll(inserted))

        val array = assertIs<JsonArray>(inserted.first())
        target.put(1, array.id)
        assertEquals("""[[],1,{"k1":"v1"}]""", target.toJson())

        val obj = assertIs<JsonObject>(inserted.last())
        target.put(false, obj.id)
        assertEquals("""[[],1,{"k1":"v1"},false]""", target.toJson())
    }

    @Test
    fun `should remove elements using index`() {
        target.apply {
            put(0)
            putNewArray().put("value")
        }
        assertEquals("""[0,["value"]]""", target.toJson())

        assertIs<JsonPrimitive>(target.removeAt(0))
        assertEquals("""[["value"]]""", target.toJson())

        assertNull(target.removeAt(3))
        assertEquals("""[["value"]]""", target.toJson())

        assertIs<JsonArray>(target.removeAt(0))
        assertTrue(target.isEmpty())
    }

    @Test
    fun `should remove elements using TimeTicket`() {
        val obj = target.putNewObject()
        assertIs<JsonObject>(target.last())
        assertTrue(target.isNotEmpty())

        target.remove(obj.target.createdAt)
        assertTrue(target.isEmpty())

        assertThrows(YorkieException::class.java) {
            target.remove(TimeTicket.MaxTimeTicket)
        }
    }

    @Test
    fun `should handle moveAfter`() {
        target.apply {
            put(1)
            put(2)
            put(3)
        }
        assertEquals("[1,2,3]", target.toJson())

        val firstElement = requireNotNull(target.getAs<JsonPrimitive>(0))
        val lastElement = requireNotNull(target.getAs<JsonPrimitive>(2))
        target.moveAfter(lastElement.id, firstElement.id)
        assertEquals("[2,3,1]", target.toJson())
    }

    @Test
    fun `should handle moveBefore`() {
        target.apply {
            put(1)
            put(2)
            put(3)
        }
        assertEquals("[1,2,3]", target.toJson())

        val firstElement = requireNotNull(target.getAs<JsonPrimitive>(0))
        val lastElement = requireNotNull(target.getAs<JsonPrimitive>(2))
        target.moveBefore(lastElement.id, firstElement.id)
        assertEquals("[2,1,3]", target.toJson())
    }

    @Test
    fun `should handle moveFront`() {
        target.apply {
            put(1)
            put(2)
            put(3)
        }
        assertEquals("[1,2,3]", target.toJson())

        val lastElement = requireNotNull(target.getAs<JsonPrimitive>(2))
        target.moveFront(lastElement.id)
        assertEquals("[3,1,2]", target.toJson())
    }

    @Test
    fun `should handle moveLast`() {
        target.apply {
            put(1)
            put(2)
            put(3)
        }
        assertEquals("[1,2,3]", target.toJson())

        val firstElement = requireNotNull(target.getAs<JsonPrimitive>(0))
        target.moveLast(firstElement.id)
        assertEquals("[2,3,1]", target.toJson())
    }

    // JS SDK v0.7.31 (#1580) dropped the #1392 producer behaviour: a local move of an element
    // this replica has seen removed produces nothing. The remote apply path
    // (MoveOperation.execute) still books such a move to gc.
    @Test
    fun `moveFront of an already-removed element produces nothing`() {
        target.apply {
            put(1)
            put(2)
            put(3)
        }
        val removedElement = requireNotNull(target.getAs<JsonPrimitive>(2))
        target.remove(removedElement.id)
        assertEquals("[1,2]", target.toJson())

        val gcBeforeMove = totalDataSize(target.context.root.docSize.gc)
        val opsBefore = pendingOperations().size
        val ticketBefore = target.context.lastTimeTicket

        target.moveFront(removedElement.id)

        assertEquals("[1,2]", target.toJson(), "the removed element must stay out of the live view")
        assertEquals(gcBeforeMove, totalDataSize(target.context.root.docSize.gc))
        assertEquals(opsBefore, pendingOperations().size)
        assertEquals(ticketBefore, target.context.lastTimeTicket)
    }

    @Test
    fun `should return null when index for get function does not exist`() {
        assertNull(target.getOrNull(0))
    }

    @Test
    fun `should return null when index for getAs function does not exist`() {
        assertNull(target.getAs(0))
    }

    @Test
    fun `should return null when TimeTicket for get function does not exist`() {
        assertNull(target.getOrNull(TimeTicket.MaxTimeTicket))
    }

    @Test
    fun `should return null when TimeTicket for getAs function does not exist`() {
        assertNull(target.getAs(TimeTicket.MaxTimeTicket))
    }

    @Test
    fun `elements returns wrapped JsonElement entries in array order`() {
        // given: primitives and a nested object mixed in one array
        target.apply {
            put(1)
            put("two")
            putNewObject().set("k", "v")
        }

        // when
        val elements = target.elements().asSequence().toList()

        // then: each yielded entry is the typed wrapper, in insertion order
        assertEquals(3, elements.size)
        assertEquals(1, assertIs<JsonPrimitive>(elements[0]).value)
        assertEquals("two", assertIs<JsonPrimitive>(elements[1]).value)
        assertIs<JsonObject>(elements[2])
    }

    @Test
    fun `should return requested type with getAs`() {
        target.put(0)
        val get = assertIs<JsonPrimitive>(target[0])
        assertEquals(0, get.value)

        val getAs = assertIs<JsonPrimitive>(target.getAs<JsonPrimitive>(0))
        assertEquals(0, getAs.value)

        assertThrows(TypeCastException::class.java) {
            target.getAs<JsonArray>(0)
        }
    }

    private fun pendingOperations() = target.context.toChange().operations

    @Test
    fun `insertIntegerAfter a moved element anchors on its current slot`() {
        target.apply {
            put(1)
            put(2)
            put(3)
        }
        val first = requireNotNull(target.getAs<JsonPrimitive>(0))
        target.moveLast(first.id)
        assertEquals("[2,3,1]", target.toJson())

        target.insertIntegerAfter(2, 9)

        assertEquals("[2,3,1,9]", target.toJson())
        val add = pendingOperations().last() as AddOperation
        assertEquals(target.target.posCreatedAt(first.id), add.prevCreatedAt)
    }

    @Test
    fun `put with the id of a moved element anchors on its current slot`() {
        target.apply {
            put(1)
            put(2)
            put(3)
        }
        val first = requireNotNull(target.getAs<JsonPrimitive>(0))
        target.moveLast(first.id)
        assertEquals("[2,3,1]", target.toJson())

        target.put(9, first.id)

        assertEquals("[2,3,1,9]", target.toJson())
        val add = pendingOperations().last() as AddOperation
        assertEquals(target.target.posCreatedAt(first.id), add.prevCreatedAt)
    }

    @Test
    fun `moveAfter with the id of a moved prev names its current slot`() {
        target.apply {
            put(1)
            put(2)
            put(3)
        }
        val first = requireNotNull(target.getAs<JsonPrimitive>(0))
        val second = requireNotNull(target.getAs<JsonPrimitive>(1))
        target.moveLast(first.id)
        assertEquals("[2,3,1]", target.toJson())

        target.moveAfter(first.id, second.id)

        assertEquals("[3,1,2]", target.toJson())
        val move = pendingOperations().last() as MoveOperation
        assertEquals(target.target.posCreatedAt(first.id), move.prevCreatedAt)
    }

    @Test
    fun `remove of an already-removed element returns it and produces no operation`() {
        target.apply {
            put(1)
            put(2)
        }
        val removed = requireNotNull(target.getAs<JsonPrimitive>(1))
        target.remove(removed.id)
        val opsBefore = pendingOperations().size
        val ticketBefore = target.context.lastTimeTicket
        val gcBefore = totalDataSize(target.context.root.docSize.gc)

        val again = target.remove(removed.id)

        assertEquals(removed.id, again.id)
        assertEquals(opsBefore, pendingOperations().size)
        assertEquals(ticketBefore, target.context.lastTimeTicket)
        assertEquals(gcBefore, totalDataSize(target.context.root.docSize.gc))
    }

    @Test
    fun `moveBefore of a removed target with an unknown next is a silent no-op`() {
        target.apply {
            put(1)
            put(2)
        }
        val removed = requireNotNull(target.getAs<JsonPrimitive>(1))
        target.remove(removed.id)
        val opsBefore = pendingOperations().size
        val ticketBefore = target.context.lastTimeTicket

        target.moveBefore(createTimeTicket(), removed.id)

        assertEquals(opsBefore, pendingOperations().size)
        assertEquals(ticketBefore, target.context.lastTimeTicket)
        assertEquals("[1]", target.toJson())
    }

    @Test
    fun `a move or remove of a removed target consumes no ticket`() {
        target.apply {
            put(1)
            put(2)
            put(3)
        }
        val head = requireNotNull(target.getAs<JsonPrimitive>(0))
        val removed = requireNotNull(target.getAs<JsonPrimitive>(2))
        target.remove(removed.id)
        val opsBefore = pendingOperations().size
        val ticketBefore = target.context.lastTimeTicket

        target.moveFront(removed.id)
        target.moveLast(removed.id)
        target.moveAfter(head.id, removed.id)
        target.moveBefore(head.id, removed.id)
        target.remove(removed.id)

        assertEquals(opsBefore, pendingOperations().size)
        assertEquals(ticketBefore, target.context.lastTimeTicket)
    }

    private fun createTimeTicket() = TimeTicket(999, 0u, "000000000000000000000009")

    /**
     * Putting back a primitive taken from removeAt builds a new element with a new ticket,
     * as yorkie-js-sdk does, so it is live and lands at the tail.
     */
    @Test
    fun `should put a removed primitive back as a new element`() {
        target.apply {
            put(1)
            put(2)
            put(3)
        }
        val removed = target.removeAt(0) as JsonPrimitive
        target.put(removed)
        target.put(4)

        assertEquals("[2,3,1,4]", target.toJson())
        val readded = target[2] as JsonPrimitive
        assertEquals(1, readded.value)
        assertTrue(readded.id != removed.id, "the re-added element must get a new ticket")
    }
}
