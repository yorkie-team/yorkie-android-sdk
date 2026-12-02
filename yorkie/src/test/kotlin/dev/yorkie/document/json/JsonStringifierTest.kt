package dev.yorkie.document.json

import com.google.gson.JsonParser
import dev.yorkie.document.Document
import dev.yorkie.document.crdt.CrdtPrimitive
import dev.yorkie.document.time.TimeTicket
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.Test

class JsonStringifierTest {

    @Test
    fun `should serialize bytes primitive as base64 string`() {
        // given
        val primitive = CrdtPrimitive(byteArrayOf(65, 66), TimeTicket.InitialTimeTicket)

        // when
        val json = primitive.toJson()

        // then
        assertEquals(""""QUI="""", json)
    }

    @Test
    fun `should serialize empty bytes primitive as empty string`() {
        // given
        val primitive = CrdtPrimitive(byteArrayOf(), TimeTicket.InitialTimeTicket)

        // when
        val json = primitive.toJson()

        // then
        assertEquals("\"\"", json)
    }

    @Test
    fun `should serialize date primitive as iso 8601 string`() {
        // given
        val primitive = CrdtPrimitive(Date(1_000L), TimeTicket.InitialTimeTicket)

        // when
        val json = primitive.toJson()

        // then
        assertEquals(""""1970-01-01T00:00:01.000Z"""", json)
    }

    private suspend fun jsonOf(block: (JsonObject) -> Unit): String {
        val document = Document("stringifier")
        document.updateAsync { root, _ -> block(root) }.await().getOrThrow()
        return document.toJson().also { document.close() }
    }

    @Test
    fun `should serialize empty containers`() = runTest {
        val json = jsonOf { root ->
            root.setNewArray("a")
            root.setNewObject("o")
        }
        assertEquals("""{"a":[],"o":{}}""", json)
    }

    @Test
    fun `should separate array elements and skip removed ones`() = runTest {
        val json = jsonOf { root ->
            with(root.setNewArray("a")) {
                put(1)
                put("two")
                putNewObject().set("k", true)
                putNewArray().put(3)
                put(4)
            }
        }
        assertEquals("""{"a":[1,"two",{"k":true},[3],4]}""", json)

        val document = Document("stringifier-removed")
        document.updateAsync { root, _ ->
            with(root.setNewArray("a")) {
                put(1)
                put(2)
                put(3)
            }
            with(root.setNewObject("o")) {
                set("x", 1)
                set("y", 2)
            }
        }.await().getOrThrow()
        document.updateAsync { root, _ ->
            root.getAs<JsonArray>("a").removeAt(2)
            root.getAs<JsonObject>("o").remove("y")
        }.await().getOrThrow()
        assertEquals("""{"a":[1,2],"o":{"x":1}}""", document.toJson())
        document.close()
    }

    @Test
    fun `should serialize nested containers`() = runTest {
        val json = jsonOf { root ->
            root.setNewObject("o").setNewObject("n").setNewArray("a").apply {
                put(1)
                putNewObject().setNewArray("deep")
            }
        }
        assertEquals("""{"o":{"n":{"a":[1,{"deep":[]}]}}}""", json)
    }

    @Test
    fun `should serialize large containers in linear time`() = runTest {
        val size = 20_000
        val json = jsonOf { root ->
            with(root.setNewArray("a")) {
                repeat(size) { put(it) }
            }
            with(root.setNewObject("o")) {
                repeat(size) { set("k$it", it) }
            }
        }
        val parsed = JsonParser.parseString(json).asJsonObject
        assertEquals(size, parsed.getAsJsonArray("a").size())
        assertEquals(size, parsed.getAsJsonObject("o").size())
        assertTrue(json.startsWith("""{"a":[0,1,2,"""))

        val document = Document("stringifier-large")
        document.updateAsync { root, _ ->
            with(root.setNewArray("a")) { repeat(size) { put(it) } }
            with(root.setNewObject("o")) { repeat(size) { set("k$it", it) } }
        }.await().getOrThrow()
        val start = System.nanoTime()
        val again = document.toJson()
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        document.close()
        assertEquals(json, again)
        // Quadratic stringification took seconds for this size; linear takes tens of ms.
        assertTrue(elapsedMs < 1_500, "toJson took $elapsedMs ms")
    }
}
