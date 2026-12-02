package dev.yorkie.document.crdt

import dev.yorkie.document.json.JsonTree
import dev.yorkie.document.json.escapeString
import dev.yorkie.util.DocSize
import dev.yorkie.util.IndexTreeNode.Companion.DEFAULT_TEXT_TYPE

/**
 * [TreeNode] represents the JSON representation of a node in the tree.
 * It is used to serialize and deserialize the tree.
 */
sealed interface TreeNode {
    val type: String

    fun toJsonTreeNode(): JsonTree.TreeNode {
        return this as JsonTree.TreeNode
    }
}

data class TreeElementNode(
    override val type: String,
    val childNodes: List<TreeNode> = emptyList(),
    override val attributes: Map<String, String> = emptyMap(),
) : TreeNode, JsonTree.ElementNode {

    @Suppress("UNCHECKED_CAST")
    override val children: List<JsonTree.TreeNode> = childNodes as List<JsonTree.TreeNode>

    override fun toString(): String {
        val ssb = StringBuilder(
            """{"type":"${escapeString(type)}","children":[${
                childNodes.joinToString(",")
            }]""",
        )
        val attributes = attributes
        if (attributes.isNotEmpty()) {
            ssb.append(",")
            ssb.append(
                """"attributes":{${
                    attributes.entries.joinToString(",") { (key, value) ->
                        """"${escapeString(key)}":"${escapeString(value)}""""
                    }
                }}""",
            )
        }
        ssb.append("}")
        return ssb.toString()
    }
}

@JvmInline
internal value class TreeTextNode(override val value: String = "") : TreeNode, JsonTree.TextNode {

    override val type: String
        get() = DEFAULT_TEXT_TYPE

    override fun toString(): String {
        return """{"type":"$type","value":"${escapeString(value)}"}"""
    }
}

/**
 * Counts every node in this subtree, text and element alike — matching
 * one ticket per node in [dev.yorkie.document.operation.TreeEditOperation]
 * `.Companion.buildFreshNodes`, so the copy-reinsert undo path can reserve
 * the exact ticket range that function will consume at execute time
 * (port 4ec66cc0).
 */
internal fun TreeNode.countNodes(): Int = when (this) {
    is TreeTextNode -> 1
    is TreeElementNode -> 1 + childNodes.sumOf { it.countNodes() }
}

data class TreeChange(
    val actorID: String,
    val type: TreeChangeType,
    val from: Int,
    val to: Int,
    val fromPath: List<Int>,
    val toPath: List<Int>,
    val value: List<TreeNode>? = null,
    val attributes: Map<String, String>? = null,
    val attributesToRemove: List<String>? = null,
    val splitLevel: Int = 0,
)

enum class TreeChangeType {
    Content,
    Style,
    RemoveStyle,
}

internal data class TreeOperationResult(
    val changes: List<TreeChange>,
    val gcPairs: List<GCPair<*>> = emptyList(),
    // A style/removeStyle write can land on an already-removed node
    // (canStyle admits one unconditionally, since #1368) whose bytes must
    // move through gc, not live — see accAttrWrite in GC.kt. edit()'s own
    // diff is always live-bound (a split piece born already-removed goes
    // through its own gcOnlySize pair instead), so edit() always reports a
    // zero gc half here.
    val docSize: DocSize,
    /**
     * Deep-copy snapshots of top-level nodes that were deleted by this edit,
     * captured before they were tombstoned.  Used to build the reverse
     * [dev.yorkie.document.operation.TreeEditOperation] for undo/redo.
     */
    val removedNodes: List<CrdtTreeNode> = emptyList(),
    /**
     * [removedNodes]' total [dev.yorkie.util.IndexTreeNode.paddedSize], measured BEFORE
     * tombstoning regardless of whether [removedNodes] itself was captured (its deep
     * copies are skipped for a source that will never produce a reverse op, e.g. a
     * remote application -- see `CrdtTree.edit`'s `captureRemovedNodes`). Unlike
     * [removedNodes], this is always populated: [dev.yorkie.document.operation.TreeEditOperation]
     * needs it on every execution, including a remote one, to measure `normalizePos()`'s
     * removed span (M1, RTCOLLABPLATFORM-789).
     */
    val removedNodesSize: Int = 0,
    /**
     * Previous attribute values captured from the first styled node in the
     * range.  Used to build the reverse style operation for undo/redo.
     */
    val prevAttributes: Map<String, String> = emptyMap(),
    /**
     * Keys of attributes that did not previously exist on the first styled
     * node.  The reverse op must remove them to restore the prior state.
     */
    val attributesToRemove: List<String> = emptyList(),
    /**
     * Number of element boundaries merged by this edit, counted before their
     * children were moved.  A cross-boundary merge is reversed by a split of
     * this many levels rather than by re-inserting the emptied shells.
     * Mirrors JS SDK PR #1237.
     */
    val mergeLevel: Int = 0,
    /**
     * Identity spans of the nodes this edit transitioned visible ->
     * tombstoned, for identity-preserving Tree undo. Empty unless the edit
     * was merge/split-free (see [CrdtTree.edit]'s `spansComplete` guard).
     * Style and removeStyle returns keep the default (they never delete
     * nodes).
     */
    val removedSpans: List<TreeRestoreSpan> = emptyList(),
    /**
     * Identity spans of the nodes this edit inserted, parent-before-child,
     * for identity-preserving Tree undo of an insertion. Empty unless the
     * edit was merge/split-free, mirroring [removedSpans].
     */
    val insertedSpans: List<TreeRestoreSpan> = emptyList(),
    /**
     * Sum of the accepted contents' `paddedSize`, measured while still
     * detached (before insertion can tombstone them under a removed
     * parent). A dropped copy ([CrdtTree.dropDuplicateContents]) contributes
     * nothing, so a reverse operation sized from this value never widens
     * past what was actually inserted. Port 2ed28322.
     */
    val insertedContentSize: Int = 0,
    /**
     * Net growth of the visible index this edit's own split step (04)
     * produced, measured as `size` right after the split walk minus `size`
     * right before it. Zero for an edit with no split step. Used by
     * [dev.yorkie.document.operation.TreeEditOperation.getContentSize] and
     * by its pure-split reverse, which sizes the boundary deletion from this
     * measured value instead of assuming `2 * splitLevel`. Port `e41069df`
     * (yorkie-js-sdk#1360).
     */
    val splitSize: Int = 0,
    /**
     * The merge-boundary elements this edit removed -- the ones whose
     * children it moved into the merge target, and so the ones a split
     * reversing it has to re-create (see `mergeSourceOf` in
     * `TreeUndoSupport.kt`). A strict subset of [removedNodes], which also
     * holds whole elements deleted inside the range, their cascade-deleted
     * descendants and nodes already tombstoned. Style and removeStyle
     * returns keep the default (they never merge boundaries). Port
     * yorkie-js-sdk `b173c093` (#1426).
     */
    val mergedNodes: List<CrdtTreeNode> = emptyList(),
    /**
     * The `[removed element, its replacement]` pairs this edit's own split
     * step (04) produced -- see `mergeSourceOf` in `TreeUndoSupport.kt`.
     * Reported so a replica applying the split, its own or a peer's, can
     * re-point whatever it recorded against the removed one
     * ([dev.yorkie.document.operation.TreeEditOperation.reconcileNodeID]).
     * Empty for an edit with no split step. Port yorkie-js-sdk `b173c093`
     * (#1426).
     */
    val splitRecreatedIDs: List<Pair<CrdtTreeNodeID, CrdtTreeNodeID>> = emptyList(),
    /**
     * Nodes the merge step's cycle guard tombstoned in place instead of
     * moving -- a forged `mergedFrom` lineage can aim the merge
     * destination at a child this merge moves, or at a node inside one,
     * which would otherwise close a parent cycle in the index tree and
     * spin [dev.yorkie.util.IndexTreeNode.updateAncestorSize] forever.
     * Disjoint from [removedNodes] (the merge had collected these to
     * move, not delete), but the range this edit consumed includes them,
     * so [dev.yorkie.document.operation.TreeEditOperation] counts their
     * [dev.yorkie.util.IndexTreeNode.paddedSize] toward the removed size it
     * reconciles pending tree-undo offsets against (alongside [removedNodes]).
     * Empty for an edit with no such guard hit. Port yorkie-js-sdk
     * `4d714068` (#1478).
     */
    val strandedNodes: List<CrdtTreeNode> = emptyList(),
    /**
     * Visible-index position [CrdtTree.edit] resolved [range]'s `from` side
     * to, captured after boundary text-node splits but before any deletion --
     * a CRDT value fixed before the edit mutates the tree, never the
     * reported split/change position. Read by
     * [dev.yorkie.document.operation.TreeEditOperation.execute] to compute
     * the forward (non-undo) op's `[preEditFromIdx, preEditFromIdx +
     * removedSize]` range for history reconciliation, mirroring JS
     * `tree_edit_operation.ts`'s `preEditFromIdx` (`normalizePos`). Port
     * yorkie-js-sdk `a74b2513`/`4d714068` (#1455/#1478).
     */
    val preEditFromIdx: Int = 0,
)
