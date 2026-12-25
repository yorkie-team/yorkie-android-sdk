package dev.yorkie.document.crdt

import dev.yorkie.document.time.TimeTicket
import dev.yorkie.document.time.TimeTicket.Companion.InitialTimeTicket
import dev.yorkie.document.time.TimeTicket.Companion.TIME_TICKET_SIZE
import dev.yorkie.util.DataSize
import dev.yorkie.util.TreeList
import dev.yorkie.util.TreeListNode
import dev.yorkie.util.TreeListValue
import dev.yorkie.util.YorkieException

/**
 * [RgaTreeList] is a replicated growable array using an LWW position register so that
 * concurrent array moves converge.
 *
 * Each element has a stable identity held in [ElementEntry], separate from its current
 * position slot ([Node]). When two concurrent moves target the same element the one with
 * the later `executedAt` wins; the old position becomes a *dead position node*
 * (`elementEntry == null`, `positionRemovedAt` set, length 0) that is garbage-collected.
 */
internal class RgaTreeList : Iterable<RgaTreeList.Node>, GCParent<RgaTreeList.Node> {
    private val dummyHead = Node.createDummy()

    var last: Node = dummyHead
        private set

    private val nodeMapByIndex = TreeList(dummyHead.indexNode)

    /**
     * Maps a position node's `positionCreatedAt` to the node itself.
     */
    private val nodeMapByPositionCreatedAt = mutableMapOf<TimeTicket, Node>().apply {
        set(dummyHead.positionCreatedAt, dummyHead)
    }

    /**
     * Maps an element's `createdAt` to its [ElementEntry].
     */
    private val elementMapByCreatedAt = mutableMapOf<TimeTicket, ElementEntry>()

    val length
        get() = nodeMapByIndex.length

    val head
        get() = dummyHead.value

    /**
     * Returns the position identity of the last node, which may be a slot this replica has
     * seen dead. Not safe as an anchor for a producer: use [lastLiveCreatedAt].
     */
    val lastCreatedAt
        get() = last.positionCreatedAt

    /**
     * Returns the position identity of the last slot holding a live element, or the dummy
     * head when there is none. Unlike [lastCreatedAt] it never names a slot this replica has
     * seen dead, so it is the anchor an append produces: a peer may already have collected a
     * dead tail slot ("seen implies never referenced again", yorkie#2443).
     */
    val lastLiveCreatedAt: TimeTicket
        get() = ((if (length > 0) getByIndex(length - 1) else null) ?: dummyHead).positionCreatedAt

    /**
     * Returns the value of the last live node, skipping bare position nodes
     * (created by moveAfter/addDeadPosition) that have no element. Falls back
     * to the dummy head's value on an empty list.
     */
    val lastElement: CrdtElement
        get() {
            var node = last
            while (node.elementEntry == null && node != dummyHead) {
                node = requireNotNull(node.prev)
            }
            return node.value
        }

    /**
     * Adds a new node with [value] after the last node.
     *
     * The anchor must be the last node's POSITION identity
     * ([last]`.positionCreatedAt`), not its element identity
     * ([CrdtElement.createdAt]). When the last element was moved here, the
     * two differ: [insertAfter] resolves `nodeMapByPositionCreatedAt`
     * first, where the element's `createdAt` still keys its now-dead
     * original position node (dead positions are retained as stable
     * anchors). Anchoring on element identity would therefore append after
     * that stale dead slot instead of the tail, and since each appended
     * element carries the newest ticket the RGA forward-skip never
     * advances — so every append lands immediately after the same anchor,
     * reversing the appended run (yorkie-js-sdk#1332, yorkie#1948). This
     * path is reached solely via snapshot restore, through
     * PBJsonArray.toCrdtArray in ElementConverter.kt.
     */
    fun insert(value: CrdtElement) {
        insertAfter(last.positionCreatedAt, value)
    }

    /**
     * Adds a new node with [value] after the node identified by [prevCreatedAt].
     *
     * [prevCreatedAt] is resolved as a position node key first, then an element key.
     */
    fun insertAfter(
        prevCreatedAt: TimeTicket,
        value: CrdtElement,
        executedAt: TimeTicket = value.createdAt,
    ): Node {
        val anchorNode = nodeMapByPositionCreatedAt[prevCreatedAt]
            ?: elementMapByCreatedAt[prevCreatedAt]?.positionNode
            ?: throw YorkieException(
                code = YorkieException.Code.ErrInvalidArgument,
                errorMessage = "can't find the given node createdAt: $prevCreatedAt",
            )
        val anchor = findNextBeforeExecutedAt(anchorNode, executedAt)
        val newNode = Node.create(value, value.createdAt)

        // Wire the entry BEFORE splay-tree insertion so the length calculator sees 1.
        val entry = ElementEntry(value, newNode)
        newNode.elementEntry = entry
        elementMapByCreatedAt[value.createdAt] = entry

        insertNodeIntoStructures(newNode, anchor)
        return newNode
    }

    /**
     * Walks forward from [node] skipping nodes whose `positionedAt` is after [executedAt].
     */
    private fun findNextBeforeExecutedAt(node: Node, executedAt: TimeTicket): Node {
        var current = node
        while (true) {
            val next = current.next ?: break
            if (next.positionedAt <= executedAt) break
            current = next
        }
        return current
    }

    /**
     * Links [node] into the linked list and splay tree after [anchor].
     */
    private fun insertNodeIntoStructures(node: Node, anchor: Node) {
        val anchorNext = anchor.next
        anchor.next = node
        node.prev = anchor
        node.next = anchorNext
        anchorNext?.prev = node

        if (anchor == last) {
            last = node
        }

        nodeMapByIndex.insertAfter(anchor.indexNode, node.indexNode)
        nodeMapByPositionCreatedAt[node.positionCreatedAt] = node
    }

    /**
     * Inserts a bare position node (no element) after [prevNode], keyed by [executedAt] and
     * marked dead at [removedAt].
     */
    private fun insertDeadPositionAfter(
        prevNode: Node,
        executedAt: TimeTicket,
        removedAt: TimeTicket,
    ): Node {
        val anchor = findNextBeforeExecutedAt(prevNode, executedAt)
        val node = Node.create(CrdtPrimitive(null, executedAt), executedAt)
        insertNodeIntoStructures(node, anchor)
        node.markDead(removedAt)
        nodeMapByIndex.updateWeight(node.indexNode)
        return node
    }

    /**
     * Moves the element identified by [createdAt] to after [prevCreatedAt].
     *
     * Uses an LWW position register: the winning position is the one with the latest
     * [executedAt]. Returns an [RgaTreeListMove] carrying the dead position node the
     * caller must register for GC (absent when the move was already processed —
     * idempotency) and the size the move added to the MOVED ELEMENT itself (#1392).
     */
    fun moveAfter(
        prevCreatedAt: TimeTicket,
        createdAt: TimeTicket,
        executedAt: TimeTicket,
    ): RgaTreeListMove {
        val entry = elementMapByCreatedAt[createdAt]
            ?: throw YorkieException(
                code = YorkieException.Code.ErrInvalidArgument,
                errorMessage = "can't find the given element createdAt: $createdAt",
            )
        val prevNode = nodeMapByPositionCreatedAt[prevCreatedAt]
            ?: throw YorkieException(
                code = YorkieException.Code.ErrInvalidArgument,
                errorMessage = "can't find the previous node createdAt: $prevCreatedAt",
            )

        // Idempotency: a node with this executedAt already exists.
        if (executedAt in nodeMapByPositionCreatedAt) {
            return RgaTreeListMove(movedDiff = DataSize(data = 0, meta = 0))
        }

        // LWW loser: superseded by a later move of the same element. Still create a bare
        // dead position node so the GC pair set is complete. The slot is dead from birth,
        // but its removedAt is the move that beat it, not this move: a replica that applied
        // this move before the winner held the element here until the winner arrived, so
        // only a version vector covering the winner certifies that every replica sees the
        // slot dead. Stamping this move's own ticket let a peer collect the slot early and
        // made replicas disagree on its removedAt (JS v0.7.31, #1580; Go does the same).
        val posMovedAt = entry.posMovedAt
        if (posMovedAt != null && executedAt <= posMovedAt) {
            return RgaTreeListMove(
                deadNode = insertDeadPositionAfter(prevNode, executedAt, removedAt = posMovedAt),
                movedDiff = DataSize(data = 0, meta = 0),
            )
        }

        // `firstStamp` must be read BEFORE `entry.element.movedAt` is overwritten below:
        // the `movedAt` stamp is one ticket in `CrdtElement.getMetaUsage`, charged only
        // the first time an element is stamped — a re-move overwrites a ticket already
        // charged, and charging it again would walk `docSize` up without bound on a list
        // the user reorders repeatedly.
        val firstStamp = entry.element.movedAt == null

        // LWW winner: build the new position node carrying the element, wire the entry,
        // then kill the old position node.
        val oldPositionNode = entry.positionNode
        val anchor = findNextBeforeExecutedAt(prevNode, executedAt)
        val newPositionNode = Node.create(entry.element, executedAt)

        newPositionNode.elementEntry = entry
        entry.positionNode = newPositionNode
        entry.posMovedAt = executedAt
        entry.element.movedAt = executedAt

        insertNodeIntoStructures(newPositionNode, anchor)

        // Kill the old position node but keep it in the index tree (weight 0) until GC
        // purges it: a later insert/append may still anchor after it (e.g. it was `last`).
        oldPositionNode.markDead(executedAt)
        nodeMapByIndex.updateWeight(oldPositionNode.indexNode)

        return RgaTreeListMove(
            deadNode = oldPositionNode,
            movedDiff = DataSize(data = 0, meta = if (firstStamp) TIME_TICKET_SIZE else 0),
        )
    }

    /**
     * Restores a dead position node from a snapshot.
     */
    fun addDeadPosition(positionCreatedAt: TimeTicket, positionRemovedAt: TimeTicket) {
        val node = Node.create(CrdtPrimitive(null, positionCreatedAt), positionCreatedAt)
        node.markDead(positionRemovedAt)

        val prevNode = last
        prevNode.next = node
        node.prev = prevNode
        last = node
        nodeMapByIndex.insertAfter(prevNode.indexNode, node.indexNode)
        nodeMapByPositionCreatedAt[positionCreatedAt] = node
    }

    /**
     * Restores a moved element's position from a snapshot.
     */
    fun addMovedElement(
        value: CrdtElement,
        positionCreatedAt: TimeTicket,
        positionMovedAt: TimeTicket,
    ) {
        val anchor = findNextBeforeExecutedAt(last, positionCreatedAt)
        val node = Node.create(value, positionCreatedAt)

        val entry = ElementEntry(value, node).apply { posMovedAt = positionMovedAt }
        node.elementEntry = entry
        elementMapByCreatedAt[value.createdAt] = entry

        insertNodeIntoStructures(node, anchor)
    }

    /**
     * Returns the current position node key for the element identified by [elemCreatedAt].
     */
    fun posCreatedAt(elemCreatedAt: TimeTicket): TimeTicket {
        val entry = elementMapByCreatedAt[elemCreatedAt]
            ?: throw YorkieException(
                code = YorkieException.Code.ErrInvalidArgument,
                errorMessage = "can't find the given element createdAt: $elemCreatedAt",
            )
        return entry.positionNode.positionCreatedAt
    }

    /**
     * Returns all nodes in linked-list order, including dead position nodes.
     */
    fun allNodes(): List<Node> {
        val result = mutableListOf<Node>()
        var current = dummyHead.next
        while (current != null) {
            result.add(current)
            current = current.next
        }
        return result
    }

    /**
     * `delete` deletes the element of the given [createdAt].
     */
    fun delete(createdAt: TimeTicket, editedAt: TimeTicket): CrdtElement {
        val entry = elementMapByCreatedAt[createdAt]
            ?: throw YorkieException(
                code = YorkieException.Code.ErrInvalidArgument,
                errorMessage = "cant find the given node: $createdAt",
            )
        val node = entry.positionNode
        val alreadyRemoved = node.isRemoved
        if (node.remove(editedAt) && !alreadyRemoved) {
            nodeMapByIndex.updateWeight(node.indexNode)
        }
        return node.value
    }

    private fun release(node: Node) {
        if (last == node) {
            last = requireNotNull(node.prev)
        }
        node.release()
        nodeMapByIndex.delete(node.indexNode)
        nodeMapByPositionCreatedAt.remove(node.positionCreatedAt)
    }

    /**
     * Returns the element of the given [createdAt].
     */
    fun get(createdAt: TimeTicket): CrdtElement? {
        return elementMapByCreatedAt[createdAt]?.element
    }

    /**
     * Returns the sub path of the given element.
     */
    fun subPathOf(createdAt: TimeTicket): String {
        val entry = elementMapByCreatedAt[createdAt]
            ?: throw NoSuchElementException("can't find the given node createdAt: $createdAt")
        return nodeMapByIndex.indexOf(entry.positionNode.indexNode).toString()
    }

    /**
     * Returns node of the given [index].
     */
    fun getByIndex(index: Int): Node? {
        if (length <= index) return null
        return nodeMapByIndex.find(index).value
    }

    /**
     * Returns the position identity of the previous node, skipping dead position nodes
     * and tombstoned elements.
     */
    fun getPrevCreatedAt(createdAt: TimeTicket): TimeTicket {
        val entry = elementMapByCreatedAt[createdAt]
            ?: throw NoSuchElementException("can't find the given node createdAt: $createdAt")
        var node: Node? = entry.positionNode
        do {
            node = node?.prev
        } while (dummyHead != node && node != null && node.isRemoved)
        return (node ?: dummyHead).positionCreatedAt
    }

    /**
     * Physically removes the element node from the list (final GC step).
     */
    fun purge(element: CrdtElement) {
        val entry = elementMapByCreatedAt[element.createdAt]
            ?: throw YorkieException(
                code = YorkieException.Code.ErrInvalidArgument,
                errorMessage = "can't find the given node createdAt: ${element.createdAt}",
            )
        // Same identity guard as ElementRht.purge (yorkie-js-sdk#1341).
        if (entry.element !== element) return
        release(entry.positionNode)
        elementMapByCreatedAt.remove(element.createdAt)
    }

    /**
     * Physically removes a dead position node from the list (final GC step for moves).
     */
    private fun purgeDeadPosition(positionCreatedAt: TimeTicket) {
        val node = nodeMapByPositionCreatedAt[positionCreatedAt] ?: return
        release(node)
    }

    override fun delete(node: Node) {
        purgeDeadPosition(node.positionCreatedAt)
    }

    /**
     * Implements [GCParent.purgeBarrierAt] for a dead position node GC
     * registers directly (the `GCParent<Node>` dispatch path, e.g. a move's
     * abandoned slot). `null` for anything but a [Node] of this list.
     */
    override fun purgeBarrierAt(node: GCChild): TimeTicket? {
        return (node as? Node)?.let(::successorBarrierAt)
    }

    /**
     * The element-side form [CrdtArray.purgeBarrierAt] delegates to: the
     * ticket that must be covered before [element] may be purged is the one
     * [findNextBeforeExecutedAt] would read in its place once [element]'s
     * position node is unlinked. Resolves [element] to its position node
     * with the same identity guard as [purge] — an entry now holding a
     * different element is not this element's position, and [purge]
     * declines anyway.
     */
    fun purgeBarrierAt(element: CrdtElement): TimeTicket? {
        val entry = elementMapByCreatedAt[element.createdAt] ?: return null
        if (entry.element !== element) return null
        return successorBarrierAt(entry.positionNode)
    }

    /**
     * Returns the positioning ticket of the node that would take over as
     * [findNextBeforeExecutedAt]'s stopping point once [node] is unlinked.
     * `null` at the tail: with nothing behind it, unlinking cannot send an
     * insert past anything. Ported from JS `successorBarrierAt`
     * (`rga_tree_list.ts`, yorkie-js-sdk `dbff8892`, #1405).
     */
    private fun successorBarrierAt(node: Node): TimeTicket? {
        return node.next?.positionedAt
    }

    /**
     * Removes the node at the given [index].
     */
    fun removeByIndex(index: Int, executedAt: TimeTicket): CrdtElement? {
        val node = getByIndex(index) ?: return null
        if (node.remove(executedAt)) {
            nodeMapByIndex.updateWeight(node.indexNode)
        }
        return node.value
    }

    /**
     * `set` sets the given element at the given creation time.
     */
    fun set(
        createdAt: TimeTicket,
        element: CrdtElement,
        executedAt: TimeTicket,
    ): CrdtElement {
        elementMapByCreatedAt[createdAt]
            ?: throw YorkieException(
                code = YorkieException.Code.ErrInvalidArgument,
                errorMessage = "cant find the given node: $createdAt",
            )
        // Anchor on the element's creation time, not its current position node: the
        // op every peer replays (ArraySetOperation.execute -> CrdtArray.insertAfter)
        // resolves the position map then the element map via insertAfter(createdAt,
        // ...), so this local clone path must resolve identically. For an element
        // that was moved, its original position node is still linked (dead until
        // GC) under this same createdAt key, so both sides anchor on that node —
        // anchoring on the current live position instead would diverge from the
        // replayed op once the element has moved (yorkie-js-sdk `rga_tree_list.ts`
        // set(); iOS `5054ed7e2a`).
        insertAfter(createdAt, element, executedAt)
        return delete(createdAt, executedAt)
    }

    override fun iterator(): Iterator<Node> {
        return object : Iterator<Node> {
            var node = nextLiveNode(dummyHead)

            override fun hasNext() = node != null

            override fun next(): Node {
                val current = requireNotNull(node)
                node = nextLiveNode(current)
                return current
            }

            private fun nextLiveNode(from: Node): Node? {
                var current = from.next
                while (current != null && current.elementEntry == null) {
                    current = current.next
                }
                return current
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (other !is RgaTreeList) {
            return false
        }
        return elementMapByCreatedAt == other.elementMapByCreatedAt
    }

    override fun hashCode(): Int {
        return elementMapByCreatedAt.hashCode()
    }

    /**
     * [ElementEntry] holds the stable identity of an element and its current position node.
     */
    class ElementEntry(val element: CrdtElement, var positionNode: Node) {
        var posMovedAt: TimeTicket? = null
    }

    /**
     * [Node] represents a position slot in the list, not necessarily a live element.
     * A dead position node has `elementEntry == null` and its `positionRemovedAt` set.
     */
    class Node private constructor(
        val value: CrdtElement,
        val positionCreatedAt: TimeTicket,
    ) : GCChild, TreeListValue {
        /**
         * The [TreeListNode] backing this node's slot in the index tree.
         */
        val indexNode = TreeListNode(this)

        var prev: Node? = null
        var next: Node? = null

        var positionRemovedAt: TimeTicket? = null
            private set

        var elementEntry: ElementEntry? = null

        val createdAt: TimeTicket
            get() = value.createdAt

        /**
         * The LWW register key used to arbitrate insertion order.
         */
        val positionedAt: TimeTicket
            get() = positionCreatedAt

        /**
         * A node is removed when it is a bare position slot (no element) or
         * its element is tombstoned. Drives the index tree's live-node weight.
         */
        override val isRemoved: Boolean
            get() = elementEntry == null || value.isRemoved

        override val removedAt: TimeTicket?
            get() = positionRemovedAt

        override val dataSize: DataSize
            get() = DataSize(
                data = 0,
                meta = TIME_TICKET_SIZE + if (positionRemovedAt != null) TIME_TICKET_SIZE else 0,
            )

        fun remove(removedAt: TimeTicket): Boolean {
            if (elementEntry == null) {
                return false
            }
            return value.remove(removedAt)
        }

        fun markDead(at: TimeTicket) {
            positionRemovedAt = at
            elementEntry = null
        }

        fun release() {
            prev?.next = next
            next?.prev = prev

            prev = null
            next = null
        }

        companion object {
            fun create(value: CrdtElement, positionCreatedAt: TimeTicket): Node {
                return Node(value, positionCreatedAt)
            }

            fun createDummy(): Node {
                val dummyValue = CrdtPrimitive(
                    _value = 1,
                    createdAt = InitialTimeTicket,
                    removedAt = InitialTimeTicket,
                )
                return Node(dummyValue, InitialTimeTicket)
            }
        }
    }
}

/**
 * [RgaTreeListMove] is what [RgaTreeList.moveAfter] reports back.
 *
 * [deadNode] is the position node the move abandoned, for GC registration.
 * Absent when the move was discarded by LWW and its position node already
 * existed (idempotent replay).
 *
 * [movedDiff] is the size the move added to the MOVED ELEMENT itself — one
 * ticket for the `movedAt` stamp, charged only the first time the element is
 * stamped. It is not the dead position node's size: that node was never
 * counted in live, and the caller books it through a `gcOnlySize` GC pair
 * instead.
 */
internal data class RgaTreeListMove(
    val deadNode: RgaTreeList.Node? = null,
    val movedDiff: DataSize,
)
