package dev.yorkie.document.change

import dev.yorkie.document.crdt.CrdtRoot
import dev.yorkie.document.operation.OpSource
import dev.yorkie.document.operation.Operation
import dev.yorkie.document.operation.OperationInfo
import dev.yorkie.document.presence.PresenceChange
import dev.yorkie.document.presence.Presences
import dev.yorkie.util.ChangeApplyError

/**
 * Result of executing a [Change] against a CRDT root.
 */
internal data class ChangeExecutionResult(
    val opInfos: List<OperationInfo>,
    val newPresences: Presences?,
    val reverseOps: List<Operation>,
    val executedOperations: List<Operation>,
    val opInfoCounts: List<Int>,
)

/**
 * Represents a unit of modification in the document.
 */
public data class Change internal constructor(
    internal var id: ChangeID,
    internal val operations: List<Operation>,
    internal val presenceChange: PresenceChange? = null,
    internal val message: String? = null,
    /**
     * The app-defined events attached to this change, which the server delivers through the
     * event webhook and never returns. A change pulled from the server, and one an undo or a
     * redo produced, carries none.
     */
    internal val events: List<ChangeEvent> = emptyList(),
) {

    /**
     * Set by undo/redo just before this change is queued into
     * `Document.localChanges`, and read by `Document`'s pre-attach re-issue
     * replay to pick this change's replay source
     * ([dev.yorkie.document.operation.OpSource.UndoRedo] vs
     * [dev.yorkie.document.operation.OpSource.Local]). In the class body
     * (not a constructor param) so it stays out of [equals]/[copy] --
     * nothing but the replay path reads it. In-memory only: never written to
     * the envelope, the append log, or `toChangePack` (D1, spec
     * 038_sync-js-sdk-v0725-pre-attach-reissue). Ports yorkie-js-sdk
     * `document/change/change.ts`'s `undoRedo` field (`ed25355e`, #1449,
     * yorkie#2111).
     */
    internal var isUndoRedo: Boolean = false

    internal val hasPresenceChange: Boolean
        get() = presenceChange != null

    internal val hasOperations: Boolean
        get() = operations.isNotEmpty()

    internal fun setActor(actorID: String) {
        operations.forEach {
            it.setActor(actorID)
        }
        id = id.setActor(actorID)
    }

    /**
     * Applies [operations] to [root] in order, one at a time (no rollback on a
     * throw partway through). A [source] of [OpSource.Remote] whose operation throws
     * is re-thrown as a [ChangeApplyError] naming this change ([id]) and the failing
     * operation's type + target ticket ONLY — never its payload, since the message is
     * surfaced to application code and logged on every redelivery. This wraps every
     * `Throwable` the operation itself throws, with NO exclusion for a
     * `java.lang.Error` (e.g. `OutOfMemoryError`) or a `CancellationException`: the
     * original is always reachable via `Throwable.cause` on the resulting
     * [ChangeApplyError] (note:
     * `Document.applyChanges`/`applyChangesInternal`'s own Error/CancellationException
     * guards do NOT reach an error from here — by the time those guards run, this
     * function has already wrapped it — so they only ever apply to a failure in
     * Document's own bookkeeping around the call to this function, e.g. `ensureClone`,
     * presence/event emission, `reconcileHistoryEdits`; see their KDoc). Every other
     * [source] (`Local`, `LocalNoHistory`, `UndoRedo`) rethrows the original error
     * unchanged: only a change already confirmed to be stuck in front of the whole
     * replica set needs naming. Ports JS SDK `change.ts` `execute` (`4251ab7e`, #1403):
     * JS wraps every throw unconditionally too, keeping the original on its own
     * re-declared `cause` field (JS has no JVM cause chain).
     */
    internal fun execute(
        root: CrdtRoot,
        presences: Presences,
        source: OpSource = OpSource.Local,
    ): ChangeExecutionResult {
        val newPresences = presenceChange?.let {
            when (presenceChange) {
                is PresenceChange.Put -> presences + (id.actor to presenceChange.presence)
                is PresenceChange.Clear -> presences - id.actor
                // `full` is set when this Patch was produced locally (the whole
                // merged presence is already known); null when decoded off the
                // wire, in which case `Presences.plus` merges the changed keys
                // onto whatever this actor's presence already held. Ported from
                // JS `b50f8900` #1477.
                is PresenceChange.Patch ->
                    presences + (id.actor to (presenceChange.full ?: presenceChange.presence))
            }
        }
        val allOpInfos = mutableListOf<OperationInfo>()
        val opInfoCounts = mutableListOf<Int>()
        val reverseOps = mutableListOf<Operation>()
        val executedOperations = mutableListOf<Operation>()

        for ((opIndex, op) in operations.withIndex()) {
            val result = try {
                op.execute(root, source, id.versionVector)
            } catch (cause: Throwable) {
                if (source != OpSource.Remote) {
                    throw cause
                }
                throw ChangeApplyError(
                    changeID = id.toTestString(),
                    opIndex = opIndex,
                    operation = "${op::class.simpleName} on ${op.parentCreatedAt.toTestString()}",
                    cause = cause,
                )
            }
            allOpInfos.addAll(result.opInfos)
            // addAll(0, ...) preserves internal order of multi-op reverses
            // while reversing the outer operation order (first op's reverse runs last)
            reverseOps.addAll(0, result.reverseOps)
            // Only an operation that actually ran (found its target) counts as
            // executed -- mirrors JS change.ts, which omits an operation from
            // its own `operations` result when `execute` returns undefined. A
            // style/tree-style that ran and admitted a tombstone (canStyle)
            // still belongs here even though its own opInfos can be empty.
            // opInfoCounts is filtered in lockstep so reconcileHistoryEdits's
            // index pairing with executedOperations stays aligned; an
            // unexecuted op always contributes an empty opInfos list (count
            // 0), so dropping it here changes nothing it would have sliced.
            if (result.executed) {
                executedOperations.add(op)
                opInfoCounts.add(result.opInfos.size)
            }
        }

        return ChangeExecutionResult(
            allOpInfos,
            newPresences,
            reverseOps,
            executedOperations,
            opInfoCounts,
        )
    }
}
