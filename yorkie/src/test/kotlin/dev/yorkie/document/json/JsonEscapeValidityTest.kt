package dev.yorkie.document.json

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import dev.yorkie.document.Document
import dev.yorkie.document.crdt.TreeElementNode
import dev.yorkie.document.json.TreeBuilder.element
import dev.yorkie.document.json.TreeBuilder.text
import java.io.StringReader
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * `Document.toJson` must be parseable JSON whatever the document holds. A Tree node's text, type
 * and attributes used to be interpolated unescaped, so a `"` or `\` in tree text broke the whole
 * document's JSON (the chat example reads a public room through `toJson`). Control characters
 * and lone surrogates are also escaped now, as JS `JSON.stringify` does.
 */
class JsonEscapeValidityTest {

    private val nasty = "q\"uote \\ back\\slash \n nl \t tab \u0001 ctl \u001f end   ls"

    /**
     * Parses [json] and also rejects a raw control character anywhere in it: Gson accepts them
     * inside strings even in strict mode, so a parse alone would not tell escaped from raw.
     */
    private fun parse(json: String): JsonObject {
        val raw = json.firstOrNull { it < ' ' }
        assertNull(raw, "raw control character U+%04X in %s".format(raw?.code ?: 0, json))
        val reader = JsonReader(StringReader(json)).apply { isLenient = false }
        return Gson().getAdapter(JsonElement::class.java).read(reader).asJsonObject
    }

    @Test
    fun `tree text with quotes backslashes and control characters stays valid json`() = runTest {
        val doc = Document("test-doc")
        doc.updateAsync { root, _ ->
            root.setNewTree("t", element("doc") { element("p") { text { nasty } } })
        }.await()

        val tree = parse(doc.toJson()).getAsJsonObject("t")
        val text = tree.getAsJsonArray("children")[0].asJsonObject
            .getAsJsonArray("children")[0].asJsonObject
        assertEquals("text", text["type"].asString)
        assertEquals(nasty, text["value"].asString)
        doc.close()
    }

    @Test
    fun `tree element type and attributes are escaped`() = runTest {
        val doc = Document("test-doc")
        doc.updateAsync { root, _ ->
            root.setNewTree(
                "t",
                element("doc") {
                    element("p") {
                        attrs { mapOf("k\"ey\\" to "v\"al\\ue\u0002") }
                        text { "x" }
                    }
                },
            )
        }.await()

        val p = parse(doc.toJson()).getAsJsonObject("t").getAsJsonArray("children")[0].asJsonObject
        assertEquals("p", p["type"].asString)
        assertEquals("v\"al\\ue\u0002", p.getAsJsonObject("attributes")["k\"ey\\"].asString)
        doc.close()
    }

    @Test
    fun `tree node toString escapes its type`() {
        val node = TreeElementNode(type = "a\"b\\c")
        val parsed = parse(node.toString())
        assertEquals("a\"b\\c", parsed["type"].asString)
    }

    @Test
    fun `primitive text and object keys with control characters stay valid json`() = runTest {
        val doc = Document("test-doc")
        doc.updateAsync { root, _ ->
            root["a\u0001key"] = nasty
            root.setNewText("txt").edit(0, 0, nasty)
            root.setNewObject("o")["k\"\u0003"] = nasty
        }.await()

        val json = parse(doc.toJson())
        assertEquals(nasty, json["a\u0001key"].asString)
        assertEquals(nasty, json.getAsJsonArray("txt")[0].asJsonObject["val"].asString)
        assertEquals(nasty, json.getAsJsonObject("o")["k\"\u0003"].asString)
        doc.close()
    }

    @Test
    fun `a lone surrogate is escaped and a valid pair is kept`() {
        assertEquals("\\ud800", escapeString("\ud800"))
        assertEquals("\\udc00x", escapeString("\udc00x"))
        assertEquals("😀", escapeString("😀"))
        assertEquals("\\u0000\\u001f", escapeString("\u0000\u001f"))
        assertEquals("\\\\ \\\" \\n", escapeString("\\ \" \n"))
    }
}
