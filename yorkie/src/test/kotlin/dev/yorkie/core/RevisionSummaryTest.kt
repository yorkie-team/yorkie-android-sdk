package dev.yorkie.core

import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Test

/** Callers compiled before `serverSeq` and `epoch` were added link against these signatures. */
class RevisionSummaryTest {
    private val type = RevisionSummary::class.java
    private val string = String::class.java
    private val oldFields = arrayOf(string, string, string, string, Date::class.java)
    private val createdAt = Date(1_781_222_400_000)
    private val revision = RevisionSummary("id", "label", "desc", "{}", createdAt, 42, 3)

    @Test
    fun `should keep the five-argument constructor`() {
        val created = type.getConstructor(*oldFields)
            .newInstance("id", "label", "desc", "{}", createdAt)

        assertEquals(revision.copy(serverSeq = 0, epoch = 0), created)
    }

    @Test
    fun `should keep the five-argument copy and preserve the anchor`() {
        val copied = type.getMethod("copy", *oldFields)
            .invoke(revision, "id", "renamed", "desc", "{}", createdAt)

        assertEquals(revision.copy(label = "renamed"), copied)
    }

    /** What `copy(label = "renamed")` compiled to: bit 1 (label) is the only argument passed. */
    @Test
    fun `should keep the copy with defaults that Kotlin callers compiled against`() {
        val parameters = arrayOf(type, *oldFields, Int::class.java, Any::class.java)
        val copied = type.getMethod("copy\$default", *parameters)
            .invoke(null, revision, null, "renamed", null, null, null, 0b11101, null)

        assertEquals(revision.copy(label = "renamed"), copied)
    }
}
