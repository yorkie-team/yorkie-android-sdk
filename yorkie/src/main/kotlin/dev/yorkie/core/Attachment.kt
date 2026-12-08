package dev.yorkie.core

import dev.yorkie.document.Document
import dev.yorkie.util.Logger.Companion.logDebug
import kotlinx.coroutines.Job

/**
 * `Attachment` is a class that manages the state of an attachable resource (Document or Presence).
 */
internal class Attachment<R : Attachable>(
    val resource: R,
    /**
     * Document ID for documents. Channel session ID for channels: starts
     * empty, populated by the first RefreshChannel response, cleared again
     * when the session expires (ErrSessionNotFound recovery).
     */
    var resourceId: String = "",
    /**
     * Read by `Client.syncInternal`'s response guard (the client dispatcher, inside
     * `document.mutex`) and written by the synchronous, non-suspend
     * [Client.changeSyncMode] (any thread the caller calls it from) -- `@Volatile` so a
     * guard that reads this after a pull's RPC await always sees the latest write (JS SDK
     * `f9d7b298`/#1453: ports the field-level plain-vars-off-dispatcher fix the Attachment
     * side of that commit needed; Android's guard already re-reads this live after the
     * await, so the counter JS added there, `pendingPullPauses`, is not ported -- see the
     * comment on `syncInternal`'s guard).
     */
    @Volatile
    var syncMode: Client.SyncMode? = null,
    /**
     * Declares that this attachment will not produce or consume tombstones.
     * The server skips minVV tracking and omits the response VersionVector
     * for this client. Documents only; carried on every PushPullChanges.
     */
    val disableGC: Boolean = false,
    /**
     * Server-fixated value declaring that this document does not produce,
     * consume, or store presence. Carried for visibility only; the wire
     * contract is set on the attach request, not on PushPullChanges.
     */
    val disablePresence: Boolean = false,
    /**
     * The schema key this document was attached with, or null for an unschema'd attach.
     * Documents only. Captured at attach time so `Client.resyncAsync` can carry it into
     * the re-attach its resync performs (D4: JS's own resync drops the schema; Android
     * keeps it, a deliberate, recorded divergence).
     */
    val schemaKey: String? = null,
    /**
     * Clock used for all liveness/throttle timing. Defaults to the real wall clock;
     * tests inject a fake `var now` to drive [needSync] deterministically without
     * real delays, since the client runs its sync loop on a real (non-virtualizable)
     * dispatcher (see `AttachmentTest`).
     */
    private val nowProvider: () -> Long = System::currentTimeMillis,
    /**
     * How long (ms) a realtime document's watch stream may stay silent before this
     * attachment starts pull-fallback (see `Client.Options.watchFallbackDelay`, whose
     * value this is populated from — `Duration.INFINITE.inWholeMilliseconds ==
     * Long.MAX_VALUE`, so that value alone disables fallback with no separate
     * null/branch). Channels never read this (fallback is Document-realtime-only).
     */
    private val watchFallbackDelay: Long = Long.MAX_VALUE,
) {
    /**
     * Read by the sync loop (client dispatcher) and written both there and by the watch
     * loop's stream-connect/event handlers (a different coroutine) -- `@Volatile` for the
     * same cross-dispatcher visibility reason as [syncMode] (JS SDK `f9d7b298`/#1453).
     */
    @Volatile
    var changeEventReceived: Boolean? = syncMode?.let { false }
    var cancelled: Boolean = false

    /**
     * Set while `Client.resyncAsync` is resyncing this attachment's document (D3): the
     * sync loop skips an attachment with this set (checked before `needSync`), and
     * `syncInternal`'s document branch refuses with `ErrRefused` while it is set -- an
     * explicit `syncAsync(document)` must not push the queue the resync is about to
     * discard -- and ALSO re-checks attachment IDENTITY right after acquiring the
     * document's mutex, because a resync replaces the `Attachment` object outright rather
     * than clearing this on the old one. `@Volatile` for the same cross-dispatcher reason
     * as [syncMode].
     */
    @Volatile
    var resyncing: Boolean = false

    /**
     * `true` once a push for this attachment's document was answered with
     * [dev.yorkie.util.YorkieException.Code.ErrPermissionDenied]: `Document.Event.AuthError
     * (PushPull)` is published once for the episode and [needSync] parks the document, the
     * same way a write rejection does, instead of re-sending the denied change (and its
     * server-side auth-webhook call) on every sync-loop tick. Cleared by the next SUCCESSFUL
     * push-pull on this attachment, which only an explicit `Client.syncAsync(document)` can
     * start while parked; a `Client.resyncAsync` replaces the attachment outright. Mirrors
     * JS, which stops its task queue on the denial and lets `resync` restart it. Written on
     * the client dispatcher's sync loop, cleared from `syncInternal`; `@Volatile` for the
     * same cross-dispatcher reason as [syncMode].
     */
    @Volatile
    var pushDenied: Boolean = false

    /**
     * `true` once a push for this attachment's document was answered with a code the
     * server will never reconsider for the SAME changes --
     * [dev.yorkie.util.YorkieException.Code.ErrDocumentSizeExceedsLimit] or
     * [dev.yorkie.util.YorkieException.Code.ErrChangeTooLarge] -- so [needSync] parks
     * the document instead of re-sending it every sync-loop tick. Cleared only by a
     * subsequent SUCCESSFUL push-pull on this attachment (an explicit
     * `Client.syncAsync(document)` is the way back in, same as a resync). Confined to
     * the client dispatcher's sync loop / `syncInternal`; no `@Volatile` needed. Ported
     * from yorkie-js-sdk `isWriteRejected`/`markWriteRejected`/`clearWriteRejected`
     * (`29a81fe0`, #1462).
     */
    private var writeRejected: Boolean = false

    /**
     * Wall-clock time (per [nowProvider]) until which the sync loop must not push-pull this
     * attachment, set by [holdSyncFor] after a loop push-pull/refresh answered
     * [dev.yorkie.util.YorkieException.Code.ErrUnauthenticated] -- unlike
     * [writeRejected]/[pushDenied]'s PERMANENT park, this is time-bounded: [needSync] resumes
     * on its own once the hold elapses, with no explicit un-park needed. Confined to the
     * sync loop's own dispatcher; no `@Volatile` needed.
     */
    private var authHoldUntil: Long = 0L

    /** Holds this attachment's next sync-loop push-pull/refresh for [durationMs] from now. */
    fun holdSyncFor(durationMs: Long) {
        authHoldUntil = nowProvider() + durationMs
    }

    fun markWriteRejected() {
        writeRejected = true
    }

    fun clearWriteRejected() {
        writeRejected = false
    }

    fun isWriteRejected(): Boolean = writeRejected

    /**
     * `true` once the server refused this attachment's last push outright
     * ([dev.yorkie.util.YorkieException.Code.ErrDocumentSizeExceedsLimit] or
     * [dev.yorkie.util.YorkieException.Code.ErrChangeTooLarge]) on ANY path that pushed it: the
     * sync loop, an explicit `Client.syncAsync(document)` or a Manual-mode document. A
     * keepalive deactivate reads it to leave the document out of its flushing detaches, which
     * the server would refuse the same way. Kept apart from [writeRejected] on purpose: that
     * one PARKS the attachment in the sync loop and only the loop sets it; this one parks
     * nothing, so a push refused off the loop does not change what the loop does with the
     * document afterwards. Cleared by the next accepted push. Ported from yorkie-js-sdk
     * `markPushRefused`/`isPushRefused`/`clearPushRefused` (`d906844c4`, #1572).
     */
    @Volatile
    private var pushRefused: Boolean = false

    fun markPushRefused() {
        pushRefused = true
    }

    fun clearPushRefused() {
        pushRefused = false
    }

    fun isPushRefused(): Boolean = pushRefused

    /**
     * The [SessionLockHandle] leased for this attachment's document while a [Client.Options.docStore]
     * is configured, or null otherwise. Held for the attachment's lifetime and released exactly once
     * — from `Client.detachInternal`, the single teardown choke point — so a re-attach does not stack
     * a second lease. Ported from JS `attachment.ts` (`2291bf67`/#1338).
     */
    var sessionLockHandle: SessionLockHandle? = null

    /**
     * Gates every persist call for this attachment. False by default (and for a client without a
     * [Client.Options.docStore]); set true once this attachment's document has successfully attached
     * through a configured store. Cleared for the remainder of the session if the store could not be
     * READ at attach time — a store that failed to read must not be written either, so the unreadable
     * envelope survives for a session that can read it (iOS review fix, adopted).
     */
    var persistsToStore: Boolean = false

    /**
     * Set before detaching so an in-flight refresh that resumes from its
     * network await drops its side effects instead of resurrecting the
     * session. The mutex alone cannot do this: it only delays new acquirers,
     * it cannot alter an already-running critical section.
     */
    @Volatile
    var detaching: Boolean = false

    // Init 0 so the first sync-loop tick fires immediately: channel attach no
    // longer performs an RPC, the first RefreshChannel must not wait a full
    // heartbeat interval. Mirrors JS SDK v0.7.10.
    private var lastHeartbeatTime: Long = 0L
    var watchJobHolder: WatchJobHolder? = null

    /**
     * Wall-clock time (per [nowProvider]) of the last watch-stream frame received for
     * this attachment (any event kind — see `Client.markWatchResponseReceived` call
     * sites). Seeded at construction so a freshly attached document is not treated as
     * "instantly silent" before its watch stream has had a chance to connect.
     */
    var lastWatchResponseTime: Long = nowProvider()
        private set

    /**
     * `true` once pull fallback has engaged for this attachment (watch stream judged
     * silent past a threshold — see `Client.Options.watchFallbackDelay`) — used to log
     * the engage/disengage transition exactly once each way, not on every sync-loop
     * tick.
     */
    var watchFallbackEngaged: Boolean = false
        private set

    /**
     * Records that a watch-stream frame was just received for this attachment,
     * resetting its silence clock. Called from every received frame (proves the
     * stream is alive) and from stream (re)connection (the revival signal) — see
     * `Client.kt`'s watch-loop call sites.
     *
     * If fallback was engaged, this is the disengage signal: logs the transition via
     * `Logger` before resetting, so the silent failure mode #351 went undiagnosed
     * under is now itself observable.
     */
    fun markWatchResponseReceived() {
        if (watchFallbackEngaged) {
            watchFallbackEngaged = false
            logDebug(
                "WF",
                "pull fallback disengaged for ${resource.getKey()}: watch frame received",
            )
        }
        lastWatchResponseTime = nowProvider()
    }

    /**
     * `needRealtimeSync` returns whether the resource needs to be synced in real time.
     * Only applicable to Document resources with syncMode defined.
     */
    private fun needRealTimeSync(): Boolean {
        if (syncMode == Client.SyncMode.RealtimeSyncOff) {
            return false
        }

        if (syncMode == Client.SyncMode.RealtimePushOnly) {
            return resource.hasLocalChanges()
        }

        return (
            syncMode != Client.SyncMode.Manual &&
                (resource.hasLocalChanges() || (changeEventReceived ?: false))
            )
    }

    /**
     * Pull-fallback decision for #351 phase 1: in full [Client.SyncMode.Realtime], PULL is
     * normally gated by [needRealTimeSync] alone, which only flips true on a watch event
     * ([changeEventReceived]) or a local edit. If the watch stream dies silently (no error,
     * no reconnect — see issue #351), [changeEventReceived] never flips true again and PULL
     * starves forever. This degrades the attachment toward [Client.SyncMode.Polling]
     * semantics — pull on every tick — once the watch stream has been silent past
     * [watchFallbackDelay], throttled to at most once per [documentPollInterval] (via
     * [lastHeartbeatTime], reused exactly as the Polling branch above does — broadened by
     * `Client.syncInternal` to also reset for realtime attachments with fallback engaged,
     * so this clause has a moving baseline instead of firing every 50ms sync-loop tick).
     *
     * Only applies to a Document attachment with a genuinely open watch stream in full
     * realtime mode: [Client.SyncMode.RealtimePushOnly]/[Client.SyncMode.RealtimeSyncOff]
     * never open one, and neither does the brief window between attach and the watch job
     * actually starting.
     */
    private fun watchStreamSilent(documentPollInterval: Long): Boolean {
        if (syncMode != Client.SyncMode.Realtime || watchJobHolder == null) {
            return false
        }

        val now = nowProvider()
        val silent = now - lastWatchResponseTime >= watchFallbackDelay &&
            now - lastHeartbeatTime >= documentPollInterval

        if (silent && !watchFallbackEngaged) {
            watchFallbackEngaged = true
            logDebug(
                "WF",
                "pull fallback engaged for ${resource.getKey()}: " +
                    "watch silent >= ${watchFallbackDelay}ms",
            )
        }

        return silent
    }

    /**
     * `needSync` determines if the attachment needs sync.
     * This includes both document sync and presence heartbeat.
     */
    fun needSync(heartbeatInterval: Long, documentPollInterval: Long): Boolean {
        // A loop 401 holds BOTH Document and Channel attachments the same way -- checked
        // before either branch below, so a channel's heartbeat and a document's
        // poll/realtime checks are equally gated, not just the Document one.
        if (nowProvider() < authHoldUntil) {
            return false
        }
        // For Document: check if realtime sync is needed
        if (resource is Document) {
            // A document parked by a write-rejection (#1462) is skipped BEFORE either
            // the Polling early-return or the realtime/fallback check below -- a parked
            // document must not re-send through Polling's fixed-interval path, nor
            // fall back to pulling on watch silence; both would still hammer the
            // server with the same refused change. The only way back in is a
            // successful push-pull on this attachment (clearWriteRejected) or an
            // explicit `Client.syncAsync(document)`, which bypasses the sync loop
            // entirely and calls `syncInternal` directly. A push the server DENIED
            // (ErrPermissionDenied) parks the same way: resending it every tick is a
            // webhook call per tick for an answer that will not change on its own.
            if (isWriteRejected() || pushDenied) {
                return false
            }
            // Polling has no watch stream, so it pushes and pulls on a fixed
            // interval regardless of local changes. Mirrors JS SDK PR #1243.
            if (syncMode == Client.SyncMode.Polling) {
                return nowProvider() - lastHeartbeatTime >= documentPollInterval
            }
            return needRealTimeSync() || watchStreamSilent(documentPollInterval)
        }

        // For Channel in Manual mode: never auto-sync
        if (syncMode == Client.SyncMode.Manual) {
            return false
        }

        // For Channel: check if heartbeat is needed
        return nowProvider() - lastHeartbeatTime >= heartbeatInterval
    }

    /**
     * `updateHeartbeatTime` updates the last heartbeat time.
     */
    fun updateHeartbeatTime() {
        lastHeartbeatTime = nowProvider()
    }

    fun cancelWatchJob() {
        cancelled = true
        watchJobHolder?.job?.cancel()
        watchJobHolder = null
    }
}

data class WatchJobHolder(val key: String, val job: Job)
