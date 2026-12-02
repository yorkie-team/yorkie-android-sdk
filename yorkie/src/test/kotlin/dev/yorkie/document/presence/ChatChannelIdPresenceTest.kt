package dev.yorkie.document.presence

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/**
 * Pins what the chat example (`examples/chat`) relies on for the channel id it publishes in
 * presence: an id that is not JSON round-trips exactly, and an id that is JSON cannot be sent as a
 * string at all. The example's `isUsableChannelId` therefore drops ids such as `123` or `true`.
 *
 * The id lists below are the same ones `ChatModelTest` feeds to the example's `readChannels`
 * (its test `read_channels_drops_ids_that_are_json...`); keep the two in step, since the example
 * cannot call `PresenceValue.isJson` and checks the same rule with a regex.
 */
class ChatChannelIdPresenceTest {

    private fun roundTrip(value: String) =
        PresenceValue.decodeFromWire(PresenceValue.encodeForWire(value))

    @Test
    fun `a channel id that is not JSON goes out as a string and reads back unchanged`() {
        listOf("general", "design", "12-3", "a1", "true-story", "nul", "-", "1-2").forEach {
            assertFalse(PresenceValue.isJson(it), it)
            assertEquals("\"$it\"", PresenceValue.encodeForWire(it), it)
            assertEquals(it, roundTrip(it), it)
        }
    }

    @Test
    fun `a channel id that is JSON is sent as a number a boolean or null`() {
        listOf("123", "-1", "0", "true", "false", "null", "1e5").forEach {
            assertTrue(PresenceValue.isJson(it), it)
            assertEquals(it, PresenceValue.encodeForWire(it), it)
        }
    }

    @Test
    fun `a JSON string literal cannot be used to send such an id as a string`() {
        // Encoded again, so a peer decodes the literal text, quote characters included.
        val wire = PresenceValue.encodeForWire("\"123\"")
        assertEquals("\"\\\"123\\\"\"", wire)
        assertEquals("\"123\"", PresenceValue.decodeFromWire(wire))
    }
}
