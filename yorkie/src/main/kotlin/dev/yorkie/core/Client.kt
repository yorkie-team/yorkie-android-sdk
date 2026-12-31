package dev.yorkie.core

import android.util.Log
import androidx.annotation.VisibleForTesting
import com.connectrpc.Code
import com.connectrpc.ConnectException
import com.connectrpc.ProtocolClientConfig
import com.connectrpc.ResponseMessage
import com.connectrpc.ServerOnlyStreamInterface
import com.connectrpc.extensions.GoogleJavaLiteProtobufStrategy
import com.connectrpc.getOrElse
import com.connectrpc.getOrThrow
import com.connectrpc.impl.ProtocolClient
import com.connectrpc.okhttp.ConnectOkHttpClient
import com.connectrpc.protocols.NetworkProtocol
import com.google.protobuf.ByteString
import dev.yorkie.api.PBChangePack
import dev.yorkie.api.fromSchemaRules
import dev.yorkie.api.toChangePack
import dev.yorkie.api.toPBChangePack
import dev.yorkie.api.toRevisionSummary
import dev.yorkie.api.toStoredChange
import dev.yorkie.api.toStoredChangeBytes
import dev.yorkie.api.v1.ActivateClientRequest
import dev.yorkie.api.v1.AttachDocumentResponse
import dev.yorkie.api.v1.DocEventType
import dev.yorkie.api.v1.WatchResponse
import dev.yorkie.api.v1.YorkieServiceClient
import dev.yorkie.api.v1.YorkieServiceClientInterface
import dev.yorkie.api.v1.attachDocumentRequest
import dev.yorkie.api.v1.broadcastRequest
import dev.yorkie.api.v1.channelDescriptor
import dev.yorkie.api.v1.createRevisionRequest
import dev.yorkie.api.v1.deactivateClientRequest
import dev.yorkie.api.v1.detachDocumentRequest
import dev.yorkie.api.v1.documentDescriptor
import dev.yorkie.api.v1.getRevisionRequest
import dev.yorkie.api.v1.listRevisionsRequest
import dev.yorkie.api.v1.peekChannelRequest
import dev.yorkie.api.v1.pushPullChangesRequest
import dev.yorkie.api.v1.refreshChannelRequest
import dev.yorkie.api.v1.removeDocumentRequest
import dev.yorkie.api.v1.resourceDescriptor
import dev.yorkie.api.v1.restoreRevisionRequest
import dev.yorkie.api.v1.watchRequest
import dev.yorkie.document.Document
import dev.yorkie.document.Document.Event.AuthError
import dev.yorkie.document.Document.Event.AuthError.AuthErrorMethod.PushPull
import dev.yorkie.document.Document.Event.EpochMismatch
import dev.yorkie.document.Document.Event.PresenceChanged.MyPresence.Initialized
import dev.yorkie.document.Document.Event.PresenceChanged.Others
import dev.yorkie.document.Document.Event.StreamConnectionChanged
import dev.yorkie.document.Document.Event.SyncStatusChanged
import dev.yorkie.document.Document.Event.WriteRejected
import dev.yorkie.document.RestoreResult
import dev.yorkie.document.change.Change
import dev.yorkie.document.json.JsonObject
import dev.yorkie.document.presence.P
import dev.yorkie.document.presence.PresenceChange
import dev.yorkie.document.presence.PresenceInfo
import dev.yorkie.document.presence.Presences.Companion.asPresences
import dev.yorkie.document.toDroppedChange
import dev.yorkie.presence.Channel
import dev.yorkie.presence.ChannelEvent
import dev.yorkie.presence.Presence
import dev.yorkie.util.Logger.Companion.log
import dev.yorkie.util.Logger.Companion.logDebug
import dev.yorkie.util.Logger.Companion.logError
import dev.yorkie.util.OperationResult
import dev.yorkie.util.SUCCESS
import dev.yorkie.util.YorkieException
import dev.yorkie.util.YorkieException.Code.ErrAlreadyAttached
import dev.yorkie.util.YorkieException.Code.ErrChangeTooLarge
import dev.yorkie.util.YorkieException.Code.ErrClientNotActivated
import dev.yorkie.util.YorkieException.Code.ErrDocumentNotAttached
import dev.yorkie.util.YorkieException.Code.ErrDocumentNotDetached
import dev.yorkie.util.YorkieException.Code.ErrDocumentSizeExceedsLimit
import dev.yorkie.util.YorkieException.Code.ErrEpochMismatch
import dev.yorkie.util.YorkieException.Code.ErrInvalidArgument
import dev.yorkie.util.YorkieException.Code.ErrInvalidServerSeq
import dev.yorkie.util.YorkieException.Code.ErrPresenceBaseUnavailable
import dev.yorkie.util.YorkieException.Code.ErrRefused
import dev.yorkie.util.YorkieException.Code.ErrSessionNotFound
import dev.yorkie.util.YorkieException.Code.ErrUnauthenticated
import dev.yorkie.util.YorkieException.Code.ErrWatchStreamIdle
import dev.yorkie.util.checkYorkieError
import dev.yorkie.util.createSingleThreadDispatcher
import dev.yorkie.util.errorCodeOf
import dev.yorkie.util.errorMetadataOf
import dev.yorkie.util.handleConnectException
import dev.yorkie.util.toYorkieAttachFailure
import java.io.Closeable
import java.io.InterruptedIOException
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.DurationUnit
import kotlin.time.toDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.onClosed
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import dev.yorkie.api.v1.ChannelEvent.Type as PbChannelEventType

/**
 * Initializers for missing root keys when attaching a [Document].
 *
 * Each map key is authoritative: its initializer receives that key and is invoked only when the
 * server-provided root does not contain it. The absence guard checks only the mapped key itself —
 * an initializer is expected to write only that key; writes to other keys are not guarded against
 * and are not part of the documented contract. Initial values become ordinary Yorkie changes but
 * are history-exempt via `skipHistory`, so they never enter the undo/redo history. Concurrent
 * first attachments may both initialize a missing key and converge through normal CRDT conflict
 * resolution.
 *
 * The initializer is a `suspend JsonObject.(key: String) -> Unit` lambda, which is awkward to
 * construct from Java; Java consumers should prefer the no-`initialRoot` [attachDocument]
 * overload instead.
 */
public typealias InitialRoot = Map<String, suspend JsonObject.(key: String) -> Unit>

/**
 * Percent-encodes the separator and the escape character itself in [part], so a namespace
 * component can never forge one. Without this, [namespaceOf]'s join is not injective:
 * `apiKey`/`clientKey` come verbatim from [Client.Options] and `docKey` is caller-supplied, so a
 * clientKey containing `/` could join to the same namespace as a different
 * (apiKey, clientKey, docKey) triple — two distinct identities sharing one store namespace and
 * one session lock. Escaping `%` before `/` keeps the encoding reversible and collision-free.
 * Ported from JS `client.ts` (`3b9c668c`, #1402).
 */
private fun escapeNamespacePart(part: String) = part.replace("%", "%25").replace("/", "%2F")

/**
 * Builds the `apiKey/clientKey/docKey` identity namespace used for both the `DocStore` key and
 * the single-active-session lock name (see [Client.storeKey]). Each component is escaped via
 * [escapeNamespacePart], so the mapping from identity to namespace is one-to-one. Ported from JS
 * `client.ts` (`3b9c668c`, #1402).
 */
private fun namespaceOf(
    apiKey: String,
    clientKey: String,
    docKey: String,
): String {
    val safeApiKey = escapeNamespacePart(apiKey)
    val safeClientKey = escapeNamespacePart(clientKey)
    val safeDocKey = escapeNamespacePart(docKey)
    return "$safeApiKey/$safeClientKey/$safeDocKey"
}

// Backs [generateClientKey]'s "was this key supplied or defaulted?" check. A plain
// `HashSet` would leak one entry per [Client.Options] ever constructed with a defaulted
// [Client.Options.key]; `WeakHashMap`-backed membership lets a generated key be reclaimed once
// nothing else references the `String` anymore (the [Client.Options] instance that minted it, or
// any copy of its `key`), same lifetime as the string itself. `synchronizedSet` because
// [Client.Options] instances — hence [generateClientKey] calls — can be constructed from any
// thread.
private val generatedClientKeys: MutableSet<String> =
    Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

/**
 * Default-value generator for [Client.Options.key]: mints a fresh random key and records it into
 * [generatedClientKeys], so [Client]'s constructor can later tell a defaulted key apart from one
 * the caller passed explicitly ([Client.Options] has no public "was key supplied?" bit of its
 * own, unlike JS's optional `opts.key?: string`). Public signature/`copy`/`equals` of
 * [Client.Options] are unchanged: this only replaces the default-value *expression*, not the
 * property's type. A caller who explicitly re-passes a value that happens to already be in the set
 * (e.g. re-supplying a previously generated key) is indistinguishable from a defaulted key and
 * warns falsely — accepted: the cost is one extra warning, not a correctness break. CSPRNG:
 * `UUID.randomUUID()` is RFC 4122 v4 (variant 2) backed by the JDK's `SecureRandom`, so JS's
 * `3b9c668c` CSPRNG half (replacing a `Math.random()`-seeded `uuid()`) is N/A here — Android's
 * default was already cryptographically strong (probed at `b1fa0d39`).
 */
private fun generateClientKey(): String {
    val key = UUID.randomUUID().toString()
    generatedClientKeys.add(key)
    return key
}

/**
 * Client that can communicate with the server.
 * It has [Document]s and sends changes of the documents in local
 * to the server to synchronize with other replicas in remote.
 *
 * A single-threaded, [Closeable] [dispatcher] is used as default.
 * Therefore you need to [close] the client, when the client is no longer needed.
 * If you provide your own [dispatcher], it is up to you to decide [close] is needed or not.
 */
public class Client(
    host: String,
    private val options: Options,
    private val unaryClient: OkHttpClient = OkHttpClient.Builder()
        .build(),
    private val streamClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.MINUTES)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build(),
) : Closeable {
    private val dispatcher = createSingleThreadDispatcher("YorkieClient")
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val activationJob = SupervisorJob()

    private val attachments = ConcurrentHashMap<String, Attachment<out Attachable>>()

    // Every attachment this client registered and has not torn down yet, with the key it
    // was registered under. `attachments` keeps at most one attachment per key, so an
    // attach that takes a key another attachment already holds writes over the old one
    // (an in-flight `attachDocument` and a same-key `attachChannel` can do this: the
    // channel attach checks the key before it waits on the per-key mutex). Teardown still
    // has to reach the evicted one. Entries are added where `attachments` is written and
    // removed by `detachInternal`. [Attachment] has identity equality.
    private val liveAttachments = ConcurrentHashMap<Attachment<out Attachable>, String>()

    // Counts teardowns, so work started under one session can tell that the client was torn
    // down underneath it. Atomic: the keepalive deactivate runs on GlobalScope +
    // Dispatchers.IO, off this client's own dispatcher. See [captureSession].
    private val sessionGeneration = AtomicInteger()

    // attachingDocs holds keys with an in-flight attach. attachments is only
    // populated after the attach round-trip resolves, so this set is needed
    // to reject a concurrent duplicate attach of the same key. Touched only
    // inside attachDocument's scope.async, which runs on the single client
    // dispatcher, so no additional synchronization is needed.
    private val attachingDocs = mutableSetOf<String>()

    // Set immediately when deactivate is requested so the sync loop exits early and
    // suppresses errors from in-flight RPCs. Volatile because the keepalive deactivate
    // path runs on a different thread (GlobalScope + Dispatchers.IO).
    @Volatile
    @VisibleForTesting
    internal var deactivating = false
    private var syncLoopJob: Job? = null

    private val _status = MutableStateFlow<Status>(Status.Deactivated)
    public val status = _status.asStateFlow()

    public val isActive: Boolean
        get() = status.value is Status.Activated

    private val projectBasedRequestHeader = mapOf(
        "x-shard-key" to listOf("${options.apiKey.orEmpty()}/${options.key}"),
    )

    private val String.attachmentBasedRequestHeader
        get() = mapOf(
            "x-shard-key" to listOf("${options.apiKey.orEmpty()}/$this"),
        )

    private val mutexForAttachments = mutableMapOf<String, Mutex>()
    private val Attachable.mutex
        get() = mutexForAttachments.getOrPut(getKey()) { Mutex() }

    // Per-store-key FIFO of pending persist writes. Every write goes through
    // enqueueWrite, which registers it atomically via [ConcurrentHashMap.compute]:
    // writers run on the client dispatcher (append, persistAfterSync, the attach base), but
    // removeFromStore can also run from a keepalive GlobalScope detach, and close()'s runBlocking
    // drain reads the map from the caller's thread — hence a concurrent map.
    // Internal (not private) so ClientPersistenceTest can assert the detach-time prune.
    @VisibleForTesting
    internal val persistQueues = ConcurrentHashMap<String, Job>()

    // Per-store-key incremental-persistence bookkeeping:
    // how large the stored snapshot/log already are, how many changes are appended, the highest
    // clientSeq already carried, and whether the last write to this key failed. Written from the
    // onLocalChange-triggered append() and the sync-persist site (persistAfterSync), both confined to
    // the client's single dispatcher; PersistState.poisoned is additionally set from the
    // Dispatchers.IO failure callback in persistSnapshotOrPoison, which is why it is @Volatile and
    // why every write helper re-reads the entry from this map rather than closing over it. Being
    // confined to the client dispatcher means append()/persistAfterSync never run CONCURRENTLY
    // with each other, but it does not make either of them atomic: both suspend into the
    // document's own dispatcher (a suspension point), and another coroutine already queued on the
    // client dispatcher can interleave in that window — hence append()'s re-read-after-every-hop
    // discipline.
    @VisibleForTesting
    internal val persistStates = ConcurrentHashMap<String, PersistState>()

    // Per-store-key chain of hook-launched append() runs (folded onto the incremental
    // design): registered atomically from Document.onLocalChange (document
    // dispatcher) so drainPersist/drainAllPersists can join an append that has not reached
    // enqueueWrite yet. Entries remove themselves on completion, like persistQueues.
    private val persistTriggers = ConcurrentHashMap<String, Job>()

    // True only for the FIRST Client built from a given generated key string (D3,
    // spec 038_sync-js-sdk-v0725-pre-attach-reissue): the consume-once `remove` just
    // below means a second `Client(Options(key = prev.options.key))` reusing that
    // same string finds it already gone from [generatedClientKeys], so it reads as an
    // explicit key -- exactly the shared-key case where a pre-attach re-issue would be
    // unsound (another session of the same key may already hold the same lamports).
    // Read once here, before the docStore warning below (which must see the SAME
    // generated-or-not verdict this field freezes, not a second, already-consumed
    // membership check).
    private val keyGenerated: Boolean

    // Per-document-key claim: once a document of this client has minted operations
    // under an actor (reissued-to or synced-under), a second never-synced document of
    // the SAME key is declined a re-issue of its own (context §3.2's "claim"). Written
    // from attachDocument (client dispatcher) and from a keepalive detachDocument
    // running on GlobalScope + Dispatchers.IO -- hence a concurrent map, not a plain
    // one confined to the client dispatcher like [attachingDocs].
    private val reissueClaims = ConcurrentHashMap<String, String>()

    init {
        // A store with no caller-supplied key cannot survive a restart, by construction: the
        // generated key (see [generateClientKey]) is per-instance, and it scopes both the store
        // keys ([storeKey]) and the actor the server derives. The next launch addresses a fresh
        // namespace, so it restores nothing and orphans what the last one wrote — no
        // actor-mismatch event fires, because the old entries are never reached. Warn where the
        // two options meet: neither is wrong alone, the loss is silent, and [DocStore] has no
        // prune to reclaim the orphans. Ported from JS `client.ts`'s constructor warning
        // (`3b9c668c`/#1402); `Options.key` has no "was it supplied?" bit of its own (a
        // generator-recorded weak set stands in for JS's `opts.key` optionality), so this reads
        // [generatedClientKeys] instead of an `opts.key` presence check.
        val wasGenerated = options.key in generatedClientKeys
        // D3 consume-once: a generated key is per-instance ONLY the first time it is
        // used to build a Client. Removing it here (not merely reading it) means a
        // caller who re-passes a previously generated key string to build a SECOND
        // Client (e.g. simulating "another session of the same key") gets an explicit
        // key the second time -- generatedClientKeys no longer contains it to say
        // otherwise. Port yorkie-js-sdk `client.ts`'s `keyGenerated` (`ed25355e`,
        // #1449, yorkie#2111), adapted for Android's weak-set stand-in for JS's
        // `opts.key` optionality (see [generateClientKey]'s own KDoc).
        generatedClientKeys.remove(options.key)
        keyGenerated = wasGenerated
        if (options.docStore != null && wasGenerated) {
            logError(
                "PS",
                "c:\"${options.key}\" offline persistence needs a stable clientKey: `docStore` " +
                    "is set but `key` is not, so a random one was generated for this instance. " +
                    "The next launch addresses a different namespace, silently restoring " +
                    "nothing and stranding what this one persists. Pass `key` as an opaque " +
                    "random value your app mints once and persists across launches (not a " +
                    "user id or a device id).",
            )
        }
    }

    /**
     * Whether a never-synced document of [key] may re-issue its tickets to [actor]
     * on this attach (D3 + context §3.2's claim): the client's key must have been
     * generated (an explicit key keeps the initial actor, since another session of
     * the key may already hold the same lamports), AND no document of this SAME key
     * has already minted operations under a DIFFERENT actor on this client.
     */
    private fun claimReissue(actor: String, key: String): Boolean {
        return keyGenerated && reissueClaims[key] != actor
    }

    /**
     * Records that [key] has minted operations under [actor] on this client, so a
     * later never-synced document of the same key is declined a re-issue
     * ([claimReissue]). Never released -- the claim is for the LIFETIME of this
     * client instance, matching yorkie-js-sdk's own "taken once, never freed" claim.
     */
    private fun markReissueClaim(actor: String, key: String) {
        reissueClaims[key] = actor
    }

    /**
     * Derives the [DocStore] key for [docKey]: `<apiKey>/<clientKey>/<docKey>`, escaped via
     * [namespaceOf] so a `/` or `%` inside any of the three parts cannot forge a collision with a
     * different identity's namespace. The session lock name (`"yorkie-session:${storeKey(...)}"`)
     * is derived from this same key, so this one change scopes both. Ported from JS `client.ts`
     * (`2291bf67`/#1338, escaping added in `3b9c668c`/#1402); `apiKey` may be null on Android
     * (`options.apiKey ?: ""`).
     */
    private fun storeKey(docKey: String) = namespaceOf(options.apiKey ?: "", options.key, docKey)

    /**
     * Chains [block] after any already-enqueued write for [key] so concurrent enqueues cannot
     * land out of order, and runs it on [Dispatchers.IO] under [NonCancellable]: Kotlin's structured concurrency
     * cancels a child job immediately on `scope.cancel()`, which is not JS promise semantics — an
     * in-flight store write for the last local edit must not be interrupted mid-write just
     * because [close] moved on. Running on [Dispatchers.IO] (rather than the client's own
     * single-thread [dispatcher]) matters specifically for [close]: that dispatcher is shut down
     * right after the bounded drain below gives up on a slow write, and a write still suspended at
     * that point would be permanently rejected on its next resumption if it depended on the
     * now-closed dispatcher — [NonCancellable] alone only suppresses cooperative cancellation
     * checks, it does not protect a suspended continuation from a dispatcher that refuses to run
     * it at all. [drainPersist]/[drainAllPersists] give a caller a bounded chance to OBSERVE
     * completion before tearing down; the write itself keeps running on [Dispatchers.IO]
     * independently of that bound and of the client dispatcher's lifecycle. [onFailure] runs
     * inside the same [NonCancellable] section, on [Dispatchers.IO] — never thrown further. This
     * is the single chained-write primitive every store write (snapshot, append, meta, remove)
     * goes through (this replaced the earlier single-blob [enqueuePersist]).
     *
     * Registration is atomic — [ConcurrentHashMap.compute], the shape JS (57131568)
     * gave the single-blob `enqueuePersist` — because the hook-driven [append],
     * [persistAfterSync] and a keepalive [removeFromStore] can chain onto the same key from
     * different coroutines. JS's other half, "take the snapshot INSIDE the chained job", does NOT
     * apply to the incremental design: an incremental write's bytes and its watermark must come
     * from ONE atomic read ([Document.persistBase] / [Document.pendingChangesAfter]) and
     * [PersistState] is advanced in the same non-suspending step, BEFORE the write is chained —
     * so [block] only ever carries already-captured bytes. The zero-suspension guarantee that
     * shape exists for is kept by [triggerAppend] + [persistTriggers] instead.
     *
     * A completed job removes itself from [persistQueues] while it is still the tail (JS
     * `persistToStore`'s `finally`), so the map does not keep one
     * finished [Job] per key alive for the rest of the session — [drainPersist] and
     * [drainAllPersists] re-check the map, so an absent key reads as quiescent. Pre-existing
     * shape, unchanged: a write enqueued after [close] cancelled [scope] (e.g. a
     * [removeFromStore] from a keepalive detach) never starts and is skipped.
     */
    private fun enqueueWrite(
        key: String,
        onFailure: (Throwable) -> Unit = { logError("PS", "persist $key failed", it) },
        block: suspend () -> Unit,
    ): Job {
        val job = checkNotNull(
            persistQueues.compute(key) { _, previous ->
                scope.launch(Dispatchers.IO) {
                    withContext(NonCancellable) {
                        previous?.join()
                        runCatching { block() }.onFailure(onFailure)
                    }
                }
            },
        )
        job.invokeOnCompletion { persistQueues.remove(key, job) }
        return job
    }

    /**
     * Chains a plain snapshot write for [key]: errors logged, never thrown, [poisoned][
     * PersistState.poisoned] left untouched. Used for the ack-handled, already-reset sync paths;
     * the attach-base write and the append repair/compaction paths go through
     * [persistSnapshotOrPoison] instead, so a failure there poisons the key for the next write to
     * repair.
     */
    private fun persistToStore(key: String, bytes: ByteArray) {
        val store = options.docStore ?: return
        enqueueWrite(key) { store.saveSnapshot(key, bytes) }
    }

    /** Chains one appended change for [key]; [onFailure] is the caller's poison-on-failure hook. */
    private fun appendToStore(
        key: String,
        change: StoredChange,
        onFailure: (Throwable) -> Unit,
    ) {
        val store = options.docStore ?: return
        enqueueWrite(key, onFailure) { store.appendChange(key, change) }
    }

    /** Chains a meta-only write for [key]: leaves the snapshot and the log alone. */
    private fun saveMetaToStore(key: String, bytes: ByteArray) {
        val store = options.docStore ?: return
        enqueueWrite(key) { store.saveMeta(key, bytes) }
    }

    /**
     * Chains a snapshot write for [key] that is ALSO a repair: on failure, re-reads [key]'s
     * [PersistState] from [persistStates] (a detach may have removed it between enqueue and
     * failure) and sets [PersistState.poisoned], so the next write for this key writes a fresh
     * snapshot instead of appending into a hole a failed write may have left ("every snapshot write is also a repair").
     */
    private fun persistSnapshotOrPoison(key: String, snapshot: ByteArray) {
        val store = options.docStore ?: return
        enqueueWrite(
            key,
            onFailure = {
                persistStates[key]?.poisoned = true
                logError("PS", "persist $key failed; poisoned for repair on next write", it)
            },
        ) { store.saveSnapshot(key, snapshot) }
    }

    /**
     * Waits for [key]'s persist chain to become quiescent, bounded to 5s (spec 025 MEDIUM-1).
     * Registration is synchronous with the local change that triggers it: the hook
     * registers its [append] launch in [persistTriggers] before anything suspends, so there is no
     * not-yet-registered write to poll for — joining the trigger (if any) and then the job
     * currently at [key] (if any) covers the whole chain; a second pass can only find something
     * new if a write was chained concurrently while this suspended, which the
     * `job === persistQueues[key]` recheck below still covers. Called from [detachInternal] before
     * it clears the local-change hook and releases the lease, so a write enqueued for the last
     * local edit is not silently dropped by the caller moving on.
     */
    private suspend fun drainPersist(key: String) {
        withTimeoutOrNull(5_000) {
            while (true) {
                persistTriggers[key]?.join()
                val job = persistQueues[key] ?: break
                job.join()
                if (persistQueues[key] === job) break
            }
        }
    }

    /**
     * [drainPersist] for every store key with a pending write. [close] runs this bounded (by its
     * own [withTimeoutOrNull] at the call site) before cancelling the client scope, so an abrupt
     * close still flushes the last edit instead of dropping it mid-write (spec 025 MEDIUM-1).
     */
    private suspend fun drainAllPersists() {
        while (true) {
            // Copy constructors, not toList()/toMap(): those read size then next(), which throws
            // when a finished job removes itself from the map in between.
            ArrayList(persistTriggers.values).forEach { it.join() }
            val current = HashMap(persistQueues)
            if (current.isEmpty()) break
            current.values.forEach { it.join() }
            if (HashMap(persistQueues) == current) break
        }
    }

    /**
     * Removes [docKey]'s envelope from the configured [DocStore], if any. Chained on [key]'s own
     * write queue via [enqueueWrite] and AWAITED (`.join()`) — never fire-and-forget — because
     * bypassing the chain would let an in-flight write enqueued just before this call resurrect
     * the entry this call exists to destroy (JS `removeFromStore`). Called
     * from the restore-failure / tier-3-purge / epoch-re-anchor recovery paths, and — as of JS
     * v0.7.22 — from `detachDocument` (both
     * branches), `removeDocument`, and the sync-Removed path; never from `deactivateInternal`,
     * so a deactivated-but-not-detached document's entry survives for the next session. Failures
     * are logged, never thrown.
     */
    private suspend fun removeFromStore(docKey: String) {
        val store = options.docStore ?: return
        val key = storeKey(docKey)
        enqueueWrite(
            key,
            onFailure = { logDebug("PS", "store remove $docKey failed: ${it.message}") },
        ) { store.remove(key) }.join()
    }

    /**
     * The [Document.onLocalChange] handler: launches one [append] for [attachment] on the client
     * dispatcher (where [PersistState] is confined), chained after the previous launch for the
     * same key and registered in [persistTriggers] with zero suspension in front of it — so a drain joins it before sampling [persistQueues] even
     * though [append] itself hops to the document dispatcher before it chains a write. Not
     * suspending: it runs on the DOCUMENT dispatcher, inside `updateAsync`/undo-redo. One thrown
     * [append] is logged, never propagated (it used to end the events
     * collector and silently stop persistence for the rest of the session);
     * [CancellationException] propagates normally.
     */
    private fun triggerAppend(attachment: Attachment<out Attachable>) {
        val document = attachment.resource as? Document ?: return
        val key = storeKey(document.getKey())
        val job = checkNotNull(
            persistTriggers.compute(key) { _, previous ->
                scope.launch {
                    previous?.join()
                    try {
                        append(attachment)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logError(
                            "PS",
                            "persist hook threw for ${document.getKey()}; this change is " +
                                "not persisted, the hook stays installed",
                            e,
                        )
                    }
                }
            },
        )
        job.invokeOnCompletion { persistTriggers.remove(key, job) }
    }

    /**
     * The persist handler — run by [triggerAppend] off [Document.onLocalChange], and as a
     * catch-up from the attach flow and [persistAfterSync]: driven off the PENDING QUEUE via
     * [Document.pendingChangesAfter] rather than an event payload, so a coalesced or missed
     * trigger cannot silently drop a change (JS `append`, `client.ts`). NOT atomic end-to-end:
     * every call this function makes into [document] ([Document.pendingChangesAfter],
     * [Document.persistBase]) is
     * itself `suspend` and hops to the document's OWN dispatcher, which is a suspension point on
     * the client's single-threaded dispatcher — another queued coroutine (`persistAfterSync`, a
     * repeat `append`) can run in that window and mutate this key's [PersistState] (the function is
     * NOT non-suspending after the state lookup, and thread-confined is a weaker claim than that:
     * it stopped being true once [Document.pendingChangesAfter] stopped being a plain field read). So every
     * read of [persistStates] after a hop is a FRESH read (the entry may have been removed by a
     * detach, or advanced by a racing writer), and every watermark update uses `maxOf` against the
     * CURRENT value rather than overwriting it, so a result from before the hop can never move the
     * watermark backwards or re-append an entry a racing writer already carried.
     */
    private suspend fun append(attachment: Attachment<out Attachable>) {
        if (!attachment.persistsToStore) return
        val document = attachment.resource as? Document ?: return
        val key = storeKey(document.getKey())
        val stateBeforeHop = persistStates[key] ?: return
        if (stateBeforeHop.poisoned) {
            // Repair: never append into a holed log. Writing a snapshot loses nothing — it
            // embeds the whole pending queue — while appending would leave the gap unrepaired.
            persistBaseOrPoison(key, document)
            return
        }
        // Suspend hop #1: document.pendingChangesAfter returns a COPY taken under the document's
        // own dispatcher. Everything below, up to the next hop, runs non-suspending.
        val pending = document.pendingChangesAfter(stateBeforeHop.lastAppendedClientSeq)
        val stateAfterReadHop = persistStates[key] ?: return
        for (change in pending) {
            if (change.id.clientSeq <= stateAfterReadHop.lastAppendedClientSeq) {
                // Already carried by a racing writer (persistAfterSync, or a repeat append
                // run) that advanced the watermark past this entry during hop #1 above.
                continue
            }
            val bytes = change.toStoredChangeBytes()
            stateAfterReadHop.lastAppendedClientSeq =
                maxOf(stateAfterReadHop.lastAppendedClientSeq, change.id.clientSeq)
            stateAfterReadHop.logBytes += bytes.size
            stateAfterReadHop.changeCount += 1
            appendToStore(key, StoredChange(change.id.clientSeq, bytes)) {
                stateAfterReadHop.poisoned = true
                logError("PS", "append $key failed; poisoned for repair on next write", it)
            }
        }
        if (shouldCompact(stateAfterReadHop)) {
            // Suspend hop #2 (inside the helper). The watermark is seeded from
            // the SAME atomic read compaction takes, which is the just-appended tail when
            // quiescent and the safer value when an edit landed in between (JS leaves this
            // field as-is here).
            persistBaseOrPoison(key, document)
        }
    }

    /**
     * Writes a fresh base for [key] — a [Document.persistBase] snapshot — and resets its
     * [PersistState] to it. The ONE path every base written after a `persistBase()` hop goes
     * through: the pull and repair branches of [persistAfterSync], and the poisoned-repair and
     * compaction paths of [append]. Kotlin-forced hardening: `persistBase()` suspends into the document's own dispatcher, and
     * an onLocalChange-triggered append can append a NEWER change in that window. A base read before that edit does
     * not contain it, yet writing the base would clear the log entry that does
     * ([DocStore.saveSnapshot] drops the log) while [PersistState.lastAppendedClientSeq] already
     * claims it — the change would then exist in neither place. So the state is re-read after
     * the hop and, when its watermark leads the base's, the base is re-taken (bounded to three
     * attempts); if it is still behind, the stale base is NOT written: the key is poisoned
     * instead, so the next write (an edit or a sync) repairs with a fresh snapshot, and the
     * stored entry stays the old base plus its complete log. The watermark only ever advances
     * (`maxOf`): a plain assignment on the sync site used to regress it. JS has no such window —
     * its persist runs synchronously inside the event publish.
     */
    private suspend fun persistBaseOrPoison(key: String, document: Document) {
        repeat(3) {
            val base = document.persistBase()
            val state = persistStates[key] ?: return
            if (state.lastAppendedClientSeq <= base.lastCarriedClientSeq) {
                state.snapshotBytes = base.snapshot.size
                state.logBytes = 0
                state.changeCount = 0
                state.poisoned = false
                state.lastAppendedClientSeq =
                    maxOf(state.lastAppendedClientSeq, base.lastCarriedClientSeq)
                persistSnapshotOrPoison(key, base.snapshot)
                return
            }
        }
        persistStates[key]?.poisoned = true
        logDebug("PS", "base for $key kept trailing its log; poisoned for repair on next write")
    }

    /**
     * The incremental half of a store-backed restore (yorkie-js-sdk#1354/#1355), run right after [Document.restoreFromBytes] returned
     * [RestoreResult.Restored] for [stored]'s snapshot: snapshot watermark → meta → log
     * validation → replay, or a [Document.Event.Reason.LogDiscontinuity] report plus a rewrite of
     * the base when the log cannot back the header. A method of its own only to keep the attach
     * flow's nesting readable; it is called from exactly one place and shares that caller's
     * try/catch.
     */
    private suspend fun restoreStoredLog(
        document: Document,
        documentKey: String,
        stored: StoredDoc,
    ) {
        // The snapshot already embeds every change pending at
        // the moment it was taken (persistBase's atomic read),
        // so this is "the highest clientSeq the snapshot
        // already carries" — read BEFORE meta, which
        // describes the server's position and not the
        // snapshot's contents.
        //
        // The `max` here is a guard rather than a live branch:
        // a document's pending queue only ever holds changes
        // above its checkpoint (an ack removes them), so the
        // carried value leads whenever the queue is non-empty.
        // It was load-bearing while `saveMeta` trimmed the log
        // and a snapshot's queue could go stale against an
        // advancing checkpoint; that state is now unreachable.
        // Kept because the ordering it asserts is what makes
        // the two-watermark split correct, and a future change
        // that reintroduces trimming would need it again.
        //
        // The document's own counter joins the max too (yorkie-js-sdk#1395):
        // it is the highest clientSeq this client has MINTED, and a minted
        // sequence is never replayable whether the snapshot carries it or
        // the log lost it. It normally ties the other two (the counter
        // equals the last pending entry, or the checkpoint when the queue
        // is empty), so it only leads for a base THIS branch's own repair
        // rewrote: the repair below persists the snapshot with the acked
        // checkpoint carried forward as the counter, deliberately ahead of
        // the snapshot's own checkpoint. Without it, the first edit
        // appended after such a repair starts above `watermark + 1` and
        // the contiguity guard below discards it.
        val carried = document.pendingChangesAfter(0u)
        val snapshotWatermark = maxOf(
            carried.lastOrNull()?.id?.clientSeq ?: 0u,
            document.checkPoint.clientSeq,
            document.changeID.clientSeq,
        )

        // A corrupt or zero-length meta header only loses the header, not the snapshot or the
        // log, so it is treated as absent and the log goes through the same validation as a
        // no-meta restore. It is caught in its OWN try, never by the outer catch, which would
        // discard a snapshot that restored fine and misclassify it as ActorMismatch/RestoreFailed.
        // restoreMetaFromBytes is all-or-nothing, so a thrown decode leaves checkPoint/changeID
        // exactly as the snapshot restore set them. Re-sending changes the server already acked
        // is harmless: the server skips them.
        stored.meta?.let { metaBytes ->
            try {
                document.restoreMetaFromBytes(metaBytes)
            } catch (e: Throwable) {
                coroutineContext.ensureActive()
                logDebug("AD", "persisted meta undecodable; treating it as absent: ${e.message}")
            }
        }

        val ackedWatermark = document.checkPoint.clientSeq
        // #1355 (8cf346ae): meta carries TWO positions — the acked checkpoint and changeID
        // (how many changes this client has minted). They differ whenever an edit is minted
        // while a sync is in flight: the push already captured only the earlier changes, so
        // the checkpoint advances past them, but changeID already counts the in-flight edit
        // too. Validating against the checkpoint alone would accept the loss of exactly that
        // trailing log entry — restoreAppendedChanges refuses to pull the counter back, so
        // the next edit mints a clientSeq gap, and every subsequent push takes
        // ErrInvalidClientSeq with no re-anchor: the document never syncs again. Reading
        // AFTER meta and taking the max means an empty log also validates against the right
        // watermark; with no meta this reduces to the checkpoint comparison.
        val headerWatermark = maxOf(
            ackedWatermark,
            document.changeID.clientSeq,
        )
        val fresh = stored.changes.filter {
            it.clientSeq > snapshotWatermark
        }
        val lastReplayable =
            fresh.lastOrNull()?.clientSeq
                ?: snapshotWatermark
        val backsTheHeader =
            lastReplayable >= headerWatermark
        if (fresh.isNotEmpty() || !backsTheHeader) {
            // Each decode failure (a corrupt/zero-length
            // entry) is caught in its OWN try — a corrupt
            // LOG entry says nothing about the snapshot.
            val decoded: List<Change>? = try {
                fresh.map { it.bytes.toStoredChange() }
            } catch (e: Throwable) {
                coroutineContext.ensureActive()
                logDebug(
                    "AD",
                    "persisted change log undecodable; " +
                        "keeping the snapshot: " +
                        e.message,
                )
                null
            }
            val contiguous = decoded != null &&
                decoded.zipWithNext().all { (a, b) ->
                    b.id.clientSeq == a.id.clientSeq + 1u
                }
            val startsRight = fresh.isEmpty() ||
                fresh.first().clientSeq ==
                snapshotWatermark + 1u
            // restoreAppendedChanges'
            // documented precondition (quiescent, same
            // actor) is enforced HERE, not inside it.
            val sameActor = decoded != null &&
                decoded.all {
                    it.id.actor == requireActorId()
                }
            if (decoded == null || !backsTheHeader ||
                !contiguous || !startsRight || !sameActor
            ) {
                // Reported rather than thrown, because what
                // is lost here is the *log*, not the
                // envelope — and the event exists to say
                // what was lost. Routing this through the
                // generic restore failure would hand the
                // app the snapshot's pending changes (often
                // none) and call it an actor mismatch.
                emitLocalChangesDropped(
                    document,
                    Document.Event.Reason.LogDiscontinuity,
                    decoded.orEmpty(),
                )
                // Undoes the header: it described a
                // position the log cannot back, so
                // keeping it would leave the document
                // claiming content its root does not
                // have — and the server would never
                // resend it.
                // Same bytes, same actor as the
                // restore above: cannot mismatch, so
                // the RestoreResult is not consulted.
                document.restoreFromBytes(stored.snapshot)
                // ...except the counter, which is not a
                // claim about content (yorkie-js-sdk#1395).
                // The snapshot's own counter can trail the
                // header's ACKED checkpoint (an edit minted
                // while a sync was in flight): resuming at
                // the snapshot's counter mints those
                // sequences again, the server skips them as
                // duplicates, and the next ack -- whose
                // clientSeq covers them -- drops them from
                // the pending queue as pushed. Carrying the
                // ACKED CHECKPOINT forward, not the header's
                // raw counter: the server validates
                // continuity from the position it holds, so
                // the next change is that position plus one,
                // and resuming at the counter could lead
                // past it and wedge every later push on
                // ErrInvalidClientSeq.
                document.advanceClientSeqTo(ackedWatermark)
                // Re-serializes the repaired document rather
                // than writing `stored.snapshot` straight
                // back: restoreFromBytes above already
                // returned every OTHER field to the
                // snapshot's own values, so toBytes() here
                // re-emits that identical envelope with the
                // advanced counter as the one difference.
                // Persisting the stale bytes instead would
                // silently repeat this same repair -- and its
                // clientSeq reuse -- on the next reload.
                persistToStore(
                    storeKey(documentKey),
                    document.toBytes(),
                )
            } else {
                document.restoreAppendedChanges(
                    decoded,
                    ackedWatermark,
                )
            }
        }
    }

    /**
     * Chains [decide] onto [key]'s persist queue, exactly the atomic shape [enqueueWrite] uses
     * for a store write, EXCEPT it runs on [scope]'s own (client) dispatcher instead of
     * [Dispatchers.IO]: [decide] re-reads [PersistState] and [Document] state that the rest of
     * this file's persist machinery ([append], [persistAfterSync], [persistBaseOrPoison]) assumes
     * is confined to the client dispatcher, never [Dispatchers.IO]. The job this installs joins
     * [ConcurrentHashMap.compute]'s own `previous` parameter -- the value already occupying
     * [persistQueues]`[key]` at the moment this is called, captured atomically before the new job
     * starts running -- never the job it is itself installing, so there is no self-join deadlock.
     *
     * That job keeps occupying [persistQueues]`[key]` for its entire body, including the suspend
     * call into [decide]: so a [drainPersist]/[drainAllPersists] call (and so [detachInternal]/
     * [close]) that lands while [decide] is still running sees an ordinary pending write and waits
     * for it, the same as any [enqueueWrite] job. Whatever [decide] itself chains -- through
     * [persistBaseOrPoison] or [saveMetaToStore], both of which call [enqueueWrite] -- replaces
     * this job as the queue's new tail before this job's own body returns, so a drain that joins
     * this job and rechecks the map keeps going and joins that write too, with no gap where the
     * decision is "between" queue entries and invisible to a drain. [NonCancellable] for the same
     * reason [enqueueWrite]'s own job is: this can be sitting on `previous?.join()` behind an
     * arbitrarily slow earlier write when [close] cancels [scope], and letting that cancel
     * [decide] here would silently drop the post-sync persist decision instead of letting it run
     * to completion independently of the bounded drain -- the same contract [enqueueWrite]'s write
     * already has.
     */
    private fun enqueueDecision(key: String, decide: suspend () -> Unit): Job {
        val job = checkNotNull(
            persistQueues.compute(key) { _, previous ->
                scope.launch {
                    withContext(NonCancellable) {
                        previous?.join()
                        runCatching { decide() }.onFailure {
                            logError("PS", "persist decision for $key failed", it)
                        }
                    }
                }
            },
        )
        job.invokeOnCompletion { persistQueues.remove(key, job) }
        return job
    }

    /**
     * The post-sync persist decision, run after [Document.applyChangePack]/
     * [Document.acknowledgePushedChanges] (JS `client.ts`'s sync-site persist; the deferred
     * decision itself does NOT hold the document's mutex). [movedRoot] is true only when the
     * response's remote state (changes or a snapshot) was actually applied to the root this sync
     * -- a dropped push-only/sync-off pack never moves it, even though it carried changes or a
     * snapshot (#1401, `bed81143`). A moved root rewrites the base,
     * because the append log holds only LOCAL changes — writing meta alone
     * would advance the persisted `serverSeq` past a root the store never received. A poisoned
     * pure ack repairs the same way: the append's repair-on-next-edit path cannot cover a
     * client with nothing left to edit. A pure ack while the root holds remote changes the
     * stored base lacks (a pack held partway: the checkpoint follows root change by change, see
     * [Document.metaToBytesUnlessRootAheadOfBase]) repairs too. A healthy pure ack (including a
     * dropped pack's ack) writes meta only, leaving the snapshot and the log untouched.
     *
     * The pure-ack branch cannot decide from what [append] leaves synchronously behind: [append]
     * chains its write via [enqueueWrite] and returns before the write lands (JS persists
     * synchronously inside the event publish, so by the time its sync site runs every local
     * change is already in the log; Android's triggered append is asynchronous), so a write that
     * is about to fail -- and poison the key -- can still be in flight right after [append]
     * returns. Deciding anyway would read a healthy, un-poisoned state and queue the cheap
     * meta-only write over the hole that failure is about to leave (JS `decide` deferral,
     * `client.ts`: `queued.then(decide, decide)`).
     *
     * So the decision itself -- re-sampling [PersistState] and choosing the repair or meta-only
     * branch -- is deferred via [enqueueDecision] to run once the queue [append] just chained onto
     * has settled, INSTEAD OF being awaited here under [resource]'s mutex: this function used to
     * block on `persistQueues[key]?.join()`, bounded to 5s so an app-supplied store that never
     * completes a write could not wedge every sync of this document (and every other attachment
     * queued behind it in the same sync pass) forever. [enqueueDecision] needs no such bound --
     * nothing is waiting under a mutex for it any more, so it can simply wait for the queue to
     * settle for however long that takes; [drainPersist]/[drainAllPersists] still give a caller a
     * BOUNDED chance to observe it finishing, exactly as they already do for a slow store write.
     *
     * Deferred, the decision re-reads everything at the moment it actually runs rather than the
     * moment [persistAfterSync] returned: [document] may have been removed or detached by then
     * (checked first, mirroring JS `decide`'s own `doc.getStatus() === Removed` guard -- a
     * removal learned from this very sync, or a concurrent detach/remove, must not resurrect an
     * envelope or write stale meta over an entry a removal already cleared), and a LATER sync's
     * own deferred decision for the same key chains strictly after this one on the same queue (the
     * mechanism [enqueueDecision] documents), so it only ever re-samples a watermark this decision
     * already finished advancing -- never races it to write stale meta over a newer base.
     */
    private suspend fun persistAfterSync(
        attachment: Attachment<out Attachable>,
        movedRoot: Boolean,
    ) {
        val document = attachment.resource as? Document ?: return
        val key = storeKey(document.getKey())
        val state = persistStates[key] ?: return
        if (movedRoot || state.poisoned) {
            persistBaseOrPoison(key, document)
            return
        }
        append(attachment)
        enqueueDecision(key) {
            if (document.getStatus() == ResourceStatus.Removed) {
                return@enqueueDecision
            }
            val caughtUp = persistStates[key] ?: return@enqueueDecision
            val ackedPastLog = document.checkPoint.clientSeq > caughtUp.lastAppendedClientSeq
            if (caughtUp.poisoned || ackedPastLog) {
                persistBaseOrPoison(key, document)
                return@enqueueDecision
            }
            // A pack held partway leaves the checkpoint past changes the stored base never
            // received (the checkpoint follows root change by change). The flag read and the
            // meta serialization are ONE document operation: a held pack applied between two
            // separate reads could move the checkpoint ahead of the base unseen.
            val meta = document.metaToBytesUnlessRootAheadOfBase()
            if (meta == null) {
                persistBaseOrPoison(key, document)
            } else {
                saveMetaToStore(key, meta)
            }
        }
    }

    /**
     * Publishes a [Document.Event.LocalChangesDropped] for [changes] projected via
     * [Change.toDroppedChange], so an app can react to un-pushed local edits that were discarded
     * without reaching the server (JS `emitLocalChangesDropped`, `client.ts`).
     */
    private suspend fun emitLocalChangesDropped(
        document: Document,
        reason: Document.Event.Reason,
        changes: List<Change>,
    ) {
        document.publishEvent(
            Document.Event.LocalChangesDropped(reason, changes.map { it.toDroppedChange() }),
        )
    }

    private val streamTimeout = with(streamClient) {
        callTimeoutMillis.takeIf { it > 0 } ?: (connectTimeoutMillis + readTimeoutMillis)
    }.takeIf { it > 0 }?.milliseconds ?: 5.minutes

    // Test-only observability for the Watch heartbeat round trip (`c1a03877`/#1483,
    // `c69e6bda`/#1472): nothing in the public API surfaces the server's advertised
    // `WatchInitialization.heartbeat_interval_ms` or a raw `WatchHeartbeat` frame's arrival --
    // both are consumed purely to drive the idle-reconnect clock internally -- so an
    // instrumented test that needs to `Assume` on a real server's advertised interval, or
    // assert a heartbeat actually arrived, has no other seam. `isDocument` distinguishes the
    // document stream from the channel stream; both hooks are null (no-op, zero overhead) in
    // production.
    @VisibleForTesting
    internal var onWatchStreamInitAdvertisedHeartbeatIntervalMs: (
        (isDocument: Boolean, intervalMs: Long) -> Unit
    )? =
        null

    @VisibleForTesting
    internal var onWatchHeartbeatReceived: ((isDocument: Boolean) -> Unit)? = null

    // M6 (team-review, RTCOLLABPLATFORM-789): the idle-reconnect path's own failure
    // cause (`ErrWatchStreamIdle` once a positive heartbeat interval armed the clock,
    // a plain `TimeoutException` otherwise) is swallowed into a log call
    // (`sendWatchAttachmentResourceStreamException`) with nothing else test-observable
    // to distinguish the two -- same reasoning as the hooks above.
    @VisibleForTesting
    internal var onWatchStreamIdleCause: ((isDocument: Boolean, cause: Throwable) -> Unit)? = null

    @VisibleForTesting
    internal val conditions: MutableMap<ClientCondition, Boolean> = mutableMapOf(
        ClientCondition.SYNC_LOOP to false,
        ClientCondition.WATCH_LOOP to false,
    )

    var shouldRefreshToken: Boolean = false

    // Ports JS `0306c4b5`/#1513's token cache + backoff gate: owns the state the
    // `authInterceptor` below consults on every request. Declared BEFORE `service` so its
    // construction below can capture it.
    @VisibleForTesting
    internal val authTokenRefresher = AuthTokenRefresher()

    /**
     * Per-request marker for a LOOP call site (sync loop, Watch, a broadcast retry) -- see
     * [LOOP_RETRY_HEADER]. A no-op merge when [Options.fetchAuthToken] is unset: there is no
     * injector/backoff state for the marker to gate, and omitting it then also means a
     * client configured with neither an API key nor a token fetcher (so [authInterceptor]
     * is never wired at all) never puts an internal header on the wire.
     */
    private val loopRetryHeader: Map<String, List<String>>
        get() = if (options.fetchAuthToken != null) {
            mapOf(LOOP_RETRY_HEADER to listOf("1"))
        } else {
            emptyMap()
        }

    /** Bound on a keepalive deactivate's wait for its flushing detaches; tests shorten it. */
    @VisibleForTesting
    internal var keepaliveFlushTimeoutMs: Long = KEEPALIVE_FLUSH_TIMEOUT_MS

    @VisibleForTesting
    suspend fun authToken(shouldRefresh: Boolean): String? {
        return options.fetchAuthToken?.invoke(shouldRefresh)
    }

    @VisibleForTesting
    var service: YorkieServiceClientInterface = YorkieServiceClient(
        ProtocolClient(
            ConnectOkHttpClient(unaryClient, streamClient),
            ProtocolClientConfig(
                host = host,
                serializationStrategy = GoogleJavaLiteProtobufStrategy(),
                networkProtocol = NetworkProtocol.CONNECT,
                ioCoroutineContext = Dispatchers.IO,
                interceptors = buildList {
                    add { UserAgentInterceptor }
                    options.authInterceptor(
                        { shouldRefreshToken },
                        authTokenRefresher,
                        { shouldRefreshToken = false },
                    )?.let { interceptor ->
                        add { interceptor }
                    }
                },
                timeoutOracle = {
                    5.toDuration(DurationUnit.MINUTES)
                },
            ),
        ),
    )

    /**
     * Activates this [Client]. That is, it registers itself to the server
     * and receives a unique ID from the server. The given ID is used to
     * distinguish different clients.
     *
     * If the server refuses the auth token, [Options.fetchAuthToken] is asked for a new one and
     * the request is sent once more. A second refusal, or an error from
     * [Options.fetchAuthToken], is returned as the failure; see [isRetryableError].
     */
    public fun activateAsync(): Deferred<OperationResult> {
        return scope.async {
            if (isActive) {
                return@async SUCCESS
            }

            val request = ActivateClientRequest.newBuilder()
                .setClientKey(options.key)
                .putAllMetadata(options.metadata)
                .build()
            var handledFailure: Throwable? = null
            val activateResponse = retryAfterTokenRefresh(
                // There is no session to lose yet: nothing of it is set until ActivateClient
                // answers.
                ensureOwnsSession = {},
                onHandled = { handledFailure = it },
            ) { extraHeaders ->
                service.activateClient(
                    request = request,
                    headers = projectBasedRequestHeader + extraHeaders,
                )
            }.getOrElse {
                ensureActive()
                if (it !== handledFailure) {
                    handleConnectException(it) { exception ->
                        if (errorCodeOf(exception) == ErrUnauthenticated.codeString) {
                            shouldRefreshToken = true
                        }
                        deactivateInternal()
                    }
                }
                // activate is a one-shot call site -- a rejecting injector throws
                // from the interceptor, wrapped by connect-kotlin into
                // ConnectException(UNKNOWN, exception = AuthTokenInjectorException(...));
                // surface the injector's own error instead of that wrapper.
                return@async Result.failure(it.unwrapInjectorError())
            }
            // The stable actor is derived from the project and client key on the server;
            // a pre-0.7.20 server never sets actor_id, so the session client id is the
            // fallback (JS `client.ts`: `res.actorId || res.clientId`). A malformed
            // actor_id (e.g. a partial rollout / proxy bug) also falls back, logging a
            // warning rather than stamping local changes with an unusable actor.
            val sessionClientId = activateResponse.clientId
            val rawActor = activateResponse.actorId.ifEmpty { sessionClientId }
            val actor = if (isValidActorId(rawActor)) {
                rawActor
            } else {
                logDebug("AC", "invalid actor_id \"$rawActor\"; falling back to the session id")
                sessionClientId
            }
            _status.emit(Status.Activated(sessionClientId, actorId = actor))
            deactivating = false
            // JS case 12: a successful activation resets the backoff and makes any
            // still-in-flight refresh call from before this activation stale.
            authTokenRefresher.onActivated()
            runSyncLoop()
            SUCCESS
        }
    }

    /**
     * Checks whether [value] is a syntactically valid 24-hex-character [ActorID] (the shape
     * `toActorID()`/`toByteString()` decode). Used only to guard a server-supplied `actor_id`
     * before stamping it into document changes; not a full round-trip decode.
     */
    private fun isValidActorId(value: String) = ActorIdRegex.matches(value)

    /**
     * Classifies [e] as the store-path attach recovery trigger (spec 025 HIGH-1): the server
     * compacted/purged the document since the persisted envelope was written, so a re-anchor
     * (not a propagated failure) is the correct response.
     *
     * Matches on the [YorkieException.Code.ErrEpochMismatch] / [ErrInvalidServerSeq]
     * `ErrorInfo` metadata `code` when present (the mock, and any server that attaches one).
     * The live yorkie 0.7.20 server does NOT attach an `ErrorInfo` detail for
     * `ErrInvalidServerSeq` on this path — verified empirically this round (a real
     * compacted-resume attach failure's [ConnectException.details] and
     * `unpackedDetails(ErrorInfo::class)` are both empty; the wire response is an 81-byte
     * bare `{"code":"invalid_argument","message":"..."}` JSON body with no room for one) — so
     * this also falls back to the connect status code plus the server's fixed message text for
     * that case.
     */
    private fun isCompactionReanchorError(e: ConnectException): Boolean {
        val code = errorCodeOf(e)
        if (code == ErrEpochMismatch.codeString || code == ErrInvalidServerSeq.codeString) {
            return true
        }
        return e.code == Code.INVALID_ARGUMENT &&
            e.message.orEmpty().contains(
                "checkpoint serverseq exceeds server state",
                ignoreCase = true,
            )
    }

    /**
     * runSyncLoop() runs the sync loop. The sync loop pushes local changes to
     * the server and pulls remote changes from the server.
     */
    private fun runSyncLoop() {
        // Check-then-launch is race-free only because this is a non-suspending
        // fun and both callers (activateAsync, attachChannel) run on the
        // client's single-threaded dispatcher; keep it that way.
        if (syncLoopJob?.isActive == true) {
            return
        }
        conditions[ClientCondition.SYNC_LOOP] = true
        syncLoopJob = scope.launch(activationJob) {
            while (true) {
                // A channel-only client that has not activated yet keeps the
                // loop alive as long as it has an attachment: the first
                // RefreshChannel is what activates it.
                if ((!isActive && attachments.isEmpty()) || deactivating) {
                    conditions[ClientCondition.SYNC_LOOP] = false
                    return@launch
                }
                for ((_, attachment) in attachments) {
                    // Stop syncing if the client is being deactivated.
                    if (deactivating) {
                        break
                    }

                    // D3: skip an attachment `resyncAsync` is tearing down/re-anchoring
                    // -- checked before `needSync` so a resync in progress is never
                    // read as "needs sync" in the first place.
                    if (attachment.resyncing) {
                        continue
                    }

                    val heartbeatInterval = options.channelHeartbeatInterval.inWholeMilliseconds
                    val pollInterval = options.documentPollInterval.inWholeMilliseconds
                    if (!attachment.needSync(heartbeatInterval, pollInterval)) {
                        continue
                    }

                    // Reset changeEventReceived for Document resources -- saved first so a
                    // FAILED sync below can restore it (every failed sync, not only a 401:
                    // the event that just arrived must not be forgotten).
                    val previousChangeEventReceived = attachment.changeEventReceived
                    if (attachment.changeEventReceived != null) {
                        attachment.changeEventReceived = false
                    }

                    val (attachment, result) =
                        syncInternal(attachment, attachment.syncMode, inRetryLoop = true)
                    // Suppress sync errors from in-flight RPCs once deactivation started.
                    if (deactivating) {
                        conditions[ClientCondition.SYNC_LOOP] = false
                        return@launch
                    }
                    // The pull this sync owed a remote change never happened, so put the
                    // flag back -- but ONLY when it was true: JS restores
                    // `changeEventReceived` just the same way (`if (changeEventReceived)
                    // { attachment.changeEventReceived = true; }`, `client.ts`'s sync loop).
                    // Writing back a saved `false` would stomp a `true` the Watch stream
                    // set WHILE this RPC was in flight -- the exact race this must not
                    // lose.
                    if (result.isFailure && previousChangeEventReceived == true) {
                        attachment.changeEventReceived = true
                    }
                    val connectException = result.exceptionOrNull() as? ConnectException
                    val isRetryAble = handleConnectException(
                        connectException,
                    ) { exception ->
                        if (attachment.resource is Document) {
                            handleDocumentAuthenticationError(
                                exception = exception,
                                document = attachment.resource,
                                method = PushPull,
                            )
                        }
                    }
                    // A loop 401 HOLDS this attachment (Document or Channel) between
                    // RETRY_SYNC_LOOP_DELAY_MS and `AuthTokenRefresher.LoopRetryMaxWaitMs`
                    // instead of re-sending every `syncLoopDuration` tick with the same
                    // stale/absent token -- other attachments are untouched, they keep
                    // ticking normally (the hold lives on the Attachment, not the Client).
                    // The RETRY_SYNC_LOOP_DELAY_MS floor matters even when the refresher's
                    // own backoff (`retryAt`) is unset -- no `fetchAuthToken` configured at
                    // all -- or just reset by an injector success while the server keeps
                    // answering 401: `loopRetryDelayMs` floors on the base delay passed in,
                    // so a bare `0L` base collapsed the hold to zero in both cases and the
                    // loop re-sent on every `syncLoopDuration` tick.
                    if (connectException != null &&
                        errorCodeOf(connectException) == ErrUnauthenticated.codeString
                    ) {
                        attachment.holdSyncFor(
                            authTokenRefresher.loopRetryDelayMs(RETRY_SYNC_LOOP_DELAY_MS, true),
                        )
                    }
                    // D2: `handleConnectException` does not recognize ErrPermissionDenied
                    // (it is not retryable, but it also does not run the error callback
                    // above) -- publish AuthError(PushPull) here instead, once per
                    // denial EPISODE, and PARK the attachment (`Attachment.pushDenied`,
                    // read by `needSync` like the write-rejected mark below): the denied
                    // change stays queued, so without the park `needSync` would be true
                    // on every 50ms tick and the loop would re-send it -- about 20
                    // PushPull RPCs and auth-webhook calls per second per denied
                    // document, plus a `SyncFailed` each (review on RTCOLLABPLATFORM-789).
                    // JS stops its task queue here and `resync` restarts it; Android keeps
                    // the loop ticking for every OTHER attachment and takes this one back
                    // in the same two ways a write rejection has: an explicit
                    // `Client.syncAsync(document)` whose push-pull succeeds (the clear
                    // lives in `syncInternal`'s success path), or `Client.resyncAsync`,
                    // which replaces the Attachment outright.
                    if (attachment.resource is Document) {
                        val isPushDenied = connectException != null &&
                            errorCodeOf(connectException) ==
                            YorkieException.Code.ErrPermissionDenied.codeString
                        if (isPushDenied && !attachment.pushDenied) {
                            attachment.pushDenied = true
                            attachment.resource.publish(
                                AuthError(
                                    reason = connectException?.let(::errorMetadataOf)
                                        ?.get("reason") ?: "AuthError",
                                    method = PushPull,
                                ),
                            )
                        }

                        // #1462: a push answered with ErrDocumentSizeExceedsLimit or
                        // ErrChangeTooLarge will never succeed by resending the SAME
                        // changes -- park the attachment (`Attachment.needSync` then
                        // skips it every tick, before even resetting
                        // `changeEventReceived`) instead of hammering the server every
                        // `syncLoopDuration`. The mark is set here, where the (possibly
                        // retried) per-tick outcome is visible; the matching clear
                        // lives in `syncInternal`'s success path, next to
                        // `SyncStatusChanged.Synced`, so it also covers an explicit
                        // `Client.syncAsync(document)` resync that bypasses this loop
                        // entirely.
                        val writeRejectedCode = connectException?.let(::errorCodeOf)
                        if (writeRejectedCode == ErrDocumentSizeExceedsLimit.codeString ||
                            writeRejectedCode == ErrChangeTooLarge.codeString
                        ) {
                            attachment.markWriteRejected()
                        }
                    }
                    // A parked attachment's own failure does not flip this bookkeeping
                    // flag false on every tick -- it is already being skipped by
                    // `needSync`, not retried, so there is nothing for this flag to
                    // report about it (JS stops its queue; Android's loop keeps
                    // ticking for every OTHER attachment regardless either way --
                    // see this flag's own doc comment).
                    val isParkedDocument = attachment.resource is Document &&
                        (attachment.isWriteRejected() || attachment.pushDenied)
                    if (result.isFailure && !isRetryAble && !isParkedDocument) {
                        conditions[ClientCondition.SYNC_LOOP] = false
                    }
                }
                delay(options.syncLoopDuration.inWholeMilliseconds)
            }
        }
    }

    /**
     * Pushes local changes of the attached documents to the server and
     * receives changes of the remote replica from the server then apply them to local documents.
     *
     * A document parked by [Document.Event.WriteRejected] (an oversized change the server
     * will never accept) is NOT recovered by calling this: push and pull share one RPC, so
     * the parked document neither pushes nor pulls, and resending here just re-fails on
     * the same change and republishes [Document.Event.WriteRejected]. Recovery is
     * [resyncAsync] with `discardLocalChanges = true`, which discards the offending
     * change and re-anchors the document.
     */
    public fun syncAsync(resource: Attachable? = null): Deferred<OperationResult> {
        return scope.async {
            // Channels may sync pre-activation: the first RefreshChannel
            // activates the client lazily. Documents still require activate.
            checkYorkieError(
                isActive || resource is Channel,
                YorkieException(ErrClientNotActivated, "client is not active"),
            )

            shouldRefreshToken = options.fetchAuthToken != null

            var failure: Throwable? = null

            if (resource != null) {
                val key = resource.getKey()
                val attachment = attachments[key] ?: throw YorkieException(
                    ErrDocumentNotAttached,
                    "$key is not attached",
                )
                val syncResult =
                    syncInternal(attachment, SyncMode.Realtime, inRetryLoop = false)
                if (syncResult.result.isFailure) {
                    val exception = syncResult.result.exceptionOrNull()
                    if (exception != null) {
                        failure = exception
                    }
                }
            } else {
                attachments.forEach { (_, attachment) ->
                    if (attachment.syncMode != null && attachment.resource is Document) {
                        val syncResult =
                            syncInternal(attachment, attachment.syncMode, inRetryLoop = false)
                        if (syncResult.result.isFailure) {
                            val exception = syncResult.result.exceptionOrNull()
                            if (exception != null) {
                                failure = exception
                            }
                        }
                    }
                }
            }
            // syncAsync is a one-shot call site -- surface the injector's own error
            // (JS case 10), not connect-kotlin's ConnectException(UNKNOWN) wrapper.
            failure?.let { Result.failure(it.unwrapInjectorError()) } ?: SUCCESS
        }
    }

    /**
     * Runs [send] and, when [Options.fetchAuthToken] is set and the answer is
     * [ErrUnauthenticated], resends it exactly once under a refreshed token. Ports JS
     * `retryAfterTokenRefresh` (`b3d45dc2b`, #1565; `activate` since #1595), used by
     * [activateAsync] and `attachDocument` only.
     *
     * Android's interceptor asks the injector on every request, so the "refresh" JS does by
     * calling `refreshAuthToken` is, here, the resend carrying [FORCE_REFRESH_HEADER] (passed to
     * [send] as `extraHeaders`): the interceptor then calls `fetchAuthToken(true)` for that
     * request alone. The flag rides on the request, not on [shouldRefreshToken], which a
     * concurrent request or another attach could consume or reset first. [ensureOwnsSession]
     * runs before the refresh, so a session that went away asks for no token and sends nothing;
     * its throw abandons the call.
     *
     * An injector rejection on the resend (surfaced by the interceptor as a
     * [AuthTokenInjectorException] under a [ConnectException]) and a second
     * [ErrUnauthenticated] are reported through [onHandled] and returned as the failure, so
     * the caller does not run them through [handleConnectException] -- which would deactivate
     * the client on the 401, or treat the rejection as a transport blip -- and the injector is
     * asked to refresh once per call. Both leave [shouldRefreshToken] set, so the next request
     * the app makes asks for a fresh token again. Any other resend failure is returned
     * unmarked.
     */
    private suspend fun <T> retryAfterTokenRefresh(
        ensureOwnsSession: () -> Unit,
        onHandled: (Throwable) -> Unit,
        send: suspend (extraHeaders: Map<String, List<String>>) -> ResponseMessage<T>,
    ): ResponseMessage<T> {
        val first = send(emptyMap())
        val failure = (first as? ResponseMessage.Failure)?.cause
        if (options.fetchAuthToken == null ||
            failure !is ConnectException ||
            errorCodeOf(failure) != ErrUnauthenticated.codeString
        ) {
            return first
        }

        ensureOwnsSession()
        val second = send(mapOf(FORCE_REFRESH_HEADER to listOf("1")))
        val secondFailure = (second as? ResponseMessage.Failure)?.cause
        if (secondFailure != null &&
            (
                secondFailure.unwrapInjectorError() !== secondFailure ||
                    (
                        secondFailure is ConnectException &&
                            errorCodeOf(secondFailure) == ErrUnauthenticated.codeString
                        )
                )
        ) {
            shouldRefreshToken = true
            onHandled(secondFailure)
        }
        return second
    }

    /**
     * Sends the pack [document] currently holds via [send]; on
     * `ErrPresenceBaseUnavailable` ONLY -- the server held no base to fold a presence
     * patch into and stored nothing from the pack -- rewrites the earliest pending patch
     * into a full put and rebuilds the pack
     * ([Document.restorePresencePatchesAndRebuildPack], one non-suspending [dispatcher]
     * hop), then resends exactly once more. Any other failure is returned unchanged, with
     * exactly one RPC call, for the caller's existing `getOrThrow`/`getOrElse` to handle
     * (sits ahead of `handleConnectException`/`deactivateInternal` at all four push sites
     * -- sync, attach, detach, remove -- D4, spec 040). Ported from JS `b50f8900` #1477
     * `Client.pushWithPresenceBase`. [ownsSession] (see [captureSession]) stops the resend
     * for a session torn down mid-request (JS `87a3802f9`, #1522).
     */
    private suspend fun <T> sendWithPresenceBaseRetry(
        document: Document,
        forceRemove: Boolean = false,
        ownsSession: () -> Boolean = { true },
        send: suspend (PBChangePack) -> ResponseMessage<T>,
    ): ResponseMessage<T> {
        val mintGenerationAtEntry = document.currentMintGeneration()
        val response = send(document.createChangePack(forceRemove).toPBChangePack())
        val failureCause = (response as? ResponseMessage.Failure)?.cause
        if (failureCause !is ConnectException ||
            errorCodeOf(failureCause) != ErrPresenceBaseUnavailable.codeString
        ) {
            return response
        }
        // No resend for a session torn down while the first request was in flight: the
        // rebuilt pack would be sent under a client id the server no longer knows.
        if (!ownsSession()) {
            return response
        }
        return send(
            document.restorePresencePatchesAndRebuildPack(forceRemove, mintGenerationAtEntry)
                .toPBChangePack(),
        )
    }

    private suspend fun syncInternal(
        attachment: Attachment<out Attachable>,
        syncMode: SyncMode?,
        inRetryLoop: Boolean,
    ): SyncResult {
        val resource = attachment.resource
        // Captured where the request's client id is read, so a late failure is judged
        // against the session the request belonged to.
        val ownsSession = captureSession()
        return SyncResult(
            attachment,
            runCatching {
                if (resource is Document) {
                    resource.mutex.withLock {
                        val documentKey = resource.getKey()

                        // Stale-attachment guard (D3): `resyncAsync` replaces this
                        // key's `Attachment` object outright (detach then re-attach)
                        // rather than clearing a flag on the old one, and its own
                        // wait-out step (S1) only HOLDS this same mutex briefly before
                        // releasing it -- a sync that was already queued behind that
                        // hold can resume here holding a now-superseded `attachment`.
                        // Mirrors the channel branch's existing guard below.
                        if (attachments[documentKey] !== attachment) {
                            return@runCatching
                        }
                        // Resync-in-progress guard: S1 of `resyncAsync` sets this flag and
                        // then only waits out the sync holding this mutex; from there until
                        // S4 swaps the Attachment the identity check above still passes, so
                        // an explicit `syncAsync(document)` (the sync loop already skips a
                        // resyncing attachment) could push the very queue S3 is about to
                        // discard -- and `LocalChangesDropped` would then report changes the
                        // server stored (review on RTCOLLABPLATFORM-789). Refuse instead;
                        // JS serializes the two through `enqueueTask`.
                        checkYorkieError(
                            !attachment.resyncing,
                            YorkieException(
                                ErrRefused,
                                "document($documentKey) is resyncing; retry after it finishes",
                            ),
                        )

                        // Reset the poll timer up front so a Polling document
                        // syncs once per interval, not on every sync-loop tick.
                        // Done before the RPC so a failed push-pull does not
                        // retry every 50ms and drain battery / hammer the
                        // server during outages. #1243.
                        // Also reset for Realtime: gives the watch-silence pull
                        // fallback's own throttle a moving baseline (#351 phase
                        // 1) — otherwise lastHeartbeatTime stays 0 for realtime
                        // documents and the throttle is inert, i.e. a fallback
                        // pull storm every sync-loop tick once engaged. Harmless
                        // no-op for realtime documents with fallback disabled
                        // (their throttle clause never engages regardless).
                        if (attachment.syncMode == SyncMode.Polling ||
                            attachment.syncMode == SyncMode.Realtime
                        ) {
                            attachment.updateHeartbeatTime()
                        }

                        // Captured from the mode the REQUEST was sent in -- not the
                        // attachment's CURRENT mode, read again below after the RPC
                        // returns. The mode can change while the request is in
                        // flight (changeSyncMode), and it is the mode the request
                        // was sent in that decided whether anything was pulled.
                        val requestPushOnly = syncMode == SyncMode.RealtimePushOnly
                        val response = sendWithPresenceBaseRetry(
                            resource,
                            ownsSession = ownsSession,
                        ) { pack ->
                            service.pushPullChanges(
                                pushPullChangesRequest {
                                    clientId = requireClientId()
                                    changePack = pack
                                    documentId = attachment.resourceId
                                    pushOnly = requestPushOnly
                                    disableGc = attachment.disableGC
                                },
                                // Marks this a LOOP request when called from the sync loop,
                                // so the interceptor reuses the cached token instead of
                                // calling the injector during a backoff window.
                                documentKey.attachmentBasedRequestHeader.let {
                                    if (inRetryLoop) it + loopRetryHeader else it
                                },
                            )
                        }.getOrThrow()
                        // The document may have been torn down (deactivate) or detached while
                        // this request was in flight. Never apply its pack to an attachment
                        // this sync did not start from. Ports the `ownsAttachment` guard of
                        // JS `87a3802f9` (#1522).
                        if (!ownsSession() || attachments[documentKey] !== attachment) {
                            return@runCatching
                        }
                        val responsePack = response.changePack.toChangePack()
                        // NOTE(7hong13, chacha912, hackerwins): If syncLoop already executed with
                        // PushPull, drop the response's remote state (changes OR a snapshot) when
                        // the syncMode is PushOnly/SyncOff -- but the pushed changes still need
                        // their ack (and the pack's epoch/removal flag), or they are re-pushed and
                        // double-counted by the server's next snapshot. Ports JS SDK `client.ts`
                        // `dropsRemoteState` (`bed81143`, #1401): the OLD guard tested only
                        // `hasChanges`, so a snapshot-only pack (the server's answer once another
                        // client pushed the document past the snapshot threshold) still replaced
                        // the root here. The tail below (heartbeat, Synced, the removal check)
                        // always runs now -- unlike the old `return@runCatching`, which also
                        // skipped the ack for a dropped CHANGES pack.
                        //
                        // The reply's CONTENT does not enter the decision either (JS SDK
                        // `client.ts` `b34118b4`, yorkie-js-sdk#1393): a push-only reply with
                        // neither changes nor a snapshot still carries the minimum version
                        // vector, and applying it would run `garbageCollect` with that vector --
                        // purging tombstones that this document's own unpulled remote changes are
                        // anchored on. Those changes are delivered on the first full pull after
                        // the pause resumes and are applied before THAT pull's vector collects
                        // anything; collecting here instead leaves the document unable to apply
                        // them ("cannot find node of CrdtTreePos"), stuck on a pack the server
                        // redelivers forever. So while a request was sent PushOnly, or the
                        // attachment is CURRENTLY PushOnly/SyncOff, nothing of the reply but the
                        // push ack is taken, regardless of what the reply carries.
                        //
                        // This is also where a pull already in flight when the caller
                        // switches to PushOnly/SyncOff gets dropped (JS SDK
                        // `f9d7b298`/#1453): `currentSyncMode` is re-read HERE, after the
                        // RPC await, not captured before it -- so a `changeSyncMode` call
                        // racing this very await is already visible by the time this line
                        // runs, structurally closing JS's window (there, `changeSyncMode`
                        // waits behind the sync on a task queue, so an in-flight pull's
                        // guard could still see the OLD mode when the queue had not yet run
                        // the switch; JS counts that with `Attachment.pendingPullPauses`).
                        // Android's `changeSyncMode` is synchronous -- it writes
                        // `attachment.syncMode` directly, no queue to wait behind -- so the
                        // counter is deliberately NOT ported here; porting it would only
                        // re-introduce a drop this guard does not need. The one window that
                        // does remain is narrower and un-closed by either SDK: once
                        // `dropsRemoteState` is false, `resource.applyChangePack`
                        // (`Document.kt`) itself hops to the document's own dispatcher to
                        // apply the pack, so a `changeSyncMode(PushOnly)` landing in that
                        // short gap -- between this read and the apply actually running on
                        // the document dispatcher -- is not honoured for that one pack. See
                        // generator/024-style overlapping-invocation tests for the pattern;
                        // closing this would mean serializing `changeSyncMode` behind the
                        // sync the way JS's task queue does, trading a narrower window for a
                        // real one.
                        val currentSyncMode = attachments[documentKey]?.syncMode
                        val hasRemoteState =
                            responsePack.hasChanges || responsePack.hasSnapshot
                        val dropsRemoteState = requestPushOnly ||
                            currentSyncMode == SyncMode.RealtimePushOnly ||
                            currentSyncMode == SyncMode.RealtimeSyncOff
                        if (dropsRemoteState) {
                            resource.acknowledgePushedChanges(responsePack)
                        } else {
                            resource.applyChangePack(responsePack)
                        }
                        val movedRoot = !dropsRemoteState && hasRemoteState
                        // An ack-only push advances the checkpoint and drops the
                        // pushed changes from localChanges without recording a new
                        // local change, so the Document.onLocalChange hook alone
                        // would leave a stale envelope in the store. Gated on
                        // persistsToStore like the other site.
                        // persistAfterSync branches on movedRoot -- whether the
                        // document's root actually moved this sync (a dropped pack's
                        // ack, like a healthy pure ack, never moves it).
                        if (attachment.persistsToStore) {
                            persistAfterSync(attachment, movedRoot)
                        }
                        // A successful push-pull is the way back in from a #1462 park
                        // (or an explicit `Client.syncAsync(document)`, which also
                        // reaches here): clear it BEFORE publishing Synced so a
                        // listener reacting to Synced never observes a still-parked
                        // attachment.
                        attachment.clearWriteRejected()
                        attachment.clearPushRefused()
                        attachment.pushDenied = false
                        attachment.resource.publish(
                            event = SyncStatusChanged.Synced,
                        )

                        // Reset the poll timer so a Polling document syncs once
                        // per interval, not on every sync-loop tick. #1243.
                        // Also reset for Realtime — see the matching comment above
                        // this method's first updateHeartbeatTime() call (#351
                        // phase 1 throttle baseline).
                        if (attachment.syncMode == SyncMode.Polling ||
                            attachment.syncMode == SyncMode.Realtime
                        ) {
                            attachment.updateHeartbeatTime()
                        }

                        // NOTE(chacha912): If a document has been removed, watchStream should
                        // be disconnected to not receive an event for that document.
                        if (resource.getStatus() == ResourceStatus.Removed) {
                            detachInternal(documentKey)
                            // The removed document carries a serverSeq for a row that no
                            // longer exists server-side;
                            // leaving the entry would present a resume the server refuses.
                            removeFromStore(documentKey)
                        }
                    }
                } else if (resource is Channel) {
                    resource.mutex.withLock {
                        // Stale-attachment guard: detachInternal removes the per-key
                        // mutex, so a loop iteration that already selected this
                        // attachment could mint a fresh mutex and run against a
                        // detached channel.
                        if (attachment.cancelled || attachment.detaching ||
                            attachments[resource.getKey()] !== attachment
                        ) {
                            return@runCatching
                        }
                        val isFirstCall = resource.getSessionId().isNullOrEmpty()
                        val request = refreshChannelRequest {
                            clientId = if (isActive) requireClientId() else ""
                            channelKey = resource.getKey()
                            resource.getSessionId()?.let {
                                sessionId = it
                            }
                            if (isFirstCall) {
                                // The first call activates lazily: it carries the
                                // client identity and receives the assigned ids.
                                clientKey = options.key
                                metadata.putAll(options.metadata)
                            }
                        }
                        val response = service.refreshChannel(
                            request,
                            resource.getKey().attachmentBasedRequestHeader.let {
                                if (inRetryLoop) it + loopRetryHeader else it
                            },
                        ).getOrElse {
                            if (!isFirstCall && it is ConnectException &&
                                errorCodeOf(it) == ErrSessionNotFound.codeString
                            ) {
                                // An expired old session must not clear the session of an
                                // attachment that has since been torn down or replaced.
                                if (attachment.detaching ||
                                    attachments[resource.getKey()] !== attachment ||
                                    !ownsSession()
                                ) {
                                    return@runCatching
                                }
                                // Session reclaimed (TTL). Clear ids so the next
                                // heartbeat tick re-enters the first-call path and
                                // re-attaches transparently. Not applied on first
                                // calls: recovery there would clear already-empty
                                // ids and hot-retry on every loop tick.
                                resource.setSessionId(null)
                                attachment.resourceId = ""
                                attachment.updateHeartbeatTime()
                                return@runCatching
                            }
                            throw it
                        }
                        // Drop a stale response if the channel was detached while
                        // the RPC was in flight; applying it would resurrect the
                        // session the user just detached.
                        if (attachment.detaching ||
                            attachments[resource.getKey()] !== attachment ||
                            !ownsSession()
                        ) {
                            return@runCatching
                        }
                        if (response.clientId.isNotEmpty() && !isActive) {
                            // RefreshChannel carries no stable actor (channels are
                            // session-scoped, [C-1]); fall back to the session id,
                            // matching JS `client.ts` RefreshChannel lazy activation.
                            _status.emit(
                                Status.Activated(response.clientId, actorId = response.clientId),
                            )
                        }
                        if (isActive) {
                            // [C-1]: channels keep the session id as their actor
                            // (JS `refreshChannel` stamps `this.id`, never the
                            // stable actor) — do not change to requireActorId().
                            resource.setActor(requireClientId())
                        }
                        if (response.sessionId.isNotEmpty()) {
                            resource.setSessionId(response.sessionId)
                            attachment.resourceId = response.sessionId
                            // Attached only once a real server session exists.
                            resource.applyStatus(ResourceStatus.Attached)
                        }
                        // Publish on value change, not on seq freshness like the watch
                        // path: refresh pins seq=0 which is always accepted, so the
                        // freshness check alone would fire on every refresh tick. #1247.
                        val previousSessionCount = resource.getSessionCount()
                        if (resource.updateSessionCount(response.sessionCount, 0L) &&
                            resource.getSessionCount() != previousSessionCount
                        ) {
                            resource.publish(
                                ChannelEvent.Changed(
                                    sessionCount = resource.getSessionCount(),
                                ),
                            )
                        }
                        attachment.updateHeartbeatTime()
                        // Realtime watch stream is deferred to here: the Watch RPC
                        // needs the client id, which the first refresh populates.
                        if (isFirstCall && attachment.syncMode == SyncMode.Realtime &&
                            attachment.watchJobHolder == null
                        ) {
                            runWatchLoop(resource.getKey())
                        }
                    }
                }
            }.let { result ->
                if (result.isSuccess) {
                    return@let result
                }
                coroutineContext.ensureActive()
                // A teardown removed this document's attachment while the request was in
                // flight (and the key may belong to a re-attach by now): the failure is not
                // the live attachment's. Publish nothing -- an old EpochMismatch would tell
                // the app to re-attach a healthy document -- and resolve as a success, as JS
                // (`if (!ownsAttachment()) return doc`, #1522) and iOS do.
                if (resource is Document &&
                    (!ownsSession() || attachments[resource.getKey()] !== attachment)
                ) {
                    return@let SUCCESS
                }
                result
            }.onFailure {
                // Suppressed during detach/deactivate teardown so callers do not
                // see a spurious error flash on the way out.
                if (resource is Channel && !attachment.detaching &&
                    attachments[resource.getKey()] === attachment
                ) {
                    resource.publish(ChannelEvent.SyncError(cause = it))
                }

                if (resource is Document) {
                    // Recorded BEFORE any event so a subscriber that deactivates from
                    // SyncFailed already sees the refusal; on every push path, unlike the
                    // loop-only park (JS `markPushRefused`, #1572).
                    if (it is ConnectException) {
                        val refusedCode = errorCodeOf(it)
                        if (refusedCode == ErrDocumentSizeExceedsLimit.codeString ||
                            refusedCode == ErrChangeTooLarge.codeString
                        ) {
                            attachment.markPushRefused()
                        }
                    }
                    resource.publish(
                        event = SyncStatusChanged.SyncFailed(
                            cause = it,
                        ),
                    )

                    // NOTE: If the server returns ErrEpochMismatch, the document was
                    // compacted and this client must detach and reattach to recover.
                    if (it is ConnectException &&
                        errorCodeOf(it) == ErrEpochMismatch.codeString
                    ) {
                        resource.publish(
                            event = EpochMismatch(
                                method = EpochMismatch.EpochMismatchMethod.PushPull,
                            ),
                        )
                    }

                    // A push the server will never reconsider for the SAME changes --
                    // published next to SyncFailed above, not instead of it, so an app
                    // can distinguish "this push failed" from "this push failed AND
                    // will keep failing until something changes". Parking the
                    // attachment itself happens in `runSyncLoop`, which is the only
                    // caller that also sees the (possibly retried) outcome across
                    // sync-loop ticks. Ported from yorkie-js-sdk `write-rejected`
                    // (`29a81fe0`, #1462).
                    if (it is ConnectException) {
                        val writeRejectedCode = errorCodeOf(it).let { code ->
                            when (code) {
                                ErrDocumentSizeExceedsLimit.codeString ->
                                    ErrDocumentSizeExceedsLimit
                                ErrChangeTooLarge.codeString -> ErrChangeTooLarge
                                else -> null
                            }
                        }
                        if (writeRejectedCode != null) {
                            resource.publish(
                                event = WriteRejected(
                                    code = writeRejectedCode,
                                    reason = it.message ?: it.toString(),
                                    method = PushPull,
                                ),
                            )
                        }
                    }
                }

                (it as? ConnectException)?.let { exception ->
                    handleConnectException(exception) { it ->
                        // This `onFailure` is reached from both the sync LOOP and a
                        // one-shot `syncAsync`. `handleConnectException` only runs this
                        // callback for ErrUnauthenticated, ErrClientNotActivated, and
                        // ErrClientNotFound (ConnectRpcErrorUtil.kt), so the `when` below
                        // covers exactly those three.
                        if (errorCodeOf(it) == ErrUnauthenticated.codeString) {
                            shouldRefreshToken = true
                            // JS never deactivates from the loop on a 401 (the loop holds
                            // the attachment instead, see `runSyncLoop`'s `holdSyncFor`
                            // above it), so only a ONE-SHOT 401 still tears the client
                            // down here.
                            if (!inRetryLoop) {
                                deactivateInternalIfOwned(ownsSession)
                            }
                        } else {
                            // ErrClientNotActivated/ErrClientNotFound: JS's
                            // `handleConnectError` deactivates unconditionally for these,
                            // loop or one-shot alike (`client.ts`'s own
                            // `handleConnectError` never reads `inRetryLoop` for this
                            // branch) -- a server-evicted client must not stay Activated
                            // and keep re-failing every loop tick. Only for the session the
                            // failed request belonged to: a late error must not tear down a
                            // session that replaced it.
                            deactivateInternalIfOwned(ownsSession)
                        }
                    }
                }
            },
        )
    }

    /**
     * Runs the watch loop for the given resource. The watch loop
     * listens to events from the server via the unified Watch RPC.
     */
    private fun runWatchLoop(key: String) {
        scope.launch(activationJob) {
            // Detached while this launch was pending; throwing here would
            // crash the process from an unhandled coroutine exception.
            val attachment = attachments[key] ?: run {
                logDebug("WD", "watch loop skipped, $key is not attached")
                return@launch
            }

            conditions[ClientCondition.WATCH_LOOP] = true

            attachment.watchJobHolder = WatchJobHolder(
                attachment.resource.getKey(),
                when (attachment.resource) {
                    is Document -> createDocumentWatchJob(attachment)
                    is Channel -> createChannelWatchJob(attachment)
                    else -> throw IllegalArgumentException("unknown attachment resource type")
                },
            )
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun createDocumentWatchJob(attachment: Attachment<out Attachable>): Job {
        val document = attachment.resource as Document
        val documentKey = document.getKey()
        var latestStream: ServerOnlyStreamInterface<*, *>? = null
        return scope.launch(activationJob) {
            var shouldContinue = true
            while (shouldContinue) {
                ensureActive()
                latestStream.safeClose()

                val stream = withTimeoutOrNull(streamTimeout) {
                    // Watch is always a LOOP call site (#1513) -- a connect error here
                    // must swallow and reconnect, never throw a raw injector error.
                    service.watch(
                        documentKey.attachmentBasedRequestHeader + loopRetryHeader,
                    ).also {
                        latestStream = it
                    }
                } ?: continue

                // D5 (#1472): re-armed to `streamTimeout` for every fresh connection, then
                // narrowed once the init frame advertises a positive heartbeat interval
                // (`idleArmed`); an older server, or one that advertises none, leaves this
                // at `streamTimeout` and the failure below stays a plain `TimeoutException`
                // -- today's behaviour, unchanged.
                var receiveTimeout = streamTimeout
                var idleArmed = false
                val streamJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    val responseChannel = stream.responseChannel()
                    while (!stream.isReceiveClosed() &&
                        !responseChannel.isClosedForReceive && shouldContinue
                    ) {
                        // D5: ONLY the receive itself sits inside the timeout -- handling a
                        // response can suspend (`Document.publishEvent` is an unbuffered-flow
                        // emit a stalled collector can park on indefinitely), and that
                        // suspension must never be misread as the STREAM going silent.
                        // Statement-level parity with JS is not enough here: JS has no such
                        // suspend point (js-sync-block-becomes-suspend-window).
                        val receiveResult = withTimeoutOrNull(receiveTimeout) {
                            responseChannel.receiveCatching()
                        }
                        if (receiveResult == null) {
                            val idleCause = if (idleArmed) {
                                YorkieException(
                                    ErrWatchStreamIdle,
                                    "watch stream idle past " +
                                        "${receiveTimeout.inWholeMilliseconds}ms",
                                )
                            } else {
                                TimeoutException("channel timed out")
                            }
                            onWatchStreamIdleCause?.invoke(true, idleCause)
                            handleWatchDocumentStreamFailure(
                                document = document,
                                stream = stream,
                                cause = idleCause,
                                cancelled = attachment.cancelled,
                            )
                            shouldContinue = true
                            continue
                        }
                        receiveResult.onFailure {
                            if (receiveResult.isClosed) {
                                stream.safeClose()
                                return@onFailure
                            }
                            shouldContinue = handleWatchDocumentStreamFailure(
                                document = document,
                                stream = stream,
                                cause = it,
                                cancelled = attachment.cancelled,
                            )
                        }.onClosed {
                            handleWatchDocumentStreamFailure(
                                document = document,
                                stream = stream,
                                cause = it
                                    ?: ClosedReceiveChannelException("Channel was closed"),
                                cancelled = attachment.cancelled,
                            )
                        }
                        val response = receiveResult.getOrNull() ?: continue
                        // Every frame of any kind proves the watch stream is alive — resets
                        // this attachment's silence clock, disengaging pull fallback if it
                        // had engaged (#351 phase 1). Done BEFORE the handler below (which
                        // can suspend) so the clock reflects this frame's arrival, not
                        // whenever the handler eventually finished with it.
                        attachment.markWatchResponseReceived()
                        if (response.hasHeartbeat()) {
                            // No payload: the silence clock reset above is this frame's
                            // entire purpose (#1472).
                            onWatchHeartbeatReceived?.invoke(true)
                            shouldContinue = true
                            continue
                        }
                        if (response.hasInitialization()) {
                            val heartbeatIntervalMs = response.initialization.heartbeatIntervalMs
                            onWatchStreamInitAdvertisedHeartbeatIntervalMs?.invoke(
                                true,
                                heartbeatIntervalMs,
                            )
                            if (heartbeatIntervalMs > 0) {
                                receiveTimeout = watchIdleTimeoutMs(heartbeatIntervalMs)
                                    .milliseconds
                                idleArmed = true
                            } else {
                                receiveTimeout = streamTimeout
                                idleArmed = false
                            }
                        }
                        // Outside the receive timeout (D5): a slow handler suspension is
                        // never attributed to the stream's own silence clock.
                        handleWatchDocumentResponse(documentKey = documentKey, response = response)
                        shouldContinue = true
                    }
                }
                stream.sendAndClose(
                    watchRequest {
                        clientId = requireClientId()
                        resources += resourceDescriptor {
                            this.document = documentDescriptor {
                                documentId = attachment.resourceId
                            }
                        }
                        // Declares the stable actor so the server keys watch peer
                        // ids and watched/unwatched events by the same actor
                        // stamped into presence changes ([C-1]: the document
                        // watch only — the channel watch below carries no
                        // stable actor, JS `client.ts` createChannelWatchStream).
                        actorId = requireActorId()
                        // Asks the server for a heartbeat on this stream so the idle
                        // watchdog above can arm (`c1a03877`/#1483); the server's settled
                        // value, not this request, is what `receiveTimeout` is keyed to.
                        heartbeatIntervalMs = toHeartbeatIntervalMs(options.watchHeartbeatInterval)
                    },
                )

                document.publish(StreamConnectionChanged.Connected)

                if (attachment.changeEventReceived != null) {
                    attachment.changeEventReceived = true
                }
                // Stream (re)connection is itself a liveness/revival signal — resets the
                // silence clock the same as any received frame would (#351 phase 1).
                attachment.markWatchResponseReceived()

                streamJob.join()
            }
        }.also {
            it.invokeOnCompletion {
                scope.launch {
                    onWatchDocumentStreamCanceled(document)
                    latestStream.safeClose()
                }
            }
        }
    }

    private suspend fun handleWatchDocumentResponse(documentKey: String, response: WatchResponse) {
        if (response.hasInitialization()) {
            val document = attachments[documentKey]?.resource as? Document ?: return
            for (ri in response.initialization.resourceInitsList) {
                if (!ri.hasDocumentInit()) continue
                val clientIDs = ri.documentInit.clientIdsList
                document.publishEvent(
                    Initialized(
                        document.allPresences.value.filterKeys { it in clientIDs }.asPresences(),
                    ),
                )
                document.setOnlineClients(clientIDs.toSet())
                // NOTE: presences are intentionally NOT pruned for clients absent
                // from clientIDs. document.presences already filters by online
                // clients (Document.kt), so a stale entry here is never exposed.
                // Keeping it lets a later DOCUMENT_WATCHED for the same client
                // find its presence still in allPresences and publish a Watched
                // event; pruning it here left that client permanently invisible
                // once its watch stream and this client's watch stream blipped
                // at the same time. Server-side clear on deactivation
                // (yorkie#2291) covers peers that never return. Ported from JS
                // `c41ab014` #1186 `applyWatchInit`.
            }
            return
        }

        if (!response.hasEvent()) return
        val watchEvent = response.event
        if (!watchEvent.hasDocEvent()) return

        val docWatchEvent = watchEvent.docEvent
        val eventType = checkNotNull(docWatchEvent.event.type)
        val attachment = attachments[documentKey] ?: return
        val document = attachment.resource as? Document ?: return
        val publisher = docWatchEvent.event.publisher

        when (eventType) {
            DocEventType.DOC_EVENT_TYPE_DOCUMENT_WATCHED -> {
                if (document.getOnlineClients()
                        .contains(publisher) && document.presences.value.contains(publisher)
                ) {
                    return
                }
                val presence = document.allPresences.value[publisher]
                if (presence != null) {
                    document.publishEvent(Others.Watched(PresenceInfo(publisher, presence)))
                }
                document.addOnlineClient(publisher)
            }

            DocEventType.DOC_EVENT_TYPE_DOCUMENT_UNWATCHED -> {
                val presence = document.presences.value[publisher] ?: return
                document.publishEvent(Others.Unwatched(PresenceInfo(publisher, presence)))
                // NOTE: only the online set is touched here; the presence itself
                // is kept, for the same reason the watch-init handler above keeps
                // it. Clearing it would make a later DOCUMENT_WATCHED for this
                // publisher find no presence in allPresences and publish no
                // Watched event, leaving a reconnected peer invisible. The
                // Unwatched event above still fires off presences.value, which is
                // read before removeOnlineClient takes this publisher offline.
                // Ported from JS `97f0aa01` #1501.
                document.removeOnlineClient(publisher)
            }

            DocEventType.DOC_EVENT_TYPE_DOCUMENT_CHANGED -> {
                if (attachment.changeEventReceived != null) {
                    attachment.changeEventReceived = true
                }
            }

            DocEventType.DOC_EVENT_TYPE_DOCUMENT_BROADCAST -> {
                val topic = docWatchEvent.event.body.topic
                val payload = docWatchEvent.event.body.payload.toStringUtf8()
                document.publishEvent(
                    Document.Event.Broadcast(
                        actorID = publisher,
                        topic = topic,
                        payload = payload,
                    ),
                )
            }

            DocEventType.UNRECOGNIZED -> {
                // nothing to do
            }
        }
    }

    /**
     * Handles a failure on the document watch stream.
     * Returns true if the stream should be reconnected, false otherwise.
     */
    private suspend fun handleWatchDocumentStreamFailure(
        document: Document,
        stream: ServerOnlyStreamInterface<*, *>,
        cause: Throwable?,
        cancelled: Boolean,
    ): Boolean {
        onWatchDocumentStreamCanceled(document)
        stream.safeClose()

        cause?.let {
            sendWatchAttachmentResourceStreamException(tag = "Client.Watch", t = it)
        }

        // An idle stream (#1472) is a transport this client gave up on, not an answer the
        // server sent: keep the loop flag as it is and reconnect after the ordinary
        // reconnectStreamDelay, as JS does. Before this the idle cause fell through to the
        // non-retryable branch below, which flipped WATCH_LOOP false and reconnected with no
        // delay -- tolerable every 5 minutes, not every 60 seconds (review on
        // RTCOLLABPLATFORM-789).
        if (isWatchStreamIdle(cause) && !cancelled) {
            coroutineContext.ensureActive()
            delay(options.reconnectStreamDelay.inWholeMilliseconds)
            return true
        }

        // Watch is always a loop call site (#1513) -- a 401 here must keep reconnecting
        // (with the shared backoff's floor), not stop the watch loop the way a genuine
        // non-retryable error does. `handleDocumentAuthenticationError`'s own return value
        // stays false for ErrUnauthenticated (shared with the one-shot sites' non-retry
        // contract, `handleConnectException` never flips that), so the reconnect decision
        // is widened here with its own direct 401 check instead.
        val is401 = (cause as? ConnectException)?.let {
            errorCodeOf(it) == ErrUnauthenticated.codeString
        } == true
        val handledAsAuthError = handleDocumentAuthenticationError(
            exception = cause,
            document = document,
            method = AuthError.AuthErrorMethod.Watch,
        )

        if ((handledAsAuthError || is401) && !cancelled) {
            coroutineContext.ensureActive()
            delay(
                authTokenRefresher.loopRetryDelayMs(
                    options.reconnectStreamDelay.inWholeMilliseconds,
                    is401,
                ),
            )
            return true
        } else {
            conditions[ClientCondition.WATCH_LOOP] = false
            return false
        }
    }

    private suspend fun onWatchDocumentStreamCanceled(document: Document) {
        if (document.getStatus() == ResourceStatus.Attached && status.value is Status.Activated) {
            document.publishEvent(Initialized(document.presences.value))
            document.setOnlineClients(emptySet())
            // Fire-and-forget: this runs on the watch reader coroutine for every
            // stream failure/close/timeout. An inline publishEvent here is an
            // unbuffered-flow emit that a stalled events collector can park
            // forever, wedging the reader so streamJob.join() never returns and
            // the watch loop never reconnects (#351 follow-up).
            document.publish(StreamConnectionChanged.Disconnected)
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun createChannelWatchJob(attachment: Attachment<out Attachable>): Job {
        val channel = attachment.resource as Channel
        val channelKey = channel.getKey()
        var latestStream: ServerOnlyStreamInterface<*, *>? = null
        return scope.launch(activationJob) {
            var shouldContinue = true
            while (shouldContinue) {
                ensureActive()
                latestStream.safeClose()

                val stream = withTimeoutOrNull(streamTimeout) {
                    // Watch is always a LOOP call site -- see the document watch job.
                    service.watch(
                        channelKey.attachmentBasedRequestHeader + loopRetryHeader,
                    ).also {
                        latestStream = it
                    }
                } ?: continue
                // D5 (#1472): same restructure as the document watch job above -- see its
                // comments for the rationale.
                var receiveTimeout = streamTimeout
                var idleArmed = false
                val streamJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    val responseChannel = stream.responseChannel()
                    while (!stream.isReceiveClosed() &&
                        !responseChannel.isClosedForReceive && shouldContinue
                    ) {
                        val receiveResult = withTimeoutOrNull(receiveTimeout) {
                            responseChannel.receiveCatching()
                        }
                        if (receiveResult == null) {
                            val idleCause = if (idleArmed) {
                                YorkieException(
                                    ErrWatchStreamIdle,
                                    "watch stream idle past " +
                                        "${receiveTimeout.inWholeMilliseconds}ms",
                                )
                            } else {
                                TimeoutException("channel timed out")
                            }
                            onWatchStreamIdleCause?.invoke(false, idleCause)
                            handleWatchChannelStreamFailure(
                                stream = stream,
                                cause = idleCause,
                                cancelled = attachment.cancelled,
                            )
                            shouldContinue = true
                            continue
                        }
                        receiveResult.onFailure {
                            if (receiveResult.isClosed) {
                                stream.safeClose()
                                return@onFailure
                            }
                            shouldContinue = handleWatchChannelStreamFailure(
                                stream = stream,
                                cause = it,
                                cancelled = attachment.cancelled,
                            )
                        }.onClosed {
                            handleWatchChannelStreamFailure(
                                stream = stream,
                                cause = it
                                    ?: ClosedReceiveChannelException("Channel was closed"),
                                cancelled = attachment.cancelled,
                            )
                        }
                        val response = receiveResult.getOrNull() ?: continue
                        if (response.hasHeartbeat()) {
                            // Channels never engage the document-only pull-fallback clock
                            // (#351), so there is no silence clock to reset here -- the
                            // frame's only job is to keep this receive from timing out.
                            onWatchHeartbeatReceived?.invoke(false)
                            shouldContinue = true
                            continue
                        }
                        if (response.hasInitialization()) {
                            val heartbeatIntervalMs = response.initialization.heartbeatIntervalMs
                            onWatchStreamInitAdvertisedHeartbeatIntervalMs?.invoke(
                                false,
                                heartbeatIntervalMs,
                            )
                            if (heartbeatIntervalMs > 0) {
                                receiveTimeout = watchIdleTimeoutMs(heartbeatIntervalMs)
                                    .milliseconds
                                idleArmed = true
                            } else {
                                receiveTimeout = streamTimeout
                                idleArmed = false
                            }
                        }
                        // Outside the receive timeout (D5): see the document watch job.
                        handleWatchChannelResponse(channel = channel, response = response)
                        shouldContinue = true
                    }
                }
                stream.sendAndClose(
                    watchRequest {
                        clientId = requireClientId()
                        resources += resourceDescriptor {
                            this.channel = channelDescriptor {
                                this.channelKey = channelKey
                            }
                        }
                        // Asks the server for a heartbeat on this stream, same as the
                        // document watch above (`c1a03877`/#1483).
                        heartbeatIntervalMs = toHeartbeatIntervalMs(options.watchHeartbeatInterval)
                    },
                )
                streamJob.join()
            }
        }.also {
            it.invokeOnCompletion {
                scope.launch {
                    latestStream.safeClose()
                }
            }
        }
    }

    private fun handleWatchChannelResponse(channel: Channel, response: WatchResponse) {
        if (response.hasInitialization()) {
            for (ri in response.initialization.resourceInitsList) {
                if (!ri.hasChannelInit()) continue
                val sessionCount = ri.channelInit.sessionCount
                val seq = ri.channelInit.seq
                if (channel.updateSessionCount(sessionCount, seq)) {
                    channel.publish(ChannelEvent.Initialized(sessionCount = sessionCount))
                }
            }
            return
        }

        if (!response.hasEvent()) return
        val watchEvent = response.event
        if (!watchEvent.hasChannelEvent()) return

        val event = watchEvent.channelEvent.event
        when (event.type) {
            PbChannelEventType.TYPE_PRESENCE -> {
                val sessionCount = event.sessionCount
                val seq = event.seq
                if (channel.updateSessionCount(sessionCount, seq)) {
                    channel.publish(ChannelEvent.Changed(sessionCount = sessionCount))
                }
            }

            PbChannelEventType.TYPE_BROADCAST -> {
                channel.publish(
                    ChannelEvent.Broadcast(
                        actorID = event.publisher.takeIf { it.isNotEmpty() },
                        topic = event.topic,
                        payload = event.payload.toStringUtf8(),
                    ),
                )
            }

            else -> {
                // nothing to do
            }
        }
    }

    /**
     * Handles a failure on the channel watch stream.
     * Returns true if the stream should be reconnected, false otherwise.
     */
    private suspend fun handleWatchChannelStreamFailure(
        stream: ServerOnlyStreamInterface<*, *>,
        cause: Throwable?,
        cancelled: Boolean,
    ): Boolean {
        stream.safeClose()

        cause?.let {
            sendWatchAttachmentResourceStreamException(tag = "Client.Watch", t = it)
        }

        // Same idle-stream rule as the document handler above: reconnect after the
        // ordinary delay, loop flag untouched.
        if (isWatchStreamIdle(cause) && !cancelled) {
            coroutineContext.ensureActive()
            delay(options.reconnectStreamDelay.inWholeMilliseconds)
            return true
        }

        // Same widening as the document watch handler above -- a 401 keeps reconnecting
        // even though `handleConnectException` itself never calls this retryable for
        // ErrUnauthenticated.
        val is401 = (cause as? ConnectException)?.let {
            errorCodeOf(it) == ErrUnauthenticated.codeString
        } == true
        val handleAuthenticationError =
            handleConnectException(cause as? ConnectException) { connectException ->
                if (errorCodeOf(connectException) == ErrUnauthenticated.codeString) {
                    shouldRefreshToken = true
                }
            }

        if ((handleAuthenticationError || is401) && !cancelled) {
            coroutineContext.ensureActive()
            delay(
                authTokenRefresher.loopRetryDelayMs(
                    options.reconnectStreamDelay.inWholeMilliseconds,
                    is401,
                ),
            )
            return true
        } else {
            conditions[ClientCondition.WATCH_LOOP] = false
            return false
        }
    }

    /** The receive loops raise this when the server heartbeat went silent past the idle clamp (#1472). */
    private fun isWatchStreamIdle(cause: Throwable?): Boolean =
        (cause as? YorkieException)?.code == ErrWatchStreamIdle

    private fun sendWatchAttachmentResourceStreamException(tag: String, t: Throwable) {
        when (t) {
            is CancellationException -> {
                return
            }

            is ConnectException -> {
                log(
                    if (t.cause is InterruptedIOException) Log.DEBUG else Log.ERROR,
                    tag,
                    throwable = t,
                )
            }

            else -> {
                log(
                    if (t is ClosedReceiveChannelException) Log.DEBUG else Log.ERROR,
                    tag,
                    throwable = t,
                )
            }
        }
    }

    private suspend fun ServerOnlyStreamInterface<*, *>?.safeClose() {
        if (this == null) {
            return
        }
        withContext(NonCancellable) {
            runCatching {
                responseChannel().cancel()
                receiveClose()
            }
        }
    }

    /**
     * `has` checks if the given resource is attached to this client.
     * @param key - the key of the resource.
     * @returns true if the resource is attached to this client.
     */
    public fun has(key: String): Boolean {
        return attachments.containsKey(key)
    }

    /**
     * Attaches the given [Document] to this [Client].
     * It tells the server that this [Client] will synchronize the given [document].
     * @param initialPresence: is the initial presence of the client.
     * @param syncMode: defines the synchronization mode of the document.
     * @param schema: is the schema of the document. It is used to validate the document.
     * @param disableGC: declares that this attachment will not produce or consume
     * tombstones. The server skips minVV tracking and omits the response
     * VersionVector for this client. Use only with Counter or primitive
     * workloads where no client consumes tombstones; misuse on a document
     * that uses Tree, Text, or Array deletions leads to undefined GC behavior
     * on this client. Controls only the wire contract and is distinct from
     * any local-only [Document] GC pass.
     * @param disablePresence: declares that this document does not produce,
     * consume, or store presence. When true, the initial presence is not
     * pushed and presence updates from [Document.updateAsync] are dropped.
     * Honored on first attach only; the server persists the value and
     * returns it on subsequent attaches.
     *
     * If the attach response is lost, the server may still hold the attachment, and a later
     * attach of the same key by this client fails with
     * `Result.failure(YorkieException)` whose code is
     * [YorkieException.Code.ErrDocumentAlreadyAttached] until the client is deactivated. The
     * SDK does not detach automatically: a detach can remove the document under the project's
     * `RemoveOnDetach` and can duplicate pending changes.
     */
    public fun attachDocument(
        document: Document,
        initialPresence: P = emptyMap(),
        syncMode: SyncMode = SyncMode.Realtime,
        schema: String? = null,
        disableGC: Boolean = false,
        disablePresence: Boolean = false,
    ): Deferred<OperationResult> = attachDocument(
        document = document,
        initialPresence = initialPresence,
        syncMode = syncMode,
        schema = schema,
        disableGC = disableGC,
        disablePresence = disablePresence,
        initialRoot = emptyMap(),
    )

    /**
     * Attaches the given [Document] to this [Client] and initializes missing root keys.
     *
     * The authoritative server response is applied first. Each [initialRoot] initializer is then
     * invoked only if its map key is absent, and receives that key as its argument. All invoked
     * initializers form one atomic local change. This change runs as a history-exempt
     * `skipHistory` update, so it never enters the undo/redo history. Concurrent first
     * attachments are not globally serialized; their ordinary CRDT changes converge through
     * normal conflict resolution.
     *
     * The document is marked [ResourceStatus.Attached] and registered with this client BEFORE the
     * [initialRoot] initializers run, so a throwing initializer leaves the document attached and
     * detachable rather than rolled back; the returned deferred still resolves to failure, and
     * history is already cleared. A user edit made after the [ResourceStatus.Attached] event
     * while an initializer is still running keeps its undo entry, index-reconciled against the
     * initializer change. Document events emitted by the initializer change are always preceded
     * by the [ResourceStatus.Attached] [Document.Event.DocumentStatusChanged] event.
     *
     * With [Options.fetchAuthToken] set, a 401 on the attach request is answered by sending
     * the request once more under a refreshed token (`fetchAuthToken(true)`). A second 401, or
     * a rejection of the refresh by the injector, is returned as the failure WITHOUT
     * deactivating the client (matching JS); without a `fetchAuthToken` the 401 behaves as for
     * any other one-shot call and deactivates the client.
     *
     * @param initialPresence The initial presence of the client.
     * @param syncMode The synchronization mode of the document.
     * @param schema The schema used to validate the document.
     * @param disableGC declares that this attachment will not produce or consume
     * tombstones. The server skips minVV tracking and omits the response
     * VersionVector for this client. Use only with Counter or primitive
     * workloads where no client consumes tombstones; misuse on a document
     * that uses Tree, Text, or Array deletions leads to undefined GC behavior
     * on this client. Controls only the wire contract and is distinct from
     * any local-only [Document] GC pass.
     * @param disablePresence Whether this attachment opts out of presence.
     * @param initialRoot Initializers for root keys absent from the authoritative server response.
     */
    public fun attachDocument(
        document: Document,
        initialPresence: P = emptyMap(),
        syncMode: SyncMode = SyncMode.Realtime,
        schema: String? = null,
        disableGC: Boolean = false,
        disablePresence: Boolean = false,
        initialRoot: InitialRoot,
    ): Deferred<OperationResult> {
        return scope.async {
            checkYorkieError(
                isActive,
                YorkieException(ErrClientNotActivated, "client is not active"),
            )
            // Captured before the first suspension point: this attach belongs to the session
            // in which it was requested, even if the client is deactivated and activated
            // again before it ends.
            val ownsSession = captureSession()
            fun ensureOwnsSession() {
                if (!ownsSession()) {
                    throw YorkieException(
                        ErrClientNotActivated,
                        "${document.getKey()} lost its session while attaching",
                    )
                }
            }

            val documentKey = document.getKey()
            checkYorkieError(
                document.getStatus() == ResourceStatus.Detached,
                YorkieException(ErrDocumentNotDetached, "document($documentKey is not detached"),
            )

            // Reject a duplicate attach of the same key on this client. Without this
            // guard the request reaches the server, which reports the already-attached
            // key as a misleading ErrClientNotFound; the SDK then deactivates the whole
            // client. attachments covers the resolved case and attachingDocs covers a
            // concurrent in-flight attach.
            checkYorkieError(
                !attachments.containsKey(documentKey) && documentKey !in attachingDocs,
                YorkieException(ErrAlreadyAttached, "$documentKey is already attached"),
            )
            // Mark the attach in flight synchronously so a concurrent duplicate attach of
            // the same key is rejected by the guard above before it is enqueued. Cleared
            // in the finally.
            attachingDocs += documentKey

            try {
                document.mutex.withLock {
                    var sessionLockHandle: SessionLockHandle? = null
                    var persistsToStore = options.docStore != null
                    // I3: true only once an envelope was actually restored this attach (set in
                    // the attachOnce restore-success branch below) — narrower than
                    // `options.docStore != null`, which also covers a store configured but never
                    // successfully read this session (spec 029).
                    var restoredEnvelope = false
                    var registered = false
                    // The failure `retryAfterTokenRefresh` already dealt with (the injector's
                    // rejection or a second 401): the catch below must not handle it again.
                    var tokenRetryHandled: Throwable? = null
                    try {
                        // Actor-before-elements: setActor rewrites localChanges/changeID
                        // only, never root elements, so it must run before restoreFromBytes
                        // — whose actor guard compares against this value. The re-issue
                        // overload falls back to this same plain rename whenever the
                        // document has already synced, so this call is safe on every
                        // attach, not only a never-synced one. Claim BEFORE the session
                        // lock / restoreFromBytes / RPC below. This is NOT because nothing
                        // above suspends -- setActor itself does -- but because
                        // `attachingDocs` already rejects a concurrent attach of this SAME
                        // key before this function is ever entered (line ~2246), so no
                        // second never-synced document of this key can be racing the claim
                        // regardless of where setActor's own suspension point falls
                        // (context §5.3, spec 038_sync-js-sdk-v0725-pre-attach-reissue).
                        val actorId = requireActorId()
                        val reissued = document.setActor(
                            actorId,
                            reissue = claimReissue(actorId, documentKey),
                        )
                        if (reissued || document.hasMintedOperations()) {
                            markReissueClaim(actorId, documentKey)
                        }

                        // (1) Lease — store path only; contention fails fast (does not
                        // suspend waiting for the lock to free up). ErrDocumentOpenElsewhere
                        // replaces the prior generic
                        // ErrInvalidArgument — acquireSessionLock is the single
                        // implementation of this decision.
                        if (options.docStore != null) {
                            val lockName = "yorkie-session:${storeKey(documentKey)}"
                            sessionLockHandle =
                                acquireSessionLock(options.sessionLock, lockName, documentKey)
                        }

                        // (2) attachOnce — restore + RPC + apply; retried once on an
                        // epoch re-anchor. A local suspend fun (not inline), so it
                        // cannot `return@async`; RPC failures propagate as thrown
                        // ConnectExceptions for the outer try/catch to classify.
                        suspend fun attachOnce(reanchor: Boolean): AttachDocumentResponse {
                            // The restore below suspends (store load, log replay): stop before
                            // doing any of it for a session that is already gone.
                            ensureOwnsSession()
                            var restored = false
                            if (options.docStore != null && !reanchor) {
                                val stored: StoredDoc? = try {
                                    options.docStore.load(storeKey(documentKey))
                                } catch (e: Throwable) {
                                    ensureActive()
                                    logDebug("AD", "store load failed; fresh attach: ${e.message}")
                                    // A store that could not be READ this session must not
                                    // be WRITTEN either (iOS review fix, adopted): the
                                    // unreadable envelope survives for a session that can.
                                    persistsToStore = false
                                    null
                                }
                                if (stored != null) {
                                    try {
                                        // restoreFromBytes classifies by RestoreResult instead
                                        // of throwing on an actor mismatch (spec 029 I5/M1), so
                                        // this decodes the snapshot exactly once — the old design
                                        // threw either way and re-decoded the envelope a second
                                        // time in the catch below purely to tell a mismatch apart
                                        // from a corrupt envelope.
                                        val result = document.restoreFromBytes(stored.snapshot)
                                        when (result) {
                                            is RestoreResult.ActorMismatch -> {
                                                ensureActive()
                                                emitLocalChangesDropped(
                                                    document,
                                                    Document.Event.Reason.ActorMismatch,
                                                    result.pending,
                                                )
                                                removeFromStore(documentKey)
                                                // Fall through: restoreFromBytes is
                                                // all-or-nothing, so the document is
                                                // untouched; continue fresh.
                                            }

                                            is RestoreResult.Restored -> {
                                                // No re-stamp needed: the actor
                                                // guard is strict (no initial-actor exemption on
                                                // either side, JS/iOS parity), so a Restored
                                                // result already carries the stable actor this
                                                // client stamped before the restore attempt
                                                // (requireActorId(), above) — the value
                                                // restoreMetaFromBytes and the log replay below
                                                // compare against.
                                                restored = true
                                                restoredEnvelope = true
                                                restoreStoredLog(document, documentKey, stored)
                                            }
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: YorkieException) {
                                        // Corrupt envelope — fromBytes always throws
                                        // ErrInvalidArgument, never lets a protobuf-level or
                                        // other decode failure escape unwrapped.
                                        ensureActive()
                                        emitLocalChangesDropped(
                                            document,
                                            Document.Event.Reason.RestoreFailed,
                                            emptyList(),
                                        )
                                        removeFromStore(documentKey)
                                        restored = false
                                        // Fall through and continue fresh. A throw from
                                        // fromBytes never built a usable Document, so this
                                        // document's fields are untouched. This catch also
                                        // covers what runs after a Restored result: once
                                        // restoreMetaFromBytes or restoreAppendedChanges has
                                        // run, a throw from a later step leaves the document
                                        // PARTIALLY restored (the snapshot's root, meta's
                                        // checkpoint, possibly a part-applied replay), and the
                                        // attach below then presents meta's checkpoint with
                                        // that root — restoredEnvelope deliberately stays set
                                        // there, so a compaction error on that RPC still
                                        // re-anchors. Shared with JS `client.ts` (its outer
                                        // catch does not reset the document either); tracked,
                                        // not changed here.
                                    }
                                }
                            }

                            // (3) Presence seed AFTER restore, gated on !restored: a
                            // restored document already carries its own presence: seeding
                            // it again would append a spurious local change.
                            val resolvedDisablePresence =
                                disablePresence || document.isPresenceDisabled()
                            if (!resolvedDisablePresence && !restored) {
                                document.updateAsync { _, presence ->
                                    presence.put(initialPresence)
                                }.await()
                            }

                            // (4) Snapshot pre-attach state for the tier-3 guard below,
                            // before the RPC can mutate the document.
                            val persistedDocId = document.docId
                            val hadLocalState = restored && document.checkPoint.serverSeq > 0L
                            val persistedPending = if (restored) {
                                document.pendingChanges()
                            } else {
                                emptyList()
                            }

                            // The pre-RPC phase suspends too, so the session may have been
                            // torn down (or replaced) meanwhile. Sending now would register
                            // an attach on the server under a client id that is gone.
                            ensureOwnsSession()

                            // (5) RPC — presents the restored checkpoint + epoch, if any.
                            // Only this RPC is resent after a token refresh: the restore and
                            // presence seed above are not idempotent (JS #1565).
                            val response = retryAfterTokenRefresh(
                                ensureOwnsSession = ::ensureOwnsSession,
                                onHandled = { tokenRetryHandled = it },
                            ) { extraHeaders ->
                                // The force-refresh marker rides on the FIRST send of this
                                // attempt only: the presence-base resend inside
                                // `sendWithPresenceBaseRetry` calls the lambda below again,
                                // and JS refreshes once, then runs pushWithPresenceBase.
                                var pendingHeaders = extraHeaders
                                sendWithPresenceBaseRetry(
                                    document,
                                    ownsSession = ownsSession,
                                ) { pack ->
                                    service.attachDocument(
                                        request = attachDocumentRequest {
                                            clientId = requireClientId()
                                            changePack = pack
                                            schema?.let {
                                                schemaKey = it
                                            }
                                            disableGc = disableGC
                                            this.disablePresence = resolvedDisablePresence
                                        },
                                        headers = documentKey.attachmentBasedRequestHeader +
                                            pendingHeaders.also { pendingHeaders = emptyMap() },
                                    )
                                }
                            }.getOrThrow()

                            // A stale response must never mutate the document: stop BEFORE
                            // the size limit, schema rules and change pack are applied.
                            ensureOwnsSession()

                            val maxSize = response.maxSizePerDocument
                            if (maxSize > 0) {
                                document.setMaxSizePerDocument(maxSize)
                            }
                            if (response.schemaRulesCount > 0) {
                                document.setSchemaRules(response.schemaRulesList.fromSchemaRules())
                            }
                            val pack = response.changePack.toChangePack()

                            // (6) Tier-3 silent-purge guard: a store-backed restore whose
                            // server response no longer matches the persisted state means
                            // the server-side document was purged or force-compacted out
                            // from under the stored envelope between sessions.
                            if (options.docStore != null && restored) {
                                val idChanged = persistedDocId != "" &&
                                    response.documentId != persistedDocId
                                val seqRegressed = hadLocalState &&
                                    pack.checkPoint.serverSeq == 0L
                                if (idChanged || seqRegressed) {
                                    logDebug(
                                        "AD",
                                        "server purged $documentKey; dropping persisted state",
                                    )
                                    emitLocalChangesDropped(
                                        document,
                                        Document.Event.Reason.DocumentPurged,
                                        persistedPending,
                                    )
                                    removeFromStore(documentKey)
                                    document.resetForReanchor()
                                    document.setActor(requireActorId())
                                    document.setDisableGC(disableGC)
                                    document.setDisablePresence(response.disablePresence)
                                    document.applyChangePack(pack)
                                    // Reset above: a fresh document that was never seeded.
                                    restoreOwnPresence(document, initialPresence, disablePresence)
                                    document.setDocId(response.documentId)
                                    return response
                                }
                            }

                            // (7) Normal apply.
                            document.setDisableGC(disableGC)
                            document.setDisablePresence(response.disablePresence)
                            document.applyChangePack(pack)
                            // A restored document keeps whatever presence it was saved with and
                            // is not seeded (see (3)), so it is not repaired either: the repair
                            // would append a local change to the replayed log.
                            if (!restored) {
                                restoreOwnPresence(document, initialPresence, disablePresence)
                            }
                            document.setDocId(response.documentId)
                            return response
                        }

                        val response = try {
                            attachOnce(reanchor = false)
                        } catch (e: ConnectException) {
                            ensureActive()
                            if (restoredEnvelope && isCompactionReanchorError(e)) {
                                // Gated on an envelope actually having been restored THIS
                                // attach (spec 029 I3), not merely on a store being configured:
                                // a store-load failure (persistsToStore = false, nothing
                                // restored) must not re-anchor — there is no persisted state to
                                // reconcile, so removeFromStore/resetForReanchor would discard
                                // nothing-but-still-contact the server for a pointless retry.
                                // restoredEnvelope implies options.docStore != null, so this is
                                // strictly narrower than the old gate, never broader.
                                //
                                // A stale-epoch (ErrEpochMismatch) OR a stale checkpoint
                                // serverSeq (ErrInvalidServerSeq) attach both mean the server
                                // compacted/purged the document since this envelope was written.
                                //
                                // Determination (round-2 QA HIGH-1, verified against yorkie
                                // 0.7.20 server/packs/pushpull.go:285-320): the server checks
                                // the seeded epoch FIRST and only returns ErrEpochMismatch
                                // once epochs already match; an envelope written before the
                                // client learned the epoch (or never compacted before this
                                // session) instead hits ErrInvalidServerSeq ("checkpoint
                                // serverSeq exceeds server state"). The JS SDK recovers on
                                // ErrEpochMismatch only and is left permanently stuck on this
                                // path; Android re-anchors on both codes (upstream note
                                // drafted, not filed).
                                //
                                // Never deactivates the client (matches the sync-loop
                                // ErrEpochMismatch handling — handleConnectException's error
                                // callback is not invoked for either code); without a restored
                                // envelope both codes propagate unchanged (today's behaviour,
                                // scenario 3).
                                logDebug(
                                    "AD",
                                    "stale epoch/checkpoint (${errorCodeOf(e)}) on resume; " +
                                        "re-anchoring $documentKey",
                                )
                                emitLocalChangesDropped(
                                    document,
                                    Document.Event.Reason.EpochReanchor,
                                    document.pendingChanges(),
                                )
                                removeFromStore(documentKey)
                                document.resetForReanchor()
                                document.setActor(requireActorId())
                                attachOnce(reanchor = true)
                            } else {
                                throw e
                            }
                        }

                        // Ordering (spec 009 — closes the PR #358 clearHistory window; JS SDK
                        // v0.7.16 reference at packages/sdk/src/client/client.ts:665-793 @
                        // 28a5a42e admits no interleaving because that block is synchronous, so
                        // no JS-observable case changes): single clearHistory() (wipes
                        // pre-attach/offline entries; runs before the Removed check for develop
                        // parity, so a reused Document instance whose server-side copy was
                        // removed cannot undo into an unsyncable state) → Removed early-return
                        // (releases the lease — this Attachment will never exist to own it) →
                        // applyStatus(Attached) → attachment registration (hands the lease off)
                        // → persist hook (Document.onLocalChange) → runWatchLoop → initialRoot
                        // updateAsync(skipHistory = true) (never enters history, so it needs no
                        // trailing cleanup) → return. History is already cleared before the
                        // initializer runs, so a user edit made after the Attached event while
                        // the initializer is still suspended keeps its undo entry instead of
                        // being silently wiped. On an initializer throw the document still stays
                        // Attached and registered (detachable, matching JS's no-rollback
                        // behavior; the lease is NOT released here — it belongs to the
                        // Attachment now, two-tier rule), and history is already cleared.
                        // Mirrors JS SDK PR #1238 for the history flush itself.
                        document.clearHistory()

                        // The client may have been torn down while the round trip was in
                        // flight. Registering the attachment now would put it -- and the
                        // watch stream opened below -- on a deactivated client, where nothing
                        // will ever detach it. The same holds if the client was activated
                        // again meanwhile: this attach carried the previous client id, so the
                        // server never associated it with the live session. Thrown inside the
                        // try, so the lease is released like any pre-registration failure; it
                        // is a local lifecycle cancellation, not a ConnectException, so it
                        // never reaches connection recovery.
                        ensureOwnsSession()

                        if (document.getStatus() == ResourceStatus.Removed) {
                            // Pre-registration: no Attachment will ever exist to release
                            // this lease (JS `client.ts` mirrors this early return).
                            sessionLockHandle?.release()
                            return@async SUCCESS
                        }

                        document.applyStatus(ResourceStatus.Attached)
                        val attachment = Attachment(
                            resource = document,
                            resourceId = response.documentId,
                            syncMode = syncMode,
                            disableGC = disableGC,
                            disablePresence = response.disablePresence,
                            // D4: captured here (NOT read back off the response -- the
                            // server does not echo it) so `resyncAsync` can carry it into
                            // the re-attach its own resync performs.
                            schemaKey = schema,
                            watchFallbackDelay = options.watchFallbackDelay.inWholeMilliseconds,
                        )
                        // The lease and the persist gate now belong to the attachment;
                        // detachInternal is the only remaining release site.
                        attachment.sessionLockHandle = sessionLockHandle
                        attachment.persistsToStore = options.docStore != null && persistsToStore
                        registerAttachment(documentKey, attachment)
                        registered = true

                        // (7b) Attach-base write:
                        // every attach (restored, fresh, or re-anchored) writes a fresh base —
                        // persistBase() serializes the CURRENT live document (snapshot + any
                        // replayed log folded in + the pending queue), so a restored log is
                        // folded into a single-snapshot base and the on-disk log is cleared.
                        // lastAppendedClientSeq seeds from the SAME atomic read: it is "the
                        // highest clientSeq this base already carries", so append() never
                        // re-appends what this base already embeds. Runs BEFORE the persist
                        // subscription below so no edit can race this seed.
                        if (attachment.persistsToStore) {
                            val key = storeKey(documentKey)
                            val base = document.persistBase()
                            persistStates[key] = PersistState(
                                snapshotBytes = base.snapshot.size,
                                logBytes = 0,
                                changeCount = 0,
                                lastAppendedClientSeq = base.lastCarriedClientSeq,
                            )
                            persistSnapshotOrPoison(key, base.snapshot)
                        }

                        // (8) Persist on every local change, content or presence-only (JS 57131568): Document.onLocalChange fires synchronously inside
                        // updateAsync/undo-redo right after localChanges += change — on the
                        // DOCUMENT dispatcher, so the hook itself must not suspend. triggerAppend
                        // launches append() onto the client dispatcher (where PersistState is
                        // confined) and registers that launch atomically in persistTriggers, so
                        // a drain (detach/deactivate/close) joins a not-yet-run append before it
                        // samples persistQueues: zero suspension between the edit and the
                        // registration the drains observe, the same guarantee JS's synchronous
                        // persist gives the single-blob design. The events collector this replaces suspended in
                        // pendingChangesAfter() before anything was registered, so close()'s
                        // scope.cancel() could kill it with the last edit unpersisted.
                        if (attachment.persistsToStore) {
                            document.onLocalChange = { triggerAppend(attachment) }
                            // Catch-up (Kotlin-forced): the
                            // attach base above was read under the document's dispatcher,
                            // and an edit minted between that read and the hook just
                            // installed is in neither — no hook saw it, and the base's
                            // watermark excludes it. One append() off the pending queue
                            // picks it up; idempotent against the hook (the watermark skips
                            // what is carried). JS has no window here: its subscription and
                            // base write are one synchronous block. Guarded like the hook
                            // path: a store/encode throw must not fail the attach.
                            try {
                                append(attachment)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                logError(
                                    "PS",
                                    "attach catch-up append failed for ${document.getKey()}",
                                    e,
                                )
                            }
                        }

                        // Manual and Polling are stream-less modes; only realtime modes
                        // open a watch stream. Mirrors JS SDK PR #1243.
                        if (syncMode != SyncMode.Manual && syncMode != SyncMode.Polling) {
                            runWatchLoop(documentKey)
                        }

                        val initialRootResult = try {
                            document.updateAsync(skipHistory = true) { root, _ ->
                                initialRoot.forEach { (key, initializer) ->
                                    if (key !in root.keys) {
                                        initializer(root, key)
                                    }
                                }
                            }.await()
                        } catch (t: Throwable) {
                            ensureActive()
                            Result.failure(t)
                        }
                        if (initialRootResult.isFailure) {
                            // Post-registration: the Attachment owns the lease now; do
                            // NOT release it here (two-tier rule) — detachInternal will.
                            return@async initialRootResult
                        }
                    } catch (e: Throwable) {
                        ensureActive()
                        (e as? ConnectException)?.takeIf { it !== tokenRetryHandled }
                            ?.let { exception ->
                                handleConnectException(exception) { ex ->
                                    if (errorCodeOf(ex) == ErrUnauthenticated.codeString) {
                                        shouldRefreshToken = true
                                    }
                                    deactivateInternalIfOwned(ownsSession)
                                }
                            }
                        // attach is a one-shot call site -- surface the injector's own
                        // error, not connect-kotlin's wrapper. A server refusal that carries
                        // ErrDocumentAlreadyAttached becomes a YorkieException, so apps can
                        // match it without depending on connect-kotlin. The injector's error is
                        // left as is even if it carries that code: it is not the server's refusal.
                        val failure = e.unwrapInjectorError()
                        return@async Result.failure(
                            if (failure === e) e.toYorkieAttachFailure() else failure,
                        )
                    } finally {
                        // Pre-registration failure (including a cancellation rethrown by
                        // ensureActive above): no Attachment exists to own the lease, so
                        // release it here. Idempotent, so a lease already released above
                        // (the Removed early return) is unaffected.
                        if (!registered) {
                            sessionLockHandle?.release()
                        }
                    }
                }
            } finally {
                attachingDocs -= documentKey
            }
            SUCCESS
        }
    }

    /**
     * Detaches the given [document] from this [Client]. It tells the
     * server that this client will no longer synchronize the given [Document].
     *
     * To collect garbage things like CRDT tombstones left on the [Document], all
     * the changes should be applied to other replicas before GC time. For this,
     * if the [document] is no longer used by this [Client], it should be detached.
     */
    @OptIn(DelicateCoroutinesApi::class)
    public fun detachDocument(
        document: Document,
        keepalive: Boolean = false,
    ): Deferred<OperationResult> {
        // CJ-LOW-2 (round 4 fix): refuse up front, before any RPC, rather than letting a
        // detach race a resync's own S4 detach -- the two were previously allowed to
        // interleave freely, so a caller's detach could return success while the
        // document ends up re-attached underneath it (resyncAsync's own re-attach wins).
        attachments[document.getKey()]?.let { attachment ->
            checkYorkieError(
                !attachment.resyncing,
                YorkieException(
                    ErrInvalidArgument,
                    "document(${document.getKey()}) is resyncing; retry after it finishes",
                ),
            )
        }
        return detachDocumentDeferred(
            document,
            keepalive = keepalive,
            skipPresenceClear = false,
        )
    }

    /**
     * Puts [initialPresence] again when the attach response left the document without its own
     * presence. A new document of a key this client attached before reuses the client's actor, so
     * the response carries that actor's earlier changes, among them the presence Clear its
     * detach minted. Applied after the presence seed, that Clear removes it, and the seed was
     * already acknowledged, so nothing would put it back: `myPresence` stays empty for the
     * whole session although the server holds the presence (yorkie-js-sdk 0.7.29 behaves the
     * same, its `getMyPresence()` is `{}` then). The put is pushed by the next sync. Not done for a
     * document restored from the store (it was not seeded either), unless it was purged and
     * re-anchored.
     */
    private suspend fun restoreOwnPresence(
        document: Document,
        initialPresence: P,
        disablePresence: Boolean,
    ) {
        // The attach asked to opt out of presence: the seed was skipped on purpose, so there is
        // nothing to restore, even if the server kept an earlier attach's `disable_presence`
        // (false) and answers with it. `isPresenceDisabled` is that server answer, already
        // applied to the document.
        if (disablePresence ||
            document.isPresenceDisabled() ||
            document.allPresences.value[document.changeID.actor] != null
        ) {
            return
        }
        // Best effort: the server has already registered this attach, so a failed repair must not
        // turn it into a failure; the outcome is then the old one, no own presence. The update
        // reports an updater failure as a failed result, and throws a YorkieException (for example
        // ErrDocumentRemoved) when the document refuses it; both, and any other exception, are
        // logged and tolerated.
        try {
            val result = document.updateAsync(skipHistory = true) { _, presence ->
                presence.put(initialPresence)
            }.await()
            result.exceptionOrNull()?.let {
                logError("AD", "could not restore the own presence of ${document.getKey()}", it)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError("AD", "could not restore the own presence of ${document.getKey()}", e)
        }
    }

    /**
     * Shared by the public [detachDocument] ([skipPresenceClear] = false) and
     * [resyncAsync]'s S4 ([skipPresenceClear] = true, D3) so a resync's detach can skip
     * the presence clear without widening [detachDocument]'s own public signature.
     * [tearDownOnError] = false (the keepalive deactivate's flushing detaches) leaves the client
     * Activated when the detach fails with a 401, `ErrClientNotActivated` or
     * `ErrClientNotFound`: the `DeactivateClient` that follows is the teardown, and it must
     * still be sent.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun detachDocumentDeferred(
        document: Document,
        keepalive: Boolean,
        skipPresenceClear: Boolean,
        tearDownOnError: Boolean = true,
    ): Deferred<OperationResult> {
        checkYorkieError(
            isActive,
            YorkieException(ErrClientNotActivated, "client is not active"),
        )

        val documentKey = document.getKey()
        val attachment = attachments[documentKey]
            ?: throw YorkieException(
                ErrDocumentNotAttached,
                "document($documentKey) is not attached",
            )
        // Captured with the client id the request carries (see [captureSession]).
        val ownsSession = captureSession()

        val task = suspend suspend@{
            document.mutex.withLock {
                // Waiting for this mutex can span a teardown, and teardown drops the key's
                // mutex, so a re-attach may already hold a fresh one: never send under (or
                // clear presence on) a session or attachment this detach did not start from.
                // JS checks the same right after `waitForSyncComplete()` (#1522).
                if (!ownsSession() || attachments[documentKey] !== attachment) {
                    return@suspend SUCCESS
                }
                // D3: skip the presence clear outright when asked to, or when a
                // concurrent resync has already suspended minting on this document
                // (`!document.isMintable()` -- a detach whose presence clear would
                // itself be refused). Otherwise tolerate ONLY a concurrent discard
                // racing this exact clear (TOCTOU: `isMintable()` above and the
                // updater actually running are not atomic) -- never
                // CancellationException (lesson generator/022: mirror the
                // exclusion, never swallow a cancellation here).
                if (!skipPresenceClear && document.isMintable()) {
                    try {
                        document.updateAsync { _, presence ->
                            presence.clear()
                        }.await()
                    } catch (e: YorkieException) {
                        if (e.code != ErrRefused) {
                            throw e
                        }
                    }
                }

                val response = sendWithPresenceBaseRetry(
                    document,
                    ownsSession = ownsSession,
                ) { pack ->
                    service.detachDocument(
                        detachDocumentRequest {
                            clientId = requireClientId()
                            changePack = pack
                            documentId = attachment.resourceId
                        },
                        documentKey.attachmentBasedRequestHeader,
                    )
                }.getOrElse {
                    // A teardown that ran while the request was in flight already detached
                    // this document: its late failure resolves as a success and touches
                    // nothing, as the sync path does and JS and iOS do (#1522).
                    if (!ownsSession() || attachments[documentKey] !== attachment) {
                        return@suspend SUCCESS
                    }
                    handleConnectException(it) { exception ->
                        if (errorCodeOf(exception) == ErrUnauthenticated.codeString) {
                            shouldRefreshToken = true
                        }
                        if (tearDownOnError) {
                            deactivateInternalIfOwned(ownsSession)
                        }
                    }
                    // detach is a one-shot call site.
                    return@suspend Result.failure(it.unwrapInjectorError())
                }
                // A teardown that ran while the request was in flight already detached this
                // document, and the key may belong to another attachment by now: a late
                // response must not touch either.
                if (!ownsSession() || attachments[documentKey] !== attachment) {
                    return@suspend SUCCESS
                }
                val pack = response.changePack.toChangePack()
                document.applyChangePack(pack)
                if (document.getStatus() != ResourceStatus.Removed) {
                    document.applyStatus(ResourceStatus.Detached)
                }
                // Both branches: detachInternal is
                // idempotent (`attachments[key] ?: return`), and a detach whose response
                // reports Removed used to skip it — nothing else runs it on this path (the
                // sync loop's Removed branch only fires on a sync), so the attachment stayed
                // registered with its PersistState and session lease held until deactivate.
                detachInternal(documentKey)
                // As of JS v0.7.22: a
                // detached document has no owner for its offline state, and leaving the entry
                // makes the NEXT attach in this session present a resume the server refuses
                // for a row it just detached. Removed in BOTH branches (JS v0.7.22), after
                // detachInternal's drain so no in-flight write resurrects the entry
                // (sync-Removed mirrors this call order too).
                removeFromStore(documentKey)
            }
            SUCCESS
        }

        return if (keepalive) {
            GlobalScope.async(Dispatchers.IO) {
                withContext(NonCancellable) {
                    task()
                }
            }
        } else {
            scope.async {
                task()
            }
        }
    }

    /**
     * Recovers [document] in place after the server has refused to accept its local
     * writes (D3; JS SDK `client.ts` `resync`, `61ca06c9`/#1463): discards its un-pushed
     * local changes, detaches without clearing presence, then re-attaches it under the
     * SAME sync mode, `disableGC`, presence, and schema it had -- the same [Document]
     * instance, never swapped for a new one. Restarts the sync loop if it had stopped.
     *
     * [discardLocalChanges] is required `true` (`ErrInvalidArgument` otherwise, matching
     * iOS): resyncing without discarding would simply re-send the same refused changes
     * forever.
     *
     * **Failure contract** -- not uniform; some paths throw out of the returned
     * [Deferred]'s `await()`, others resolve it with `Result.failure`:
     * - `discardLocalChanges == false`, [document] not attached, or a resync/detach
     *   already in progress on it -- THROWS before anything is touched.
     * - The detach RPC itself fails (refused, or an RPC/client error) -- resolves with
     *   `Result.failure`; the discarded queue is restored and minting re-opened, so
     *   [document] ends exactly as it was before this call, still under its ORIGINAL
     *   attach (never left Detached).
     * - The re-attach after an otherwise-successful detach fails -- THROWS. By this
     *   point the queue is already discarded and
     *   [Document.Event.LocalChangesDropped] (reason
     *   [Document.Event.Reason.WriteDenied]) has already been published; [document] is
     *   left Detached, neither re-attached nor rolled back, and a caller must attach it
     *   again itself.
     *
     * On success the returned [Deferred] resolves with the changes that were
     * discarded, matching the list [Document.Event.LocalChangesDropped] carries, so a
     * caller can show the user what was lost.
     *
     * While a resync is in progress, [document] refuses `updateAsync`/undo/redo with
     * [YorkieException.Code.ErrRefused] ([Document.isMintable]/`canUndo`/`canRedo`
     * reflect this too), from the moment the queue is discarded until the resync either
     * rolls back or re-anchors -- including a pass already suspended mid-call BEFORE
     * this resync started and resumed only after it finished (a generation check, not
     * just a flag, so straddling the whole call is refused too). Only one resync or
     * detach may run on [document] at a time: an overlapping [resyncAsync] or
     * [detachDocument] call is refused immediately with `ErrInvalidArgument`, before
     * anything is discarded.
     *
     * Cancellation is safe end-to-end. Cancelling the returned [Deferred] before the
     * queue is discarded leaves [document] untouched -- still Attached, queue intact,
     * no resync left marked in progress. Cancelling it at or after that point (including
     * while the detach RPC is in flight) lets the discard/detach/re-attach run to
     * completion uninterrupted rather than abandoning it partway: the cancelled
     * caller's own `await()` still throws `CancellationException`, but [document]
     * itself always finishes in one of the states this KDoc describes above, never
     * stuck between them.
     */
    public fun resyncAsync(
        document: Document,
        discardLocalChanges: Boolean,
        initialPresence: P? = null,
    ): Deferred<Result<List<Document.Event.DroppedChange>>> {
        return scope.async {
            checkYorkieError(
                discardLocalChanges,
                YorkieException(
                    YorkieException.Code.ErrInvalidArgument,
                    "resyncAsync requires discardLocalChanges = true",
                ),
            )

            val documentKey = document.getKey()
            val attachment = attachments[documentKey]
                ?: throw YorkieException(
                    ErrDocumentNotAttached,
                    "document($documentKey) is not attached",
                )

            // CJ-LOW-2 (round 4 fix): refuse an overlapping resync up front, before
            // anything is touched, rather than discarding the queue and only THEN
            // failing (the previous behaviour let two resyncs -- or a resync and a
            // detach -- interleave freely).
            checkYorkieError(
                !attachment.resyncing,
                YorkieException(
                    ErrInvalidArgument,
                    "document($documentKey) is already resyncing",
                ),
            )

            // Captured BEFORE any teardown below, in one go, same as JS: the sync mode,
            // disableGC and disablePresence this attachment was created with, the schema
            // it was attached under (D4 -- JS drops this, Android keeps it), and the
            // document's own presence (read now, while status is still Attached and S4's
            // detach has not cleared it -- resetForReanchor wipes ALL presence state, so
            // this is the only point it can still be read).
            val capturedSyncMode = attachment.syncMode ?: SyncMode.Realtime
            val capturedDisableGC = attachment.disableGC
            val capturedDisablePresence = attachment.disablePresence
            val capturedSchemaKey = attachment.schemaKey
            val capturedPresence = initialPresence ?: document.myPresence

            // CJ-MED-2 (round 4 fix): `attachment.resyncing` must never be left `true`
            // by a cancellation or an exception -- this `finally` is the single place
            // that guarantees that, covering every exit below (early return, throw, or
            // normal completion). `attachment` is this call's own OLD Attachment
            // instance; once S4 below replaces the map entry, clearing this flag on the
            // stale object is a harmless no-op, so unconditionally resetting it here on
            // every exit is simpler and strictly safer than threading a "did we commit"
            // flag through each branch.
            try {
                // S1: wait out a sync already in flight. `resyncing` is set FIRST so the
                // loop skips this attachment from here on (checked before needSync); the
                // lock/unlock that follows waits for an in-flight syncInternal (which
                // took this same mutex before this flag could have been read) to finish
                // its critical section, then releases immediately -- the mutex must NOT
                // be held across the detach+attach below (works only because
                // detachInternal swaps the per-key mutex: attachDocument's own withLock
                // later gets a FRESH one). Cancelling here is safe: nothing has been
                // discarded yet, so the `finally` below leaves `document` untouched.
                attachment.resyncing = true
                document.mutex.withLock { }

                // S2: tear down persistence UNCONDITIONALLY, before attempting the
                // discard/detach below -- not gated on the detach's own outcome, so a
                // refused detach still leaves persistence off for the rest of this
                // session (as JS; iOS flags this upstream too). detachInternal (called
                // from detachDocumentDeferred's S4, only on a SUCCESSFUL detach) repeats
                // a subset of this; harmless, every step here is idempotent. Still
                // cancellable: nothing has been discarded yet either.
                val wasPersisting = attachment.persistsToStore
                document.onLocalChange = null
                attachment.persistsToStore = false
                if (wasPersisting) {
                    drainPersist(storeKey(documentKey))
                }
                persistStates.remove(storeKey(documentKey))
                // CJ-LOW-3 (round 4 fix): bounded the same way drainPersist is -- an
                // unbounded `removeFromStore` here chained behind a hung store write
                // used to block the discard/detach below indefinitely even though
                // drainPersist itself had already given up at 5s. A timeout here does
                // not lose anything: removeFromStore's own write is still enqueued and
                // will eventually land, this call simply stops waiting for it.
                if (withTimeoutOrNull(5_000) { removeFromStore(documentKey) } == null) {
                    logDebug(
                        "PS",
                        "resync($documentKey): removeFromStore did not finish within " +
                            "5s; proceeding without waiting for it",
                    )
                }

                // From here on this resync has committed to discarding the queue --
                // wrapped in NonCancellable (CJ-MED-2, round 4 fix) so a cancellation
                // racing the discard/detach/re-attach cannot interrupt it partway: the
                // previous code let a cancel during the detach RPC's `.await()` be
                // caught by `runCatching` as a false "detach failed", roll back as if
                // the detach never happened, while the ACTUAL detach (a sibling
                // `scope.async`, unaffected by this coroutine's own cancellation) went
                // on to complete in the background and detach the document for real --
                // leaving a "rolled-back" state restored onto a Detached document.
                // Running this section to completion regardless of this Deferred's own
                // cancellation removes that race entirely: the caller's `await()` still
                // throws `CancellationException`, but `document` itself always ends up
                // either still Attached with everything restored, or fully resynced.
                return@async withContext(NonCancellable) {
                    // S3: discard the un-pushed queue. Always suspends minting
                    // (Document.isMintable), even for an empty queue (CJ-MED-1).
                    val discardedChanges = document.discardLocalChanges()

                    // S4: detach without clearing presence. A refusal here (RPC
                    // failure, or the attachment having gone missing/the client
                    // inactive) rolls everything back: restore the queue and clear
                    // `resyncing`.
                    val detachResult = runCatching {
                        detachDocumentDeferred(
                            document,
                            keepalive = false,
                            skipPresenceClear = true,
                        ).await()
                    }.getOrElse { Result.failure(it) }
                    if (detachResult.isFailure) {
                        document.restoreLocalChanges(discardedChanges)
                        attachment.resyncing = false
                        return@withContext Result.failure(
                            detachResult.exceptionOrNull()
                                ?: YorkieException(ErrRefused, "resync detach failed"),
                        )
                    }

                    // S5: report the loss BEFORE re-attaching, so it is reported even
                    // if the re-attach below itself fails.
                    emitLocalChangesDropped(
                        document,
                        Document.Event.Reason.WriteDenied,
                        discardedChanges,
                    )

                    // S6: reanchor and re-attach under the captured options -- the
                    // detach above already left `attachments` without this key and
                    // `document` Detached, so this is an ordinary attach, not a special
                    // re-attach path.
                    document.resetForReanchor()
                    attachDocument(
                        document = document,
                        initialPresence = capturedPresence,
                        syncMode = capturedSyncMode,
                        schema = capturedSchemaKey,
                        disableGC = capturedDisableGC,
                        disablePresence = capturedDisablePresence,
                    ).await().getOrThrow()

                    // S7: the loop never actually stops on Android (`conditions` is
                    // bookkeeping only -- see runSyncLoop's own doc comment), but a
                    // prior non-retryable failure on this or another attachment may
                    // have left the flag at false; reset it so an observer reading it
                    // sees the loop as running again.
                    if (conditions[ClientCondition.SYNC_LOOP] == false) {
                        conditions[ClientCondition.SYNC_LOOP] = true
                    }

                    Result.success(discardedChanges.map { it.toDroppedChange() })
                }
            } finally {
                attachment.resyncing = false
            }
        }
    }

    /**
     * `attachChannel` attaches the given channel counter to this client.
     * It registers the channel locally; the server is notified by the first
     * RefreshChannel heartbeat, which creates the session and — for a client
     * that never called [activateAsync] — activates the client lazily.
     *
     * The returned [Deferred] completing only means local registration.
     * Server-side attach finishes asynchronously: observe
     * [ChannelEvent.Initialized]/[ChannelEvent.Changed] or [Channel.getSessionId]
     * for server state. Requires a Yorkie server >= 0.7.10.
     *
     * @param channel The channel counter to attach.
     * @param isRealtime If true (default), starts watching for channel changes in realtime.
     *                   If false, uses manual sync mode where you must call [syncAsync] to
     *                   refresh the channel count.
     */
    public fun attachChannel(
        channel: Channel,
        isRealtime: Boolean? = null,
    ): Deferred<OperationResult> {
        // Captured synchronously, before the attach is queued: the session it was requested in.
        val ownsSession = captureSession()
        return scope.async {
            val channelKey = channel.getKey()
            // Status stays Detached until the first refresh returns a real
            // session id, so the attachments map is the double-attach guard.
            checkYorkieError(
                channel.getStatus() == ResourceStatus.Detached &&
                    !attachments.containsKey(channelKey),
                YorkieException(ErrDocumentNotDetached, "$channelKey is not detached"),
            )

            if (isActive) {
                channel.setActor(requireClientId())
            }

            channel.mutex.withLock {
                // Waiting for the per-key mutex suspends: registering the channel on a client
                // torn down (or activated again) since this attach was requested would leave
                // an attachment nothing detaches. A local lifecycle cancellation, not a
                // connection error, so it never reaches recovery.
                if (!ownsSession()) {
                    throw YorkieException(
                        ErrClientNotActivated,
                        "$channelKey lost its session while attaching",
                    )
                }
                // A new channel after a COMPLETED teardown starts a fresh lazy lifecycle: the
                // `deactivating` flag a finished deactivate leaves behind (only `activateAsync`
                // clears it) would otherwise make this attach's sync loop exit at its first
                // tick, so the channel would never refresh. Mirrors JS `87a3802f9` (#1522),
                // `if (!isActive() && (id !== undefined || deactivating))` in `attach`'s task;
                // Android keeps no stored id once Deactivated, so `deactivating` is the only
                // leftover. `!isActive` does not prove the earlier deactivate's RPC finished
                // (an owned late error can tear the session down first), but that RPC's
                // completion only tears down the session it captured, so a session started
                // from here is never ended by it.
                if (!isActive && deactivating) {
                    deactivating = false
                    conditions[ClientCondition.SYNC_LOOP] = false
                }
                registerAttachment(
                    channelKey,
                    Attachment(
                        resource = channel,
                        resourceId = "",
                        syncMode = if (isRealtime != false) {
                            SyncMode.Realtime
                        } else {
                            SyncMode.Manual
                        },
                    ),
                )
            }
            // Lazy activation entry point: the loop's first tick performs the
            // first-call RefreshChannel. The watch loop is deferred to that
            // tick as well, because the Watch RPC needs the client id.
            runSyncLoop()
            SUCCESS
        }
    }

    /**
     * `detachChannel` detaches the given channel counter from this client.
     * Cleanup is local-only: heartbeats stop and the server reclaims the
     * session via TTL. No RPC is sent.
     */
    public fun detachChannel(channel: Channel): Deferred<OperationResult> {
        return scope.async {
            val channelKey = channel.getKey()
            // The key alone is not enough: another Channel of the same key (attached
            // again after this one was detached), or a Document, may hold it now, and
            // detaching through a stale object must not take that one down.
            val attachment = attachments[channelKey]?.takeIf { it.resource === channel }
                ?: throw YorkieException(
                    ErrDocumentNotAttached,
                    "$channelKey is not attached",
                )

            // Set before taking the mutex so an in-flight refresh resuming
            // from its network await drops its side effects instead of
            // resurrecting the session.
            attachment.detaching = true

            channel.mutex.withLock {
                // Clear the session id: the server-side session dies by TTL,
                // and a stale id on re-attach would force a guaranteed
                // ErrSessionNotFound round trip before recovery.
                channel.setSessionId(null)
                channel.applyStatus(ResourceStatus.Detached)
                channel.close()
                detachInternal(channelKey, attachment)
            }

            SUCCESS
        }
    }

    /**
     * `peekChannel` reads the current session count of a channel without creating
     * a session on the server. Use this when the caller only needs to display the
     * count (e.g. "N people writing") without contributing to it and without
     * receiving broadcasts.
     *
     * Unlike attaching, this does not occupy a session entry on the server, does
     * not generate heartbeat RPCs, and does not subscribe to channel events.
     * Polling is the caller's responsibility.
     *
     * @param channelKey The key of the channel to peek.
     * @return The current online session count of the channel.
     */
    public fun peekChannel(channelKey: String): Deferred<Result<Long>> {
        return scope.async {
            val request = peekChannelRequest {
                this.channelKey = channelKey
            }

            val ownsSession = captureSession()
            val response = service.peekChannel(
                request,
                channelKey.attachmentBasedRequestHeader,
            ).getOrElse {
                ensureActive()
                handleConnectException(it) { exception ->
                    if (errorCodeOf(exception) == ErrUnauthenticated.codeString) {
                        shouldRefreshToken = true
                    }
                    deactivateInternalIfOwned(ownsSession)
                }
                // peekChannel is a one-shot call site.
                return@async Result.failure(it.unwrapInjectorError())
            }

            Result.success(response.sessionCount)
        }
    }

    @Deprecated(
        "Renamed to attachChannel",
        replaceWith = ReplaceWith("attachChannel(channel, isRealtime)"),
    )
    public fun attachPresence(presence: Presence, isRealtime: Boolean? = null) =
        attachChannel(presence, isRealtime)

    @Deprecated(
        "Renamed to detachChannel",
        replaceWith = ReplaceWith("detachChannel(channel)"),
    )
    public fun detachPresence(presence: Presence) = detachChannel(presence)

    /**
     * Tears down [target], or the attachment [key] holds when [target] is `null`.
     *
     * The state kept by key belongs to whichever attachment the key holds. When a
     * caller tears down an attachment the key no longer holds (a same-key resource was
     * attached since), only that attachment's own resources go; the key's entry stays
     * with the newer one.
     */
    @VisibleForTesting
    internal suspend fun detachInternal(
        key: String,
        target: Attachment<out Attachable>? = null,
        drain: Boolean = true,
    ) {
        // NOTE: If no attachment is found, the resource has already been detached by
        // another routine.
        val attachment = target ?: attachments[key] ?: return
        val ownsKey = attachments[key] === attachment
        // Claim BEFORE the first suspension below (drainPersist): a document
        // that minted operations while attached takes the claim under the
        // CLIENT's actor (JS `this.actorID ?? this.id`) -- `applyStatus`
        // resets neither the document's actor nor its flags on detach on
        // Android (context §3.1), so a later never-synced document of the
        // same key must still be declined even though this one no longer
        // looks "detached-and-never-synced" to its own neverSynced check.
        // The keepalive detach path runs on GlobalScope + Dispatchers.IO
        // (NonCancellable), off this client's own dispatcher -- reissueClaims
        // is a ConcurrentHashMap for exactly that reason.
        if ((attachment.resource as? Document)?.hasMintedOperations() == true) {
            // Non-throwing fallback (mirrors JS `this.actorID ?? this.id`): the
            // keepalive detach path runs on GlobalScope off this client's own
            // dispatcher and can reach here AFTER deactivateInternal has already
            // flipped status away from Activated -- requireClientId() would throw
            // ErrClientNotActivated here, uncaught, on a cleanup path that must
            // not fail. Android has no stored id once Deactivated (unlike JS's
            // `this.id`), so the claim is skipped entirely rather than guessed.
            val reissueActor = actorId ?: (status.value as? Status.Activated)?.clientId
            if (reissueActor != null) {
                markReissueClaim(reissueActor, key)
            }
        }
        attachment.cancelWatchJob()
        // MEDIUM-1: drain this attachment's persist chain (bounded to 5s) BEFORE
        // clearing the local-change hook below — a write already registered in
        // persistQueues for an edit made just before detach/deactivate/remove
        // must not be silently dropped. Suspend is required for the drain;
        // every caller (detachDocument, syncInternal's Removed path,
        // deactivateInternal's inline forEach, removeDocument) already runs on
        // a suspend context.
        // [drain] is false only from deactivateInternal, which already ran one
        // bounded drainAllPersists() across every attachment before its loop
        // (spec 029 M3): draining again per-document here would re-serialize
        // the exact N*5s stacking that single drain exists to avoid.
        if (drain && attachment.persistsToStore) {
            (attachment.resource as? Document)?.let { drainPersist(storeKey(it.getKey())) }
        }
        // Clear the local-change hook and release the session lease here — the
        // single choke point for detachDocument, syncInternal's Removed path,
        // deactivateInternal, and removeDocument. Both are non-suspending so
        // the NonCancellable/GlobalScope keepalive paths cannot skip them.
        // Store removal is NOT done here:
        // detachInternal runs from deactivateInternal too, which must keep the
        // entry for the next session, so the three callers that DO want the
        // entry gone (detachDocument, removeDocument, the sync-Removed path)
        // call removeFromStore themselves, after this drain/clear/release.
        (attachment.resource as? Document)?.onLocalChange = null
        // No queue entry outlives its job — enqueueWrite's and
        // triggerAppend's completion cleanup drop a finished job while it is
        // still the tail, so a client that attaches and detaches many documents
        // never accumulates one entry per ever-attached document; a write still
        // running stays chained so a re-attach's first write waits behind it.
        attachment.sessionLockHandle?.release()
        attachment.sessionLockHandle = null
        if (ownsKey) {
            if (attachment.persistsToStore) {
                persistStates.remove(storeKey(key))
            }
            attachments.remove(key, attachment)
            mutexForAttachments.remove(key)
        }
        // Unconditional: this attachment is torn down whether or not the key still points
        // at it, so teardown must stop seeing it either way.
        liveAttachments.remove(attachment)
    }

    /**
     * Records [attachment] as the one [key] holds, and as live until [detachInternal]
     * tears it down.
     */
    private fun registerAttachment(key: String, attachment: Attachment<out Attachable>) {
        attachments[key] = attachment
        liveAttachments[attachment] = key
    }

    /**
     * Deactivates this [Client].
     *
     * With [DeactivateOptions.keepalive], the request runs outside this client's scope so it can
     * complete while the app is shutting down. `DeactivateClient` carries no change pack, and the
     * server refuses a detach that lands after it, so when any document holds unpushed
     * operations every document is detached first (carrying those operations) and
     * `DeactivateClient` is sent once the detaches have answered, or after at most 10 seconds,
     * whichever comes first. If the process dies inside that window, `DeactivateClient` is
     * never sent and the server's housekeeping deactivates the client later. A document whose
     * last push the server refused outright, and one the offline store holds durably, are left
     * out of the flush. With nothing to push, `DeactivateClient` goes out alone.
     *
     * @param deactivateOptions see [DeactivateOptions].
     */
    @OptIn(DelicateCoroutinesApi::class)
    public fun deactivateAsync(
        deactivateOptions: DeactivateOptions = DeactivateOptions(),
    ): Deferred<OperationResult> {
        if (!isActive) {
            // A channel-only client that never activated may still have a
            // running sync loop and attachments; tear them down locally so a
            // pending first-call refresh cannot activate the client after
            // deactivation. No RPC: the client has no server identity yet.
            if (attachments.isNotEmpty() || syncLoopJob?.isActive == true) {
                activationJob.cancelChildren()
                return scope.async {
                    deactivateInternal()
                    SUCCESS
                }
            }
            return CompletableDeferred(SUCCESS)
        }

        // Mark as deactivating synchronously, before the task is dispatched, so an
        // already-queued sync-loop iteration on the same dispatcher observes it and
        // stops before sending another RPC.
        deactivating = true
        // The session this deactivate was asked for. An owned late error can tear that
        // session down while the DeactivateClient RPC is pending, and a new one can start
        // before it returns; its completion must not end the new session (iOS #281).
        val ownsSession = captureSession()

        val task = suspend task@{
            // DeactivateClient carries no change pack, and a DetachDocument that lands after
            // it is refused: a keepalive deactivate sends the last local changes first.
            if (deactivateOptions.keepalive == true) {
                flushBeforeKeepaliveDeactivate()
                // A flushing detach's own failure can have ended this session already.
                if (!ownsSession()) {
                    deactivating = false
                    return@task SUCCESS
                }
            }
            activationJob.cancelChildren()
            try {
                service.deactivateClient(
                    request = deactivateClientRequest {
                        clientId = requireClientId()
                        deactivateOptions.synchronous?.let {
                            synchronous = it
                        }
                    },
                    headers = projectBasedRequestHeader,
                ).getOrThrow()

                deactivateInternalIfOwned(ownsSession)
                SUCCESS
            } catch (e: ConnectException) {
                // The DeactivateClient request's OWN auth-header injector rejecting is
                // wrapped by connect-kotlin as ConnectException(UNKNOWN,
                // AuthTokenInjectorException(...)) -- see AuthTokenInjectorException's own
                // doc -- which carries no Yorkie error code, so `errorCodeOf(e)` below is
                // empty and this would otherwise fall into the `else` branch's generic
                // UNKNOWN-is-retryable path, which never calls `deactivateInternal()`: the
                // client would stay Activated forever with the sync loop and watch streams
                // already cancelled above and nothing left running. Unwrap first and, when
                // found, deactivate locally and surface the injector's own error -- the same
                // "stop locally" contract the 401-probe branch below already honours for a
                // refresh that rejects.
                val injectorError = (e.cause as? AuthTokenInjectorException)?.cause
                if (injectorError != null) {
                    deactivateInternalIfOwned(ownsSession)
                    Result.failure(injectorError)
                } else {
                    val fetchAuthToken = options.fetchAuthToken
                    if (errorCodeOf(e) == ErrUnauthenticated.codeString && fetchAuthToken != null) {
                        // Port JS's deactivate contract: try the injector once more, as a
                        // ONE-SHOT refresh (always calls it, even mid-backoff), before
                        // deciding whether the client can stay active. This does not retry
                        // the deactivate RPC itself, only probes whether the token CAN be
                        // refreshed -- a success resets the shared backoff and caches the
                        // token for the next LOOP request (a one-shot call always
                        // re-invokes the injector itself, win or lose, so this does not mean
                        // a later one-shot call would reuse it). `task` is already a suspend
                        // context running on the client's single-thread dispatcher, so this
                        // calls the injector directly via `tokenSuspend` instead of blocking
                        // that dispatcher with `runBlocking` the way the interceptor (which
                        // runs on connect's own IO thread) does. `deactivating` stays true
                        // for the probe's duration, as in JS (`client.ts`'s `deactivate`
                        // resets it only once the probe settles) -- the `else` branch below
                        // resets it immediately instead, since it never probes anything.
                        try {
                            authTokenRefresher.tokenSuspend(isLoopRequest = false) {
                                fetchAuthToken.invoke(true)
                            }
                            deactivating = false
                            Result.failure(e)
                        } catch (refreshError: AuthTokenInjectorException) {
                            deactivateInternalIfOwned(ownsSession)
                            Result.failure(refreshError.unwrapInjectorError())
                        }
                    } else {
                        deactivating = false
                        handleConnectException(e) { exception ->
                            if (errorCodeOf(exception) == ErrUnauthenticated.codeString) {
                                shouldRefreshToken = true
                            }
                            deactivateInternalIfOwned(ownsSession)
                        }
                        Result.failure(e)
                    }
                }
            }
        }

        return if (deactivateOptions.keepalive == true) {
            GlobalScope.async(Dispatchers.IO) {
                withContext(NonCancellable) {
                    task()
                }
            }
        } else {
            scope.async { task() }
        }
    }

    /**
     * Sends the last local changes before a keepalive [deactivateAsync] asks the server to
     * deactivate. Ports the intent of JS `deactivateKeepalive` (`d906844c4`, #1572), adapted
     * to Android: nothing is torn down before the response here, so each document leaves
     * through the ordinary [detachDocumentDeferred] (its pack carries every unacked change)
     * and no "leaving" variant is needed.
     *
     * When a document holds pushed-nowhere OPERATIONS (presence-only changes do not count: the
     * server clears this client's presence on deactivation), every eligible document is
     * detached concurrently, dirty ones first, and the caller waits for them. Finding them and
     * waiting share one deadline, [keepaliveFlushTimeoutMs], and `DeactivateClient` is never
     * sent ahead of a detach within it. With nothing dirty it is a no-op and
     * `DeactivateClient` goes out alone, as before.
     *
     * Left out: a document whose last push the server refused outright (its detach would be
     * refused too; `DeactivateClient` detaches it server-side) and a document the offline
     * store holds durably (live, unpoisoned persist state): the store keeps the unpushed
     * changes for the next attach, and pushing them here would land them twice. Failures are
     * swallowed: the deactivate itself must still run.
     */
    private suspend fun flushBeforeKeepaliveDeactivate() {
        // One deadline covers the discovery (each `pendingChanges()` waits on its document's
        // dispatcher) and the detach waits. A flush that fails or runs out of time must never
        // keep DeactivateClient from being sent, so nothing escapes this function: the task
        // runs NonCancellable, so a CancellationException here is never the caller's.
        try {
            withTimeoutOrNull(keepaliveFlushTimeoutMs) { flushDirtyDocuments() }
        } catch (e: Throwable) {
            logDebug("DC", "keepalive flush failed: $e")
        }
    }

    private suspend fun flushDirtyDocuments() {
        val eligible = attachments.values.mapNotNull { attachment ->
            val document = attachment.resource as? Document ?: return@mapNotNull null
            val persisted = options.docStore != null &&
                persistStates[storeKey(document.getKey())]?.poisoned == false
            if (attachment.isPushRefused() || attachment.pushDenied || persisted ||
                attachment.resyncing
            ) {
                return@mapNotNull null
            }
            // One unreadable document (e.g. closed: its dispatcher rejects the read) must not
            // skip flushing the others. A cancellation of OUR deadline still propagates.
            // The read runs as a separate job: `withContext(dispatcher)` cannot be abandoned
            // while it waits behind a busy dispatcher, but awaiting a deferred can, so the
            // deadline holds even when a document's dispatcher is blocked.
            val pending = try {
                scope.async { runCatching { document.pendingChanges() } }.await().getOrThrow()
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                logDebug("DC", "keepalive flush skipped ${document.getKey()}: $e")
                return@mapNotNull null
            }
            Triple(document, attachment, pending)
        }
        val (dirty, clean) = eligible.partition { (_, _, pending) ->
            pending.any { it.hasOperations }
        }
        if (dirty.isEmpty()) {
            return
        }
        val detaches = (dirty + clean).mapNotNull { (document, attachment, pending) ->
            // The pending-changes read above suspends, so a resync may have started since.
            if (attachment.resyncing || attachments[document.getKey()] !== attachment) {
                return@mapNotNull null
            }
            try {
                detachDocumentDeferred(
                    document,
                    keepalive = true,
                    // A clear already queued as the LAST presence change is not minted twice.
                    skipPresenceClear = pending.lastOrNull { it.hasPresenceChange }
                        ?.presenceChange == PresenceChange.Clear,
                    // DeactivateClient is the teardown and must still be sent.
                    tearDownOnError = false,
                )
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                logDebug("DC", "keepalive flush detach of ${document.getKey()} failed: $e")
                null
            }
        }
        detaches.forEach {
            try {
                it.await().exceptionOrNull()?.let { failure ->
                    logDebug("DC", "keepalive flush detach failed: $failure")
                }
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                logDebug("DC", "keepalive flush detach failed: $e")
            }
        }
    }

    /**
     * Captures the session (activation) the caller belongs to.
     *
     * Work that suspends -- an attach, a sync, a detach, a Watch stream -- can resume on a
     * client that was deactivated meanwhile, or activated again under a new client id.
     * Recovery driven by the old session's errors, or state from its responses, would then
     * be applied to the new one. Call it before the request's first suspension point
     * (in particular before the per-key resource mutex is awaited). A request reads its
     * client id when it builds the RPC, which for a sync or a channel refresh is after that
     * mutex is taken; a teardown in that window makes the capture stale, so the race fails
     * safe: the late result is dropped rather than applied to the new session.
     *
     * A capture taken before a channel-only client activates (the first RefreshChannel
     * activates it lazily) holds no client id: it owns the session for as long as no
     * teardown happens. A capture that holds an id owns the session only while the client
     * is still activated under that same id.
     *
     * @return A predicate reporting whether the client is still in the captured session.
     */
    @VisibleForTesting
    internal fun captureSession(): () -> Boolean {
        val generation = sessionGeneration.get()
        val clientId = (status.value as? Status.Activated)?.clientId
        return {
            generation == sessionGeneration.get() &&
                (clientId == null || (status.value as? Status.Activated)?.clientId == clientId)
        }
    }

    /**
     * Deactivates the client when [ownsSession] still holds -- the error handlers of
     * requests that belonged to an earlier session must not tear down the live one.
     */
    private suspend fun deactivateInternalIfOwned(ownsSession: () -> Boolean) {
        if (ownsSession()) {
            deactivateInternal()
        }
    }

    private suspend fun deactivateInternal() {
        // Bumped first, before the drain suspends, so a late failure of a request that
        // belonged to this session is already stale when it arrives.
        sessionGeneration.incrementAndGet()
        // M3: one bounded drain across every attachment instead of detachInternal's
        // per-document 5s drain N times over (spec 029) — a client deactivating with
        // several store-backed documents used to block for up to N*5s serially.
        withTimeoutOrNull(5_000) { drainAllPersists() }
        // Walk every live attachment, not just the ones `attachments` still names: an
        // attachment a same-key attach evicted from the map is unreachable by key. The map
        // is folded in too so teardown stays complete even if an attachment ever reaches
        // it without being registered as live.
        val pending = LinkedHashMap<Attachment<out Attachable>, String>(liveAttachments)
        attachments.forEach { (key, attachment) -> pending.putIfAbsent(attachment, key) }
        pending.forEach { (attachment, key) ->
            detachInternal(key, attachment, drain = false)
            attachment.resource.applyStatus(ResourceStatus.Detached)
        }

        _status.emit(Status.Deactivated)
    }

    /**
     * Removes the given [document].
     */
    public fun removeDocument(document: Document): Deferred<OperationResult> {
        return scope.async {
            checkYorkieError(
                isActive,
                YorkieException(ErrClientNotActivated, "client is not active"),
            )
            val ownsSession = captureSession()
            val documentKey = document.getKey()
            // Captured before the lock, as JS does: the attachment this remove was asked for.
            val attachment = attachments[documentKey]
                ?: throw YorkieException(
                    ErrDocumentNotAttached,
                    "document($documentKey) is not attached",
                )

            document.mutex.withLock {
                // The wait can span a teardown (which drops the key's mutex) and a re-attach:
                // never send RemoveDocument for a session or attachment this remove did not
                // start from.
                if (!ownsSession() || attachments[documentKey] !== attachment) {
                    return@async SUCCESS
                }

                val response = sendWithPresenceBaseRetry(
                    document,
                    forceRemove = true,
                    ownsSession = ownsSession,
                ) { pack ->
                    service.removeDocument(
                        removeDocumentRequest {
                            clientId = requireClientId()
                            changePack = pack
                            documentId = attachment.resourceId
                        },
                        documentKey.attachmentBasedRequestHeader,
                    )
                }.getOrElse {
                    ensureActive()
                    requestTokenRefreshIfRefused(it)
                    // removeDocument is a one-shot call site.
                    return@async Result.failure(it.unwrapInjectorError())
                }
                // A late remove response must not touch a document teardown already
                // detached, or one attached again since.
                if (!ownsSession() || attachments[documentKey] !== attachment) {
                    return@async SUCCESS
                }
                val pack = response.changePack.toChangePack()
                document.applyChangePack(pack)
                detachInternal(documentKey)
                // The document is gone server-side.
                removeFromStore(documentKey)
            }
            SUCCESS
        }
    }

    /**
     * Makes the next request ask [Options.fetchAuthToken] for a fresh token if [error] is the
     * server refusing the current one. The injector's own error is not: no token was refused.
     */
    private fun requestTokenRefreshIfRefused(error: Throwable) {
        if (error is ConnectException &&
            error.unwrapInjectorError() === error &&
            errorCodeOf(error) == ErrUnauthenticated.codeString
        ) {
            shouldRefreshToken = true
        }
    }

    /**
     * Creates a revision snapshot for the given [document] with the given [label] and
     * optional [description]. The document must be attached to this client.
     */
    public fun createRevision(
        document: Document,
        label: String,
        description: String = "",
    ): Deferred<RevisionSummary> {
        return scope.async {
            checkYorkieError(
                isActive,
                YorkieException(ErrClientNotActivated, "client is not active"),
            )

            val documentKey = document.getKey()
            val attachment = attachments[documentKey]
                ?: throw YorkieException(
                    ErrDocumentNotAttached,
                    "document($documentKey) is not attached",
                )

            val request = createRevisionRequest {
                clientId = requireClientId()
                documentId = attachment.resourceId
                this.label = label
                this.description = description
            }
            val response = service.createRevision(
                request,
                documentKey.attachmentBasedRequestHeader,
            ).getOrElse {
                requestTokenRefreshIfRefused(it)
                throw it
            }

            if (!response.hasRevision()) {
                throw YorkieException(
                    YorkieException.Code.ErrInvalidArgument,
                    "revision is not returned",
                )
            }

            logDebug("CR", "c:\"${options.key}\" creates revision d:\"$documentKey\" l:\"$label\"")
            response.revision.toRevisionSummary()
        }
    }

    /**
     * Lists revisions for the given [document]. The document must be attached.
     *
     * @param pageSize maximum number of revisions to return (default 10).
     * @param offset number of revisions to skip for pagination (default 0).
     * @param isForward when true, returns oldest-first; false (default) returns newest-first.
     */
    public fun listRevisions(
        document: Document,
        pageSize: Int = 10,
        offset: Int = 0,
        isForward: Boolean = false,
    ): Deferred<List<RevisionSummary>> {
        return scope.async {
            checkYorkieError(
                isActive,
                YorkieException(ErrClientNotActivated, "client is not active"),
            )

            val documentKey = document.getKey()
            val attachment = attachments[documentKey]
                ?: throw YorkieException(
                    ErrDocumentNotAttached,
                    "document($documentKey) is not attached",
                )

            val request = listRevisionsRequest {
                clientId = requireClientId()
                documentId = attachment.resourceId
                this.pageSize = pageSize
                this.offset = offset
                this.isForward = isForward
            }
            val response = service.listRevisions(
                request,
                documentKey.attachmentBasedRequestHeader,
            ).getOrElse {
                requestTokenRefreshIfRefused(it)
                throw it
            }

            logDebug(
                "LR",
                "c:\"${options.key}\" lists revisions d:\"$documentKey\"" +
                    " count:${response.revisionsCount}",
            )
            response.revisionsList.map { it.toRevisionSummary() }
        }
    }

    /**
     * Retrieves the revision identified by [revisionId] for the given [document],
     * including its full snapshot. The document must be attached to this client.
     */
    public fun getRevision(document: Document, revisionId: String): Deferred<RevisionSummary> {
        return scope.async {
            checkYorkieError(
                isActive,
                YorkieException(ErrClientNotActivated, "client is not active"),
            )

            val documentKey = document.getKey()
            val attachment = attachments[documentKey]
                ?: throw YorkieException(
                    ErrDocumentNotAttached,
                    "document($documentKey) is not attached",
                )

            val request = getRevisionRequest {
                clientId = requireClientId()
                documentId = attachment.resourceId
                this.revisionId = revisionId
            }
            val response = service.getRevision(
                request,
                documentKey.attachmentBasedRequestHeader,
            ).getOrElse {
                requestTokenRefreshIfRefused(it)
                throw it
            }

            if (!response.hasRevision()) {
                throw YorkieException(
                    YorkieException.Code.ErrInvalidArgument,
                    "revision is not returned",
                )
            }

            logDebug(
                "GR",
                "c:\"${options.key}\" gets revision d:\"$documentKey\" r:\"$revisionId\"",
            )
            response.revision.toRevisionSummary()
        }
    }

    /**
     * Restores the given [document] to the state captured by the revision with [revisionId].
     * The document must be attached to this client.
     */
    public fun restoreRevision(document: Document, revisionId: String): Deferred<OperationResult> {
        return scope.async {
            checkYorkieError(
                isActive,
                YorkieException(ErrClientNotActivated, "client is not active"),
            )

            val documentKey = document.getKey()
            val attachment = attachments[documentKey]
                ?: throw YorkieException(
                    ErrDocumentNotAttached,
                    "document($documentKey) is not attached",
                )

            val request = restoreRevisionRequest {
                clientId = requireClientId()
                documentId = attachment.resourceId
                this.revisionId = revisionId
            }
            service.restoreRevision(
                request,
                documentKey.attachmentBasedRequestHeader,
            ).getOrElse {
                requestTokenRefreshIfRefused(it)
                throw it
            }

            logDebug(
                "RR",
                "c:\"${options.key}\" restores revision d:\"$documentKey\" r:\"$revisionId\"",
            )
            SUCCESS
        }
    }

    public fun broadcast(
        key: String,
        topic: String,
        payload: String,
        options: Document.BroadcastOptions = Document.BroadcastOptions(),
    ): Deferred<OperationResult> {
        val maxRetries = options.maxRetries
        val maxBackoff = BROADCAST_MAX_BACK_OFF
        var retryCount = 0

        fun exponentialBackoff(retryCount: Int): Long {
            return minOf(
                BROADCAST_INITIAL_RETRY_INTERVAL * (2.0.pow(retryCount.toDouble())).toLong(),
                maxBackoff,
            )
        }

        suspend fun doLoop(): OperationResult {
            checkYorkieError(
                isActive,
                YorkieException(ErrClientNotActivated, "client is not active"),
            )

            val attachment = attachments[key] ?: throw YorkieException(
                ErrDocumentNotAttached,
                "$key is not attached",
            )
            val clientID = requireClientId()

            val request = broadcastRequest {
                clientId = clientID
                channelKey = key
                this.topic = topic
                this.payload = ByteString.copyFromUtf8(payload)
            }

            while (retryCount <= maxRetries) {
                try {
                    // The first try (retryCount == 0) is a ONE-SHOT call site -- it calls
                    // the injector even mid-backoff; every retry after it is a LOOP call,
                    // marked so the interceptor reuses the cached token.
                    val headers = key.attachmentBasedRequestHeader.let {
                        if (retryCount > 0) it + loopRetryHeader else it
                    }
                    service.broadcast(
                        request,
                        headers,
                    ).getOrElse {
                        throw it
                    }
                    return SUCCESS
                } catch (err: Exception) {
                    val unwrapped = err.unwrapInjectorError()
                    if (unwrapped !== err) {
                        // The first try's injector rejection fails the broadcast
                        // immediately, unretried -- JS `0306c4b5` case 14: a one-shot
                        // refresh failure throws directly, it does not enter the retry
                        // loop at all.
                        throw unwrapped
                    }
                    var is401 = false
                    if (err is ConnectException &&
                        errorCodeOf(err) == ErrUnauthenticated.codeString
                    ) {
                        is401 = true
                        shouldRefreshToken = true
                        if (attachment.resource is Document) {
                            attachment.resource.publish(
                                event = AuthError(
                                    errorMetadataOf(err)?.get("reason") ?: "AuthError",
                                    Document.Event.AuthError.AuthErrorMethod.Broadcast,
                                ),
                            )
                        }
                    }
                    retryCount++
                    if (retryCount > maxRetries) {
                        logError(
                            "BROADCAST",
                            "Exceeded maximum retry attempts for topic $topic",
                        )
                        throw err
                    }

                    val retryInterval = authTokenRefresher.loopRetryDelayMs(
                        exponentialBackoff(retryCount - 1),
                        is401,
                    )
                    logError(
                        "BROADCAST",
                        "Retry attempt $retryCount/$maxRetries " +
                            "for topic $topic after $retryInterval ms",
                    )
                    delay(retryInterval)
                }
            }
            throw Exception("Unexpected error during broadcast")
        }

        return scope.async {
            doLoop()
        }
    }

    public fun requireClientId(): String {
        if (status.value is Status.Deactivated) {
            throw YorkieException(ErrClientNotActivated, "client is not active")
        }
        return (status.value as Status.Activated).clientId
    }

    /**
     * The stable actor stamped into this client's document changes, or null while deactivated.
     * Equal to [requireClientId] against a pre-0.7.20 server, which never sends `actor_id`.
     */
    public val actorId: String?
        get() = (status.value as? Status.Activated)?.actorId

    /**
     * Returns the stable actor stamped into this client's document changes, throwing if the
     * client is not active. See [actorId].
     */
    public fun requireActorId(): String {
        if (status.value is Status.Deactivated) {
            throw YorkieException(ErrClientNotActivated, "client is not active")
        }
        return (status.value as Status.Activated).actorId
    }

    /**
     * Changes the sync mode of the [document].
     */
    public fun changeSyncMode(document: Document, syncMode: SyncMode) {
        checkYorkieError(isActive, YorkieException(ErrClientNotActivated, "client is not active"))

        val attachment = attachments[document.getKey()]
            ?: throw YorkieException(
                ErrDocumentNotAttached,
                "document(${document.getKey()}) is not attached",
            )

        val prevSyncMode = attachment.syncMode
        if (prevSyncMode == syncMode) {
            return
        }

        attachment.syncMode = syncMode

        // Manual and Polling are stream-less: no watch stream. The global sync
        // loop still drives Polling push-pull. Mirrors JS SDK PR #1243.
        if (syncMode == SyncMode.Manual || syncMode == SyncMode.Polling) {
            attachment.cancelWatchJob()
            return
        }

        if (syncMode == SyncMode.Realtime) {
            attachment.changeEventReceived = true
        }

        // Restart the watch stream only when leaving a stream-less mode.
        if (prevSyncMode == SyncMode.Manual || prevSyncMode == SyncMode.Polling) {
            runWatchLoop(document.getKey())
        }
    }

    private suspend fun handleDocumentAuthenticationError(
        exception: Throwable?,
        document: Document,
        method: AuthError.AuthErrorMethod,
    ): Boolean {
        return handleConnectException(exception as? ConnectException) { connectException ->
            if (errorCodeOf(connectException) == ErrUnauthenticated.codeString) {
                shouldRefreshToken = true
                document.publish(
                    AuthError(
                        errorMetadataOf(connectException)?.get("reason") ?: "AuthError",
                        method,
                    ),
                )
            }
        }
    }

    /**
     * Closes this [Client] locally: releases its dispatcher and HTTP resources. This is an
     * abrupt teardown — it sends no detach/deactivate RPC and releases no session lease.
     * [detachDocument]/[deactivateAsync] before [close] remains the durable, server-acked path.
     *
     * An abrupt [close] still drains any in-flight/chained persist write, bounded to 5s, before
     * cancelling the client scope (spec 025 MEDIUM-1): Kotlin's structured-concurrency
     * cancellation is not JS promise semantics — a `store.save` for the last local edit is not
     * automatically awaited — so without this drain an edit made just before [close] could be
     * silently dropped. This 5s wait is a bounded OBSERVATION window, not the write's own
     * deadline: [enqueuePersist] runs the actual write on [Dispatchers.IO] (round 5 amendment), so
     * a write slower than 5s still completes on its own after [close] returns — it is just no
     * longer awaited by this call. Cancelling the client [scope] and closing the client's own
     * single-thread [dispatcher] below does not affect that write, because it never depended on
     * either.
     *
     * The drain runs only when [Options.docStore] is configured, so a client without a store
     * keeps the previous non-blocking [close]. With a store, [close] blocks the calling thread
     * for up to 5s: call it from a background thread or coroutine, not from a UI lifecycle
     * callback.
     */
    override fun close() {
        if (options.docStore != null) {
            runBlocking { withTimeoutOrNull(5_000) { drainAllPersists() } }
        }
        scope.cancel()
        (dispatcher as? Closeable)?.close()
        unaryClient.dispatcher.executorService.shutdown()
        streamClient.dispatcher.executorService.shutdown()
    }

    private data class SyncResult(
        val attachment: Attachment<out Attachable>,
        val result: OperationResult,
    )

    /**
     * Represents the status of the client.
     */
    public sealed interface Status {
        /**
         * Means that the client is activated. If the client is activated,
         * all [Document]s of the client are ready to be used.
         *
         * @property clientId The per-session id used for RPC row lookups (activate/deactivate,
         * attach/detach requests). Never used to key document changes.
         * @property actorId The stable actor stamped into document changes and declared on the
         * document watch stream. Equal to [clientId] against a pre-0.7.20 server, which never
         * sends `actor_id` (see [Client.activateAsync]).
         */
        public class Activated internal constructor(
            public val clientId: String,
            public val actorId: String = clientId,
        ) : Status

        /**
         * Means that the client is not activated. It is the initial status of the client.
         * If the client is deactivated, all [Document]s of the client are also not used.
         */
        public data object Deactivated : Status
    }

    /**
     * [SyncMode] defines synchronization modes for the PushPullChanges API.
     */
    public enum class SyncMode(val needRealTimeSync: Boolean) {
        Realtime(true),

        /**
         * `RealtimePushOnly` indicates that only local changes are automatically pushed.
         *
         * The reply to a push-only request is taken as a push ack only: its client-seq
         * acknowledgement and pack metadata, never remote state and never its version
         * vector. Garbage-collecting with that vector would purge tombstones that the
         * remote changes this document has not pulled yet may anchor on, leaving them
         * unapplicable once it resumes pulling (JS SDK `client.ts` `b34118b4`,
         * yorkie-js-sdk#1393).
         */
        RealtimePushOnly(true),
        RealtimeSyncOff(false),

        /**
         * [Polling] runs the sync loop without opening a watch stream: local
         * changes are pushed and remote changes pulled on a fixed interval
         * ([Options.documentPollInterval]). Suited to low-frequency updates;
         * use [Realtime] for collaborative editing. Mirrors JS SDK PR #1243.
         */
        Polling(false),
        Manual(false),
    }

    /**
     * User-settable options used when defining [Client].
     */
    public data class Options(
        /**
         * Client key used to identify the client. If not set, a random key is generated —
         * [generateClientKey], freshly minted per [Client] instance, so it differs on every
         * launch.
         *
         * **Offline persistence requires a stable key**: the server derives the actor stamped
         * into every change from the project and this key, and it also scopes the [docStore]
         * keys (`apiKey/clientKey/docKey`, [Client.storeKey]). A new key therefore does not
         * address the previous launch's entries at all — the restore finds nothing, the
         * un-pushed edits are lost *silently* (no actor-mismatch diagnostic fires: that guard in
         * [Document.restoreFromBytes] only fires when the *same* store key is reached under a
         * different actor, which a fresh key by definition never does), and the previous
         * namespace is orphaned. [DocStore] exposes no enumeration or prune, so nothing can
         * reclaim those entries afterwards — a durable backend grows without bound, one dead
         * namespace per launch.
         *
         * An app setting [docStore] must therefore pass a key it persists itself and reuses on
         * the next launch. Make it an **opaque random value the app mints once** — a
         * `UUID.randomUUID()` kept in local storage, say — scoped to the signed-in user and
         * cleared on sign-out. Do **not** derive it from a user id, a device id, an email, or
         * anything else guessable or shared:
         * - The key is an identifier, not a credential. It is sent verbatim in the activate
         *   request and nothing proves the caller owns it, so a guessable key lets another
         *   client of the same project activate under the same derived actor and attribute
         *   changes to it.
         * - A key shared between users of one device gives them one store namespace:
         *   [attachDocument] loads and rehydrates the persisted bytes locally before the attach
         *   RPC, so the previous user's document content and un-pushed edits would surface in
         *   the next user's session ahead of any server authorization.
         *
         * Ported from JS `client.ts`'s rewritten `ClientOptions.key` JSDoc (`3b9c668c`/#1402).
         */
        public val key: String = generateClientKey(),
        /**
         * API key of the project used to identify the project.
         */
        public val apiKey: String? = null,
        /**
         * `metadata` is the metadata of the client. It is used to store additional
         * information about the client.
         */
        public val metadata: Map<String, String> = emptyMap(),
        /**
         * `fetchAuthToken` provides a token for the auth webhook. Called with `shouldRefresh
         * = true` after the server answers a request with `ErrUnauthenticated`, asking for a
         * fresh token rather than a cached one; `false` otherwise.
         *
         * If this throws, [Client] ports yorkie-js-sdk's `0306c4b5` (#1513) contract onto its
         * own per-request interceptor model instead of calling this on every request
         * un-gated:
         * - a LOOP call (the sync loop, a document/channel Watch stream, a `broadcast`
         *   retry) does NOT call this again until the backoff below elapses; it resends with
         *   whichever token this last returned successfully (none, if it never has), and the
         *   affected attachment is held from its next sync-loop tick for up to 5 seconds
         *   past that point rather than retried on every tick;
         * - a ONE-SHOT call ([activateAsync], [deactivateAsync], [attachDocument],
         *   [detachDocument], [removeDocument], [syncAsync], [peekChannel], a `broadcast`'s
         *   first try) calls this on every attempt, even mid-backoff, and on a rejection
         *   fails with the exception THIS function threw (not a transport wrapper around it).
         * - the backoff after a rejection starts at 1 second and doubles per consecutive
         *   failure (1s, 2s, 4s, ... ) up to a 30-second cap, with +/-20% jitter applied each
         *   time; it resets to 1 second on the next successful call and whenever this
         *   [Client] (re)activates.
         */
        public val fetchAuthToken: (suspend (shouldRefresh: Boolean) -> String)? = null,
        /**
         * Duration of the sync loop.
         * After each sync loop, the client waits for the duration to next sync.
         * The default value is `50`(ms).
         */
        public val syncLoopDuration: Duration = 50.milliseconds,
        /**
         * Delay of the reconnect stream.
         * If the stream is disconnected, the client waits for the delay to reconnect the stream.
         * The default value is `1000`(ms).
         */
        public val reconnectStreamDelay: Duration = 1_000.milliseconds,
        /**
         * `channelHeartbeatInterval` is the interval of the channel heartbeat.
         * The client sends a heartbeat to the server to refresh the channel TTL.
         * Applies to both Realtime and Manual/Polling channels.
         * The default value is `5000`(ms) — TTL/3 for the server's 15s
         * ChannelSessionTTL. Mirrors JS SDK v0.7.10.
         */
        public val channelHeartbeatInterval: Duration = 5_000.milliseconds,
        /**
         * `documentPollInterval` is the push-pull interval for documents attached
         * with [SyncMode.Polling]. Unused in other sync modes.
         * The default value is `3000`(ms). Mirrors JS SDK PR #1243.
         */
        public val documentPollInterval: Duration = 3_000.milliseconds,
        /**
         * `watchFallbackDelay` is how long a realtime document's watch stream may stay
         * silent (no frame of any kind received) before that attachment starts pulling
         * on every sync-loop tick (throttled to [documentPollInterval]) as if it were
         * `Polling` — i.e. degrades toward polling semantics per-attachment until a
         * watch frame arrives again. This bounds staleness instead of the permanent
         * pull starvation a silently-dead watch stream otherwise causes (a dead watch
         * stream never flips `changeEventReceived`, so pull would never re-engage on
         * its own — see #351).
         *
         * Default is `10000`(ms), ON: healthy realtime streams deliver far more often
         * than every 10s, so this default avoids false engagement on a healthy-but-quiet
         * stream while bounding staleness to roughly `watchFallbackDelay +
         * documentPollInterval`; 10s is also comfortably under the server's 15s
         * ChannelSessionTTL, keeping recovery within a single session lifetime.
         *
         * Set to `Duration.INFINITE` to disable fallback entirely (a silent watch
         * stream then starves pull forever, matching pre-fallback behavior).
         *
         * Note: the fallback targets HALF-OPEN silence (stream object alive but
         * delivering nothing — the shape that never triggers the reconnect loop).
         * It runs inside the client's own sync loop, so it cannot help with hard
         * outages where that loop itself stops; those surface as RPC errors through
         * the existing retry/backoff path instead.
         */
        public val watchFallbackDelay: Duration = 10_000.milliseconds,
        /**
         * Backing store for offline local persistence. When set, [attachDocument] resumes a
         * previously [Document.toBytes]-persisted envelope before contacting the server, and the
         * document is persisted again on every local change, local presence change, and
         * successful sync. Unset (the default) disables persistence entirely — no load, no lease,
         * no writes.
         *
         * You **must** also set [key] to an opaque random value the app mints once and reuses
         * across launches. Both the store keys and the actor the recovery is keyed by are derived
         * from it, and the default is a fresh random key per [Client], so leaving it unset means
         * every restart silently loses every un-pushed change and orphans the previous launch's
         * entries. This cannot be defaulted correctly — only the app knows what identity should
         * outlive the process — so the constructor warns rather than guessing (`init {}`).
         * See [key] for why the value must not be a user id, a device id, or anything else
         * guessable or shared between users of one device.
         *
         * Ported from JS `client.ts`'s `store` option (`2291bf67`/#1338); the `key`-pairing
         * requirement and the constructor warning are from the rewritten JSDoc (`3b9c668c`/#1402).
         */
        public val docStore: DocStore? = null,
        /**
         * Single-active-session guard used when [docStore] is set, to prevent two sessions from
         * concurrently resuming the same persisted document under the same stable actor (which
         * would mint colliding `clientSeq` values and silently lose edits). Defaults to
         * [NoopSessionLock]: unlike a browser with multiple tabs, an Android app is one process
         * per store by default, so the hazard this guards against is reachable only when [docStore]
         * is itself shared across processes. Ignored when [docStore] is unset. Ported from JS
         * `client.ts`'s `sessionLock` option; JS's browser-only `deactivateOnUnload` auto-default
         * has no Android analog (no page-unload event) and is not ported.
         */
        public val sessionLock: SessionLock = NoopSessionLock,
        /**
         * `watchHeartbeatInterval` is the interval at which the client asks the server to send
         * a heartbeat on an idle Watch stream, so that a half-open stream is noticed and
         * reconnected (`watchIdleTimeoutMs`, `c69e6bda`/#1472). It is a request, not a setting:
         * the server clamps it to its own bounds and the client times a silent stream out at
         * three times the interval the server actually settles on and advertises back on the
         * init frame. A non-positive value asks for no heartbeats, which also leaves the stream
         * without an idle timeout. The default value is `20000`(ms).
         *
         * Unlike [channelHeartbeatInterval], which is how often the client sends a channel
         * refresh to keep a channel session alive, this is how often the server writes to the
         * client's own Watch stream.
         *
         * **Note:** [Options] is a `data class` without `@JvmOverloads`, so adding this trailing
         * parameter keeps Kotlin source compatibility but changes the generated constructor and
         * `copy` signatures for Java callers.
         *
         * Ported from JS `client.ts`'s `watchHeartbeatInterval` option (`c1a03877`/#1483).
         */
        public val watchHeartbeatInterval: Duration = 20_000.milliseconds,
    ) {
        @Deprecated(
            "Renamed to channelHeartbeatInterval",
            replaceWith = ReplaceWith("channelHeartbeatInterval"),
        )
        public val presenceHeartbeatInterval: Duration get() = channelHeartbeatInterval
    }

    /**
     * `DeactivateOptions` are user-settable options used when deactivating clients.
     */
    public data class DeactivateOptions(
        /**
         * `keepalive` makes the deactivation outlive this client's own scope, so it can
         * complete while the app is shutting down. If a document holds unpushed operations,
         * they are sent first by detaching the documents, and `DeactivateClient` waits for
         * those detaches for up to 10 seconds; process death in that window means
         * `DeactivateClient` is not sent and the server's housekeeping cleans up the client.
         */
        val keepalive: Boolean? = null,

        /**
         * `synchronous` is used to enable the synchronous option when deactivating.
         * If true, the server will wait for all pending operations to complete
         * before deactivating.
         */
        val synchronous: Boolean? = null,
    )

    /**
     * [ClientCondition] represents the condition of the client.
     */
    public enum class ClientCondition {
        /**
         * Key of the sync loop condition.
         */
        SYNC_LOOP,

        /**
         * Key of the watch loop condition.
         */
        WATCH_LOOP,
    }

    companion object {
        // JS v0.7.26's `retrySyncLoopDelay` default (`client.ts` ~L587, read via
        // `loopRetryDelay(err, this.retrySyncLoopDelay)` at ~L3446) -- the floor every
        // loop-401 hold must wait at least this long, so an unset or just-reset refresh
        // backoff does not collapse the hold to zero. Kept private/hardcoded, not exposed
        // as a public `Client.Options` field.
        private const val RETRY_SYNC_LOOP_DELAY_MS = 1_000L

        /** Bounds the wait on a keepalive deactivate's flushing detaches (JS 10s, #1572). */
        private const val KEEPALIVE_FLUSH_TIMEOUT_MS = 10_000L

        private const val BROADCAST_MAX_BACK_OFF = 20_000L
        private const val BROADCAST_INITIAL_RETRY_INTERVAL = 1_000

        // 24 lowercase hex characters — the shape ActorID.toActorID()/toByteString()
        // decode (12 bytes). Guards a server-supplied activate_client_response.actor_id
        // before it is stamped into document changes.
        private val ActorIdRegex = Regex("[0-9a-f]{24}")
    }
}

/**
 * How long (ms) a Watch stream may stay silent before it is treated as idle and reconnected,
 * given the server's advertised [heartbeatIntervalMs] (`WatchInitialization.heartbeat_interval_ms`,
 * read once per stream connection, after its init frame). `<= 0` means the server advertises no
 * heartbeat at all -- `0` here keeps today's fixed `streamTimeout` behaviour (an older server, or
 * one this client asked to send none, #1483). Otherwise three missed heartbeats, clamped to
 * [1 second, 24 hours] the same way a single dropped frame does not misreport idle but an
 * actually-dead stream is not left waiting a full day. Pure and top-level so it is directly
 * unit-testable without a [Client] instance. Ported verbatim from yorkie-js-sdk
 * `watchIdleTimeout` (`c69e6bda`, #1472).
 */
internal fun watchIdleTimeoutMs(heartbeatIntervalMs: Long): Long {
    if (heartbeatIntervalMs <= 0) {
        return 0
    }
    // CJ-LOW-1 (round 4 fix): clamp BEFORE multiplying by 3 -- for an advertised
    // interval past Long.MAX_VALUE / 3 (~3.07e18), the raw multiply wraps negative and
    // coerceIn pins the result to the 1s floor instead of the intended 24h cap (JS
    // multiplies in doubles, which does not overflow, and clamps the same way). No
    // conforming server advertises anything near this; clamping the input to the cap
    // divided by 3 up front makes the multiply itself incapable of overflowing.
    return (minOf(heartbeatIntervalMs, 28_800_000L) * 3).coerceIn(1_000L, 86_400_000L)
}

/**
 * The largest value this client will ever ask for on
 * [Client.Options.watchHeartbeatInterval] -- `2^53 - 1`, the largest integer a JS/TS `number`
 * (and so the JS/iOS SDKs' own cap) represents exactly. Sending the raw millisecond count past
 * this would still fit an `int64` on the wire but would no longer round-trip through a JS peer
 * reading the same field, so the cap is shared across SDKs rather than the wire type's own
 * range.
 */
private const val MAX_HEARTBEAT_INTERVAL_MS = 9_007_199_254_740_991L

/**
 * Converts [Client.Options.watchHeartbeatInterval] to the `WatchRequest.heartbeat_interval_ms`
 * wire value sent on both the document and the channel Watch request. A non-positive [interval]
 * asks for no heartbeats (`0`); a positive sub-millisecond remainder rounds UP rather than
 * truncating, since [Duration.inWholeMilliseconds] truncates and a truncated-to-zero tiny
 * interval would silently opt the stream out instead of letting the server clamp it to its own
 * minimum; [Duration.INFINITE] (and anything at or past [MAX_HEARTBEAT_INTERVAL_MS]) saturates
 * at that cap so the request can never fail to serialize. Pure and top-level so it is directly
 * unit-testable without a [Client] instance. Ported from yorkie-js-sdk `toHeartbeatIntervalMs`
 * (`c1a03877`, #1483).
 */
internal fun toHeartbeatIntervalMs(interval: Duration): Long {
    if (interval <= Duration.ZERO) {
        return 0
    }
    val milliseconds = ceil(interval.toDouble(DurationUnit.MILLISECONDS))
    if (milliseconds.isInfinite() || milliseconds >= MAX_HEARTBEAT_INTERVAL_MS.toDouble()) {
        return MAX_HEARTBEAT_INTERVAL_MS
    }
    return milliseconds.toLong()
}
