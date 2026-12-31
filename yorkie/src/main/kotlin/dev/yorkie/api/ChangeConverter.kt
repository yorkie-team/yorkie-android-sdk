package dev.yorkie.api

import com.google.protobuf.ByteString
import dev.yorkie.api.v1.change
import dev.yorkie.api.v1.changeEvent
import dev.yorkie.api.v1.changeID
import dev.yorkie.api.v1.changePack
import dev.yorkie.api.v1.checkpoint
import dev.yorkie.document.change.Change
import dev.yorkie.document.change.ChangeEvent
import dev.yorkie.document.change.ChangeID
import dev.yorkie.document.change.ChangePack
import dev.yorkie.document.change.CheckPoint
import dev.yorkie.document.presence.PresenceChange
import dev.yorkie.util.YorkieException
import dev.yorkie.util.YorkieException.Code.ErrInvalidArgument
import dev.yorkie.util.checkYorkieError

internal typealias PBChange = dev.yorkie.api.v1.Change
internal typealias PBChangeID = dev.yorkie.api.v1.ChangeID
internal typealias PBCheckPoint = dev.yorkie.api.v1.Checkpoint
internal typealias PBChangePack = dev.yorkie.api.v1.ChangePack

/**
 * Decodes a change the server returned. Its `events` are left out on purpose: they belong to the
 * actor that pushed them, and a server never returns them. See [toPendingChange].
 */
internal fun PBChange.toChange(): Change {
    return Change(
        id.toChangeID(),
        operationsList.toOperations(),
        takeIf { it.hasPresenceChange() }?.presenceChange?.toPresenceChange(),
        message.ifEmpty { null },
    )
}

internal fun List<PBChange>.toChanges(): List<Change> {
    return map { it.toChange() }
}

/**
 * Decodes a change this client persisted and may still have to push, so unlike [toChange] it
 * keeps the change's `events`.
 */
internal fun PBChange.toPendingChange(): Change =
    toChange().copy(events = eventsList.map { ChangeEvent(it.type, it.payload) })

internal fun List<PBChange>.toPendingChanges(): List<Change> = map { it.toPendingChange() }

internal fun Change.toPBChange(): PBChange {
    val change = this
    return change {
        id = change.id.toPBChangeID()
        message = change.message ?: ""
        operations.addAll(change.operations.toPBOperations())
        change.presenceChange?.let {
            presenceChange = it.toPBPresenceChange()
        }
        events.addAll(
            change.events.map {
                changeEvent {
                    type = it.type
                    payload = it.payload
                }
            },
        )
    }
}

internal fun List<Change>.toPBChanges(): List<PBChange> {
    return map { it.toPBChange() }
}

internal fun PBChangeID.toChangeID(): ChangeID {
    return ChangeID(
        clientSeq.toUInt(),
        lamport,
        actorId.toActorID(),
        versionVector.toVersionVector(),
        serverSeq,
    )
}

internal fun ChangeID.toPBChangeID(): PBChangeID {
    val changeID = this
    return changeID {
        clientSeq = changeID.clientSeq.toInt()
        lamport = changeID.lamport
        actorId = changeID.actor.toByteString()
        serverSeq = changeID.serverSeq
        versionVector = changeID.versionVector.toPBVersionVector()
    }
}

internal fun PBCheckPoint.toCheckPoint(): CheckPoint {
    return CheckPoint(serverSeq, clientSeq.toUInt())
}

internal fun CheckPoint.toPBCheckPoint(): PBCheckPoint {
    val checkPoint = this
    return checkpoint {
        serverSeq = checkPoint.serverSeq
        clientSeq = checkPoint.clientSeq.toInt()
    }
}

internal fun PBChangePack.toChangePack(): ChangePack {
    return ChangePack(
        documentKey = documentKey,
        checkPoint = checkpoint.toCheckPoint(),
        changes = changesList.toChanges(),
        snapshot = snapshot.takeUnless { it.isEmpty },
        isRemoved = isRemoved,
        versionVector = versionVector.toVersionVector(),
        epoch = epoch,
        capabilities = capabilitiesList,
    )
}

internal fun ChangePack.toPBChangePack(): PBChangePack {
    val changePack = this
    return changePack {
        documentKey = changePack.documentKey
        checkpoint = changePack.checkPoint.toPBCheckPoint()
        snapshot = changePack.snapshot ?: ByteString.EMPTY
        changes.addAll(changePack.changes.toPBChanges())
        isRemoved = changePack.isRemoved
        versionVector = changePack.versionVector.toPBVersionVector()
        epoch = changePack.epoch
        // `capabilities` is deliberately NOT written here: only the server
        // advertises wire features (D5, JS `b50f8900` #1477); a client never
        // sends its own.
    }
}

/**
 * Encodes this [ChangeID] into its protobuf binary form.
 */
internal fun ChangeID.toByteString(): ByteString = toPBChangeID().toByteString()

/**
 * Decodes a [ChangeID] from its protobuf binary form.
 */
internal fun ByteString.toChangeID(): ChangeID = PBChangeID.parseFrom(this).toChangeID()

/**
 * Persist-side-only mapping (D1, spec 040): a pending [PresenceChange.Patch] is rewritten to
 * [PresenceChange.Put] of its [PresenceChange.Patch.full] copy before either persisted encoder
 * below ([toStoredChangeBytes] and [dev.yorkie.document.Document]'s `buildEnvelopeBytes`)
 * serializes it. `full` is always non-null here: only a LOCALLY-produced Patch is ever queued
 * in `localChanges` (the only place either persist path reads from) -- one decoded off the
 * wire has `full == null` and is applied immediately, never queued. [toPBChange] itself stays
 * wire-faithful (still emits `CHANGE_TYPE_PATCH` for a live push) -- only these two persist
 * paths rewrite. Determination vs JS (keeps `full` in its JSON struct) and iOS (adds a
 * `536_000_002` unknown-field marker): Android reuses the wire-level Put encoding both persist
 * paths already have, at the cost of over-approximating `presencePatchSent` after any restore
 * (a redundant full Put against an old server) -- see [dev.yorkie.document.Document]'s
 * `resetPresenceStateForRestore`.
 */
internal fun Change.toPersistedChange(): Change {
    val presenceChange = presenceChange
    return if (presenceChange is PresenceChange.Patch) {
        copy(presenceChange = PresenceChange.Put(presenceChange.full ?: presenceChange.presence))
    } else {
        this
    }
}

internal fun List<Change>.toPersistedChanges(): List<Change> = map { it.toPersistedChange() }

/**
 * Encodes this [Change] into the bytes a [dev.yorkie.core.StoredChange] carries. Android has
 * no `ChangeStruct`/`toStruct` layer like JS, so a stored change is simply
 * `change.toPersistedChange().toPBChange().toByteArray()` — matching how
 * [dev.yorkie.document.Document.toBytes] already carries pending changes, and iOS's own
 * serialized `PbChange`. This store is local-only and never crosses SDKs, so the encoding
 * choice is Android-internal.
 */
internal fun Change.toStoredChangeBytes(): ByteArray =
    toPersistedChange().toPBChange().toByteArray()

/**
 * Decodes a [Change] from the bytes produced by [toStoredChangeBytes]. A malformed payload
 * surfaces the protobuf parser's own exception to the caller.
 *
 * Zero-length [bytes][ByteArray] are rejected with [YorkieException]([ErrInvalidArgument])
 * rather than decoded: an empty array parses to a default-valued,
 * zero-ID [dev.yorkie.api.v1.Change] without throwing, which would otherwise be replayed as a
 * silently-wrong entry instead of surfacing as the log corruption it actually is. JS is lenient
 * here; this is a deliberate Kotlin hardening.
 */
internal fun ByteArray.toStoredChange(): Change {
    checkYorkieError(
        isNotEmpty(),
        YorkieException(ErrInvalidArgument, "corrupt stored change: zero-length bytes"),
    )
    return PBChange.parseFrom(this).toPendingChange()
}
