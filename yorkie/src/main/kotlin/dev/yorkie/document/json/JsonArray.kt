package dev.yorkie.document.json

import dev.yorkie.document.change.ChangeContext
import dev.yorkie.document.crdt.CrdtArray
import dev.yorkie.document.crdt.CrdtElement
import dev.yorkie.document.crdt.CrdtObject
import dev.yorkie.document.crdt.CrdtPrimitive
import dev.yorkie.document.crdt.ElementRht
import dev.yorkie.document.crdt.GCPair
import dev.yorkie.document.operation.AddOperation
import dev.yorkie.document.operation.ArraySetOperation
import dev.yorkie.document.operation.MoveOperation
import dev.yorkie.document.operation.RemoveOperation
import dev.yorkie.document.time.TimeTicket
import dev.yorkie.util.YorkieException
import java.util.Date

/**
 * [JsonArray] represents a JSON array, but unlike regular JSON, it has
 * [TimeTicket]s created by logical clock to resolve conflicts.
 */
public class JsonArray internal constructor(
    internal val context: ChangeContext,
    override val target: CrdtArray,
) : JsonElement(), Collection<JsonElement> {

    override val size: Int
        get() = target.length

    public operator fun get(index: Int): JsonElement {
        return getCrdtElement(index).toJsonElement(context)
    }

    public operator fun get(createdAt: TimeTicket): JsonElement {
        val element = target[createdAt] ?: throw YorkieException(
            code = YorkieException.Code.ErrInvalidArgument,
            errorMessage = "element not found: $createdAt",
        )
        return element.toJsonElement(context)
    }

    public fun getOrNull(index: Int): JsonElement? {
        return target[index]?.toJsonElement(context)
    }

    public fun getOrNull(createdAt: TimeTicket): JsonElement? {
        return target[createdAt]?.toJsonElement(context)
    }

    private fun getCrdtElement(index: Int): CrdtElement {
        return target[index] ?: throw YorkieException(
            code = YorkieException.Code.ErrInvalidArgument,
            errorMessage = "index out of bounds: $index",
        )
    }

    @Suppress("NON_PUBLIC_CALL_FROM_PUBLIC_INLINE")
    public inline fun <reified T : JsonElement> getAs(index: Int): T? {
        return target[index]?.toJsonElement(context)
    }

    @Suppress("NON_PUBLIC_CALL_FROM_PUBLIC_INLINE")
    public inline fun <reified T : JsonElement> getAs(createdAt: TimeTicket): T? {
        return target[createdAt]?.toJsonElement(context)
    }

    public fun put(value: Boolean, prevCreatedAt: TimeTicket? = null) =
        putPrimitive(value, prevCreatedAt)

    public fun put(value: Int, prevCreatedAt: TimeTicket? = null) =
        putPrimitive(value, prevCreatedAt)

    public fun put(value: Long, prevCreatedAt: TimeTicket? = null) =
        putPrimitive(value, prevCreatedAt)

    public fun put(value: Double, prevCreatedAt: TimeTicket? = null) =
        putPrimitive(value, prevCreatedAt)

    public fun put(value: String, prevCreatedAt: TimeTicket? = null) =
        putPrimitive(value, prevCreatedAt)

    public fun put(value: ByteArray, prevCreatedAt: TimeTicket? = null) =
        putPrimitive(value, prevCreatedAt)

    public fun put(value: Date, prevCreatedAt: TimeTicket? = null) =
        putPrimitive(value, prevCreatedAt)

    public fun put(value: JsonPrimitive, prevCreatedAt: TimeTicket? = null) =
        putPrimitive(value, prevCreatedAt)

    private fun putPrimitive(value: Any, prevCreatedAt: TimeTicket? = null) {
        // A JsonPrimitive may come from removeAt and still carry its removedAt, so it is
        // put as a new element with a new ticket, as yorkie-js-sdk does.
        val primitive = if (value is JsonPrimitive) {
            CrdtPrimitive(
                (value.target.deepCopy() as CrdtPrimitive).value,
                context.issueTimeTicket(),
            )
        } else {
            CrdtPrimitive(value, context.issueTimeTicket())
        }
        putCrdtElement(primitive, prevCreatedAt)
    }

    public fun putNewObject(prevCreatedAt: TimeTicket? = null): JsonObject {
        val obj = CrdtObject(context.issueTimeTicket(), memberNodes = ElementRht())
        putCrdtElement(obj, prevCreatedAt)
        return obj.toJsonElement(context)
    }

    public fun putNewArray(prevCreatedAt: TimeTicket? = null): JsonArray {
        val array = CrdtArray(context.issueTimeTicket())
        putCrdtElement(array, prevCreatedAt)
        return array.toJsonElement(context)
    }

    private fun putCrdtElement(value: CrdtElement, prevCreatedAt: TimeTicket? = null) {
        val prevCreated = prevCreatedAt?.let(::resolvePrevAnchor) ?: target.lastLiveCreatedAt
        target.insertAfter(prevCreated, value)
        context.registerElement(value, target)
        context.push(
            AddOperation(
                parentCreatedAt = target.createdAt,
                prevCreatedAt = prevCreated,
                value = value.deepCopy(),
                executedAt = value.createdAt,
            ),
        )
    }

    public operator fun set(index: Int, value: Int): JsonElement = setPrimitive(index, value)

    public operator fun set(index: Int, value: Boolean): JsonElement = setPrimitive(index, value)

    public operator fun set(index: Int, value: Long): JsonElement = setPrimitive(index, value)

    public operator fun set(index: Int, value: Double): JsonElement = setPrimitive(index, value)

    public operator fun set(index: Int, value: String): JsonElement = setPrimitive(index, value)

    public operator fun set(index: Int, value: ByteArray): JsonElement = setPrimitive(index, value)

    public operator fun set(index: Int, value: Date): JsonElement = setPrimitive(index, value)

    public fun setNewArray(index: Int): JsonArray {
        val createdAt = context.issueTimeTicket()
        val prevElement = getCrdtElement(index)
        val array = CrdtArray(createdAt)
        setValueInternal(prevElement, array, createdAt)
        return array.toJsonElement(context)
    }

    public fun setNewObject(index: Int): JsonObject {
        val createdAt = context.issueTimeTicket()
        val prevElement = getCrdtElement(index)
        val obj = CrdtObject(createdAt, memberNodes = ElementRht())
        setValueInternal(prevElement, obj, createdAt)
        return obj.toJsonElement(context)
    }

    private fun setPrimitive(index: Int, value: Any): JsonElement {
        val createdAt = context.issueTimeTicket()
        val prevElement = getCrdtElement(index)
        val element = CrdtPrimitive(value, createdAt)
        return setValueInternal(prevElement, element, createdAt)
    }

    public fun removeAt(index: Int): JsonElement? {
        val executedAt = context.issueTimeTicket()
        val deleted = target.removeByIndex(index, executedAt) ?: return null
        context.push(
            RemoveOperation(
                createdAt = deleted.createdAt,
                parentCreatedAt = target.createdAt,
                executedAt = executedAt,
            ),
        )
        context.registerRemovedElement(deleted)
        return deleted.toJsonElement(context)
    }

    /**
     * Removes the element of the given [createdAt]. An element this replica has already seen
     * removed is gone, and a peer may have collected it, so removing it again produces no
     * operation and consumes no ticket; the removed element is returned. An unknown
     * [createdAt] still throws.
     */
    public fun remove(createdAt: TimeTicket): JsonElement {
        target.getByID(createdAt)?.takeIf { it.isRemoved }?.let {
            return it.toJsonElement(context)
        }
        val executedAt = context.issueTimeTicket()
        val deleted = target.delete(createdAt, executedAt)
        context.push(
            RemoveOperation(
                createdAt = deleted.createdAt,
                parentCreatedAt = target.createdAt,
                executedAt = executedAt,
            ),
        )
        context.registerRemovedElement(deleted)
        return deleted.toJsonElement(context)
    }

    public fun moveAfter(prevCreatedAt: TimeTicket, createdAt: TimeTicket) {
        moveInternal(prevCreatedAt, createdAt)
    }

    public fun moveBefore(nextCreatedAt: TimeTicket, createdAt: TimeTicket) {
        // Check the target first: resolving `next` of a removed target must not throw.
        if (isRemovedTarget(createdAt)) return
        moveInternal(target.getPrevCreatedAt(nextCreatedAt), createdAt)
    }

    public fun moveFront(createdAt: TimeTicket) {
        moveInternal(target.head.createdAt, createdAt)
    }

    public fun moveLast(createdAt: TimeTicket) {
        moveInternal(target.lastLiveCreatedAt, createdAt)
    }

    /**
     * Returns whether this array holds [createdAt] as an element this replica has seen removed.
     * An element it does not hold at all is left to the lookup that follows, which reports it.
     */
    private fun isRemovedTarget(createdAt: TimeTicket): Boolean {
        return target.getByID(createdAt)?.isRemoved == true
    }

    /**
     * Moves [createdAt] after [prevCreatedAt]. A target this replica has seen removed is left
     * where it is and nothing is produced: a peer may already have collected it. This guards
     * the local producer only; a remote [MoveOperation] still applies whatever arrives.
     */
    private fun moveInternal(prevCreatedAt: TimeTicket, createdAt: TimeTicket) {
        if (isRemovedTarget(createdAt)) return
        val executedAt = context.issueTimeTicket()
        // Convert the anchor from element identity to its current position identity for the
        // operation wire format. Falls back to the input when it is already a position key
        // (e.g. dummy head, or a position key from getPrevCreatedAt/lastLiveCreatedAt).
        val prevPosCreatedAt = resolvePrevAnchor(prevCreatedAt)
        context.push(
            MoveOperation(
                parentCreatedAt = target.createdAt,
                prevCreatedAt = prevPosCreatedAt,
                createdAt = createdAt,
                executedAt = executedAt,
            ),
        )
        // Register the displaced dead position node on the clone, the local twin of
        // MoveOperation.execute's root-side registration: without it, the clone's
        // docSize/garbageLength drifts from the root, and the clone keeps a node the
        // root purges on GC, which re-diverges a later set's anchor resolution.
        val (deadNode, movedDiff) = target.moveAfter(prevPosCreatedAt, createdAt, executedAt)
        // The `movedAt` stamp is part of the moved element's size; see
        // CrdtRoot.accMovedElement for why it cannot simply go to live.
        // Unfiltered lookup (JS `target.getByID`, 8fb5a71c): [createdAt] may
        // already be removed (e.g. moving an already-deleted element's id),
        // and the filtered `target[createdAt]` answers null for it.
        context.accMovedElement(target.getByID(createdAt)!!, movedDiff)
        if (deadNode != null) {
            // gcOnlySize: never counted in live, mirrors JS array.ts (see moveInternal).
            context.registerGCPair(
                GCPair(target.getRGATreeList(), deadNode, gcOnlySize = deadNode.dataSize),
            )
        }
    }

    /**
     * Returns the current position identity for [createdAt], or [createdAt] itself when it
     * is not an element key (already a position identity).
     */
    private fun posCreatedAtOrSelf(createdAt: TimeTicket): TimeTicket {
        return runCatching { target.posCreatedAt(createdAt) }.getOrDefault(createdAt)
    }

    /**
     * Returns the position identity to anchor an insert or a move after the element of
     * [prevCreatedAt]. An element this replica has seen removed is a slot a peer may already
     * have collected, so the anchor re-resolves to the nearest live element before it (or the
     * head), as `moveBefore` resolves a removed `next`. Otherwise the element identity is
     * converted to its current position identity (a moved element's original slot is dead).
     * See "seen implies never referenced again" in Yorkie's garbage-collection design.
     */
    private fun resolvePrevAnchor(prevCreatedAt: TimeTicket): TimeTicket {
        val prev = target.getByID(prevCreatedAt)
        if (prev != null && prev.isRemoved) {
            return target.getPrevCreatedAt(prev.createdAt)
        }
        return posCreatedAtOrSelf(prevCreatedAt)
    }

    /**
     * `setValue` sets the element of the given index.
     */
    private fun setValueInternal(
        prevElement: CrdtElement,
        element: CrdtElement,
        createdAt: TimeTicket,
    ): JsonElement {
        val copiedValue = element.deepCopy()
        context.push(
            ArraySetOperation(
                createdAt = prevElement.createdAt,
                value = copiedValue,
                parentCreatedAt = target.createdAt,
                executedAt = createdAt,
            ),
        )

        // Register the element this set displaced on the clone too, the local
        // twin of ArraySetOperation.execute's root-side registration (see its
        // NOTE comments): without it, the clone's docSize diverges from the
        // root, since the root path was fixed to charge the displaced element
        // to gc while the clone kept discarding it.
        val removed = target.set(prevElement.createdAt, element, createdAt)
        context.registerElement(element, target)
        context.registerRemovedElement(removed)

        return target.toJsonElement(context)
    }

    /**
     * `insertIntegerAfter` inserts a value after the given index.
     */
    public fun insertIntegerAfter(index: Int, value: Int): JsonElement {
        val prev = target[index]
            ?: throw YorkieException(
                code = YorkieException.Code.ErrInvalidArgument,
                errorMessage = "index out of bounds: $index",
            )

        val ticket = context.issueTimeTicket()
        val element = CrdtPrimitive(
            _value = value,
            createdAt = ticket,
        )
        val anchor = resolvePrevAnchor(prev.createdAt)
        target.insertAfter(anchor, element)
        context.registerElement(element, target)
        context.push(
            AddOperation(
                prevCreatedAt = anchor,
                value = element.deepCopy(),
                parentCreatedAt = target.createdAt,
                executedAt = ticket,
            ),
        )

        return target.toJsonElement(context)
    }

    /**
     * `insertBefore` inserts a value before the given next element.
     */
    public fun insertBefore(nextCreatedAt: TimeTicket, value: Any) {
        putPrimitive(value, target.getPrevCreatedAt(nextCreatedAt))
    }

    /**
     * `moveAfterByIndex` moves the element after the given index.
     */
    public fun moveAfterByIndex(prevIndex: Int, targetIndex: Int) {
        val prevElem = target[prevIndex]
            ?: throw YorkieException(
                code = YorkieException.Code.ErrInvalidArgument,
                errorMessage = "index out of bounds: $prevIndex",
            )

        val targetElem = target[targetIndex]
            ?: throw YorkieException(
                code = YorkieException.Code.ErrInvalidArgument,
                errorMessage = "index out of bounds: $targetIndex",
            )

        val ticket = context.issueTimeTicket()
        val prevPosCreatedAt = posCreatedAtOrSelf(prevElem.createdAt)
        context.push(
            MoveOperation(
                prevCreatedAt = prevPosCreatedAt,
                createdAt = targetElem.createdAt,
                parentCreatedAt = target.createdAt,
                executedAt = ticket,
            ),
        )
        // Register the displaced dead position node on the clone (see moveInternal).
        val (deadNode, movedDiff) = target.moveAfter(prevPosCreatedAt, targetElem.createdAt, ticket)
        // The `movedAt` stamp is part of the moved element's size; see
        // CrdtRoot.accMovedElement for why it cannot simply go to live.
        // Unfiltered lookup -- see moveInternal's matching comment.
        context.accMovedElement(target.getByID(targetElem.createdAt)!!, movedDiff)
        if (deadNode != null) {
            // gcOnlySize: never counted in live (see moveInternal).
            context.registerGCPair(
                GCPair(target.getRGATreeList(), deadNode, gcOnlySize = deadNode.dataSize),
            )
        }
    }

    override fun contains(element: JsonElement): Boolean {
        return target.asSequence().map { it.toJsonElement<JsonElement>(context) }.contains(element)
    }

    override fun containsAll(elements: Collection<JsonElement>): Boolean {
        return target.map { it.toJsonElement<JsonElement>(context) }.containsAll(elements)
    }

    override fun isEmpty(): Boolean {
        return target.length == 0
    }

    override fun iterator(): Iterator<JsonElement> {
        return JsonArrayIterator(context, target)
    }

    /**
     * Returns an iterator over wrapped [JsonElement] entries, exposing CRDT
     * metadata via [JsonElement.id] and the typed subclass ([JsonPrimitive],
     * [JsonObject], [JsonArray], [JsonText], [JsonCounter], [JsonTree]).
     * Mirrors the JS SDK's `elements()` method added in PR #1178.
     */
    public fun elements(): Iterator<JsonElement> = iterator()

    private class JsonArrayIterator(
        private val context: ChangeContext,
        target: CrdtArray,
    ) : Iterator<JsonElement> {
        private val targetIterator = target.iterator()

        override fun hasNext(): Boolean {
            return targetIterator.hasNext()
        }

        override fun next(): JsonElement {
            return targetIterator.next().toJsonElement(context)
        }
    }
}
