package com.revenurat.kit

import java.time.OffsetDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

private const val QUEUE = "revenurat.queue"
private const val CACHE = "revenurat.cache"
private const val REPORTED = "revenurat.reported"
private const val REFUSED = "revenurat.refused"
private const val PLAY = "play_store"
private const val KEPT_KEYS = 500
private const val GRACE_MS = 3 * 24 * 3_600_000L
private const val REFRESH_AFTER_MS = 5 * 60_000L
private val RETRY_DELAYS = longArrayOf(0, 600, 2_400, 6_000)
private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)

internal val Enum<*>.wire: String get() = name.lowercase()

/** A purchase the store charged that RevenuRat hasn't settled. Never dropped otherwise: that loses a paid purchase. */
@Serializable
internal data class QueueEntry(
    /** Play's purchase token: the dedup key and the proof. */
    val token: String,
    val productId: String,
    val type: ProductType,
    /** The stamp, else the account current at delivery; null waits for one. */
    val account: String?,
    val firstSeenAt: Long,
    val attempts: Int = 0,
    val offer: String = "none",
    val queuedReported: Boolean = false,
)

@Serializable
internal data class CacheSlot(val accountId: String?, val entitlements: Map<String, Entitlement>, val savedAt: Long)

private class Base(val entitlements: Map<String, Entitlement>, val source: StateSource, val at: Long)

private class Waiting(val productId: String, val offer: String) {
    val update = CompletableDeferred<StoreUpdate>()
}

/**
 * The kit (docs/kit-contract.md in the RevenuRat repo). Android apps get one from
 * `RevenuRat.configure`; this core is pure Kotlin so the contract is tested on the JVM.
 *
 * All mutable state is confined to [scope], which must run one coroutine at a time
 * (`limitedParallelism(1)`): like the JS kit's event loop, calls interleave only where they suspend.
 */
class RevenuRatKit internal constructor(
    private val config: Config,
    /** Null = the stub (§12): Play Billing is never touched. */
    private val store: Store?,
    private val storage: KitStorage,
    private val scope: CoroutineScope,
    http: HttpTransport,
    private val clock: () -> Long,
) {
    constructor(config: Config, store: Store?, storage: KitStorage, scope: CoroutineScope) :
        this(config, store, storage, scope, OkHttpTransport(), System::currentTimeMillis)

    private val api: RevenuRatApi? = when (config.verification) {
        Verification.REVENURAT -> {
            require(config.apiKey?.startsWith("pk_") == true && config.baseUrl != null) { "RevenuRat mode needs a pk_ apiKey and a baseUrl" }
            RevenuRatApi(config.baseUrl, config.apiKey, http)
        }
        Verification.NONE -> {
            require(config.products.none { it.type == ProductType.CONSUMABLE }) { "consumables need RevenuRat and a recoverable account (D4)" }
            null
        }
    }
    private val confined = scope.coroutineContext.minusKey(Job)
    private val products = config.products.associateBy { it.id }

    private val _state = MutableStateFlow(KitState())

    /** getState() / onChange(): emits only when something changed. */
    val state: StateFlow<KitState> = _state.asStateFlow()

    private val _purchases = MutableSharedFlow<PurchaseEvent>(extraBufferCapacity = 64)

    /** onPurchase(): Ask-to-Buy style approvals, purchases from other devices, queued ones once recorded. */
    val purchases: SharedFlow<PurchaseEvent> = _purchases.asSharedFlow()

    private val loaded = CompletableDeferred<Unit>()
    private val started = CompletableDeferred<Unit>()
    private var accountSet = api == null // device-only: setAccount is optional
    private var account: String? = null
    private var base: Base? = null
    /** [base] is a live answer and the last request got one; otherwise the cache rules apply (§7). */
    private var fresh = false
    private var cache: CacheSlot? = null
    private var queue = listOf<QueueEntry>()
    private var reported = ArrayDeque<String>()
    /** Tokens RevenuRat definitively refused: Play still lists them unacknowledged until it refunds (3 days). */
    private var refused = ArrayDeque<String>()
    private var storeProducts = mapOf<String, StoreProduct>()
    private var storePurchases = listOf<StorePurchase>()
    private var ownedElsewhere = listOf<String>()
    private val submissions = mutableMapOf<String, Deferred<PurchaseResult>>()
    private val sending = Mutex()
    private var waiting: Waiting? = null
    private var busy = false
    private var restoring = 0
    private var requestSeq = 0L
    private var appliedSeq = 0L
    private var refreshOnForeground = false
    private var fetchedThisForeground = false

    init {
        store?.setListener { update -> scope.launch { onStoreUpdate(update) } }
        scope.launch { start() }
    }

    // region Public API

    /** Throws [IllegalArgumentException] `invalid_account` for anything but a UUID. Null = signed out. */
    fun setAccount(accountId: String?) {
        require(accountId == null || UUID.matches(accountId)) { "invalid_account" }
        val id = accountId?.lowercase()
        scope.launch { switchAccount(id) }
    }

    suspend fun getProducts(): ProductsResult = withContext(confined) {
        val answered = fetchStore()
        val list = config.products.mapNotNull { storeProducts[it.id]?.toProduct(it) ?: it.fallbackProduct() }
        val fromStore = list.count { it.fromStore }
        val source = when {
            fromStore == config.products.size -> ProductsSource.STORE
            fromStore < list.size -> ProductsSource.FALLBACK
            fromStore == 0 -> ProductsSource.NONE
            else -> ProductsSource.STORE
        }
        val error = if (answered) null else KitError.STORE_UNAVAILABLE
        track("iap_products_loaded", "source" to source.wire, "count" to list.size, "error" to error?.wire)
        ProductsResult(list, source, error)
    }

    /** [offerId]: a Play offer; default free trial, else discount, else the base plan. */
    suspend fun purchase(productId: String, offerId: String? = null): PurchaseResult = withContext(confined) {
        purchaseFlow(productId, offerId).also {
            if (it is PurchaseResult.Failed) {
                track("iap_purchase_failed", "product_id" to productId, "error" to it.error.wire, "store_code" to it.storeCode)
            }
        }
    }

    suspend fun restore(mode: RestoreMode): RestoreResult = withContext(confined) {
        val refusal = when {
            store == null -> KitError.STORE_UNAVAILABLE
            api != null && account == null -> KitError.NO_ACCOUNT
            mode == RestoreMode.EXPLICIT && busy -> KitError.BUSY
            else -> null
        }
        when {
            refusal != null -> RestoreResult.Failed(refusal).also { trackRestore(mode, it) }
            mode == RestoreMode.AUTO -> restoreFlow(mode)
            else -> {
                busy = true
                try {
                    restoreFlow(mode)
                } finally {
                    busy = false
                }
            }
        }
    }

    suspend fun manageSubscriptions(): Boolean = withContext(confined) {
        val store = store ?: return@withContext false
        val active = storePurchases.firstOrNull { it.state == PurchaseState.PURCHASED && products[it.productId]?.type == ProductType.AUTO_RENEWABLE }
        store.openSubscriptions(active?.productId).also { if (it) refreshOnForeground = true }
    }

    /** Called by the Android module when the app comes back to the foreground (not at launch). */
    fun onForeground() {
        scope.launch { foreground() }
    }

    // endregion

    private suspend fun start() {
        cache = load(CACHE)
        queue = load<List<QueueEntry>>(QUEUE).orEmpty()
        reported = ArrayDeque(load<List<String>>(REPORTED).orEmpty())
        refused = ArrayDeque(load<List<String>>(REFUSED).orEmpty())
        if (api == null && cache?.accountId == null) adoptCache(null)
        loaded.complete(Unit)
        publish()
        if (api == null) {
            started.complete(Unit)
            return deviceRefresh()
        }
        // The store is the queue's backup (§5): wiped storage loses nothing.
        store?.purchases()?.let { rows ->
            storePurchases = rows
            rows.filter(::unfinished).forEach { enqueue(it) }
        }
        started.complete(Unit)
    }

    private suspend fun switchAccount(id: String?) {
        if (accountSet && id == account) return
        accountSet = true
        account = id
        appliedSeq = ++requestSeq // answers asked before the switch are dropped (they're also tagged with their account)
        base = null
        fresh = false
        ownedElsewhere = emptyList()
        publish()
        loaded.await()
        if (account != id) return
        adoptCache(id)
        publish()
        started.await()
        if (account != id) return
        if (api == null) return deviceRefresh()
        flush()
        if (id != null && account == id) restoreFlow(RestoreMode.AUTO)
    }

    /** The cache slot applies only to the account it was saved for; anyone else's is deleted. */
    private suspend fun adoptCache(id: String?) {
        val slot = cache ?: return
        if (slot.accountId == id) {
            base = Base(slot.entitlements, StateSource.CACHE, slot.savedAt)
        } else {
            cache = null
            save<CacheSlot>(CACHE, null)
        }
    }

    // region Purchase

    private suspend fun purchaseFlow(productId: String, offerId: String?): PurchaseResult {
        val store = store ?: return PurchaseResult.Failed(KitError.STORE_UNAVAILABLE)
        if (api != null && account == null) return PurchaseResult.Failed(KitError.NO_ACCOUNT)
        if (busy) return PurchaseResult.Failed(KitError.BUSY)
        busy = true
        try {
            started.await()
            val config = products[productId] ?: return PurchaseResult.Failed(KitError.PRODUCT_UNAVAILABLE)
            if (productId !in storeProducts) fetchStore()
            val product = storeProducts[productId] ?: return PurchaseResult.Failed(KitError.PRODUCT_UNAVAILABLE)
            val subscription = config.type == ProductType.AUTO_RENEWABLE
            // Play would change that plan and RevenuRat answer 409 after charging.
            if (subscription && ownedElsewhere.any { products[it]?.type == ProductType.AUTO_RENEWABLE }) return PurchaseResult.OwnedElsewhere
            val offer = product.chooseOffer(offerId) ?: return PurchaseResult.Failed(KitError.PRODUCT_UNAVAILABLE)
            // Another of this app's subscriptions on this Play account is replaced, else Play bills both.
            val replacing = if (!subscription) null else store.purchases()?.firstOrNull {
                it.state == PurchaseState.PURCHASED && it.productId != productId && products[it.productId]?.type == ProductType.AUTO_RENEWABLE
            }
            // The same guard from the stamp, which needs no restore (it may have failed or not run yet):
            // another account's plan is replaced only once RevenuRat shows this account holds it (moved here).
            if (api != null && replacing?.stamp != null && replacing.stamp != account &&
                _state.value.entitlements.values.none { it.active && it.productId == replacing.productId }
            ) {
                markOwnedElsewhere(replacing.productId)
                return PurchaseResult.OwnedElsewhere
            }
            val offerKind = if (subscription) offer.kind.wire else "none"
            val price = product.regularPhase
            track(
                "iap_purchase_started", "product_id" to productId, "product_type" to config.type.wire, "offer" to offerKind,
                "price" to price?.priceMicros?.div(1_000_000.0), "currency" to price?.currency,
            )
            val sheet = Waiting(productId, offerKind).also { waiting = it }
            val opened = store.launch(LaunchRequest(productId, offer.token, account, replacing))
            val update = if (opened.code == StoreCode.OK) sheet.update.await() else StoreUpdate(opened, emptyList())
            return outcome(productId, update, offerKind)
        } finally {
            busy = false
            waiting = null
        }
    }

    private suspend fun outcome(productId: String, update: StoreUpdate, offer: String): PurchaseResult {
        val storeCode = update.status.raw.toString()
        return when (update.status.code) {
            StoreCode.OK -> {
                val purchase = update.purchases.first { it.productId == productId }
                when (purchase.state) {
                    PurchaseState.PURCHASED -> deliver(purchase, Via.PURCHASE, offer)
                    // No grant, nothing sent, nothing finished: the listener delivers it if approved.
                    PurchaseState.PENDING -> PurchaseResult.Pending.also { track("iap_purchase_pending", "product_id" to productId) }
                    PurchaseState.OTHER -> PurchaseResult.Failed(KitError.UNKNOWN, storeCode = storeCode)
                }
            }
            StoreCode.USER_CANCELED -> PurchaseResult.Cancelled.also { track("iap_purchase_cancelled", "product_id" to productId) }
            StoreCode.ITEM_ALREADY_OWNED -> {
                // This account's own unfinished purchase (gems RevenuRat hasn't recorded, a failed consume): send it now.
                val own = if (api == null) null else store?.purchases()?.firstOrNull { it.productId == productId && it.stamp == account && unfinished(it) }
                if (own != null) return deliver(own, Via.QUEUE)
                restoreFlow(RestoreMode.AUTO)
                val granted = _state.value.entitlements.values.firstOrNull { it.active && it.productId == productId }
                if (granted == null) PurchaseResult.OwnedElsewhere
                else PurchaseResult.Purchased(_state.value.entitlements, null, granted.environment)
            }
            StoreCode.ITEM_UNAVAILABLE -> PurchaseResult.Failed(KitError.PRODUCT_UNAVAILABLE, storeCode = storeCode)
            StoreCode.UNAVAILABLE -> PurchaseResult.Failed(KitError.STORE_UNAVAILABLE, storeCode = storeCode)
            StoreCode.OTHER -> PurchaseResult.Failed(KitError.UNKNOWN, storeCode = storeCode)
        }
    }

    private suspend fun onStoreUpdate(update: StoreUpdate) {
        loaded.await()
        val waiting = waiting?.takeIf { w ->
            update.status.code != StoreCode.OK || update.purchases.any { it.productId == w.productId }
        }
        if (waiting != null) {
            this.waiting = null
            // Queued here, in the kit's scope: a purchase() caller cancelled right now can't drop a paid purchase.
            if (api != null) {
                for (p in update.purchases) if (p.productId == waiting.productId && p.state == PurchaseState.PURCHASED) enqueue(p, waiting.offer)
            }
            waiting.update.complete(update) // purchase() delivers its own transaction
        }
        val delivered = update.purchases.filter {
            it.state == PurchaseState.PURCHASED && it.productId in products && it.productId != waiting?.productId
        }
        if (api == null) {
            for (p in delivered) deliver(p, Via.LISTENER)
            return
        }
        // Queued first, then one flush sends them with the rest (4 attempts each per flush).
        for (p in delivered) enqueue(p)
        flush(delivered.mapTo(HashSet()) { it.token })
    }

    /** Every transaction takes this path, whatever delivered it (§4.4). */
    private suspend fun deliver(p: StorePurchase, via: Via, offer: String = "none"): PurchaseResult {
        if (api != null) {
            enqueue(p, offer)
            return submit(p.token, via)
        }
        finishOnDevice(p, via, offer)
        val rows = store?.purchases() ?: storePurchases
        deviceApply(if (rows.any { it.token == p.token }) rows else rows + p)
        return PurchaseResult.Purchased(_state.value.entitlements, null, null)
    }

    // endregion

    // region Queue

    /** Play lists it unconsumed or unacknowledged and RevenuRat hasn't settled it (Play's copy lags its acknowledge). */
    private fun unfinished(p: StorePurchase): Boolean {
        val type = products[p.productId]?.type ?: return false
        if (p.state != PurchaseState.PURCHASED || p.token in refused) return false
        return type == ProductType.CONSUMABLE || !p.acknowledged && p.token !in reported
    }

    /** Written before the first submit. False when the token was already queued. */
    private suspend fun enqueue(p: StorePurchase, offer: String = "none"): Boolean {
        if (queue.any { it.token == p.token }) return false
        val entry = QueueEntry(p.token, p.productId, products.getValue(p.productId).type, p.stamp ?: account, clock(), offer = offer)
        queue = queue + entry
        publish() // provisional grant
        save(QUEUE, queue)
        return true
    }

    /** [fromListener]: tokens the listener just delivered (reported `via: listener`). */
    private suspend fun flush(fromListener: Set<String> = emptySet()) {
        if (api == null) return
        started.await()
        for (entry in queue) submit(entry.token, if (entry.token in fromListener) Via.LISTENER else Via.QUEUE)
    }

    /** One submission per token in flight; a second delivery joins it, so one POST and one finish. */
    private suspend fun submit(token: String, via: Via): PurchaseResult {
        submissions[token]?.let { return it.await() }
        val job = scope.async(start = CoroutineStart.LAZY) {
            try {
                send(token, via)
            } finally {
                submissions.remove(token)
            }
        }
        submissions[token] = job
        return job.await()
    }

    /** Entries go one at a time, up to 4 attempts each per flush; then they wait for the next trigger. */
    private suspend fun send(token: String, via: Via): PurchaseResult = sending.withLock {
        var submission: Submission? = null
        var account = ""
        var seq = 0L
        for (pause in RETRY_DELAYS) {
            delay(pause)
            val entry = queue.find { it.token == token } ?: return PurchaseResult.Queued
            if (!accountSet) return PurchaseResult.Queued // delivered before any setAccount: wait, unfinished
            // The stamp's account (D2), else the one current at delivery, else the current one.
            account = entry.account ?: this.account ?: return PurchaseResult.Queued
            seq = ++requestSeq
            update(entry.copy(attempts = entry.attempts + 1))
            submission = api!!.receipt(account, entry.productId, token)
            if (submission !is Submission.Retry) break
        }
        settle(token, account, seq, submission!!, via)
    }

    private suspend fun settle(token: String, account: String, seq: Long, submission: Submission, via: Via): PurchaseResult {
        val entry = queue.first { it.token == token }
        return when (submission) {
            is Submission.Recorded -> {
                val answer = submission.answer
                // The answer first, so dropping the provisional grant can't flicker the state.
                apply(account, seq, answer)
                // Finish only now. Play: consume a consumable; RevenuRat acknowledged the rest server-side.
                // Done too when Play no longer lists it (a consume whose answer was lost) or in the stub, which
                // can't consume: Play's listing brings it back to be consumed (§5 backup).
                if (entry.type != ProductType.CONSUMABLE || store == null || store.consume(token) ||
                    store.purchases()?.none { it.token == token } == true
                ) {
                    remove(token)
                }
                report(entry.productId, token, entry.type, answer.environment, answer.purchase, entry.offer, via)
                PurchaseResult.Purchased(answer.entitlements, answer.purchase, answer.environment)
            }
            Submission.Pending -> PurchaseResult.Pending
            is Submission.Refused -> {
                // Nothing to finish: Play refunds an unacknowledged purchase after 3 days. Until then it still
                // lists it: remembered, so launches and restores don't queue (and grant) it again.
                keep(refused, REFUSED, token)
                if (submission.status == 409 && account == this.account) markOwnedElsewhere(entry.productId)
                remove(token)
                track("iap_purchase_refused", "product_id" to entry.productId, "code" to submission.code)
                if (submission.status == 409) PurchaseResult.OwnedElsewhere
                else PurchaseResult.Failed(KitError.SERVER_REFUSED, code = submission.code)
            }
            is Submission.Retry -> {
                if (!entry.queuedReported) {
                    update(entry.copy(queuedReported = true))
                    track("iap_purchase_queued", "product_id" to entry.productId, "reason" to submission.reason)
                }
                PurchaseResult.Queued
            }
        }
    }

    private suspend fun update(entry: QueueEntry) {
        queue = queue.map { if (it.token == entry.token) entry else it }
        save(QUEUE, queue)
    }

    private suspend fun remove(token: String) {
        queue = queue.filter { it.token != token }
        publish()
        save(QUEUE, queue)
    }

    /** onPurchase + `iap_purchase_completed`, once per token (renewals keep theirs). */
    private suspend fun report(
        productId: String, token: String, type: ProductType?, environment: String?, purchase: OneTimePurchase?, offer: String, via: Via,
    ) {
        if (token in reported) return
        keep(reported, REPORTED, token)
        _purchases.tryEmit(PurchaseEvent(productId, type, environment, purchase, via))
        val price = storeProducts[productId]?.regularPhase
        track(
            "iap_purchase_completed", "product_id" to productId, "product_type" to type?.wire, "store" to PLAY,
            "environment" to environment, "price" to price?.priceMicros?.div(1_000_000.0), "currency" to price?.currency,
            "offer" to offer, "via" to via.wire,
        )
    }

    /** The last [KEPT_KEYS] tokens, durable. */
    private suspend fun keep(keys: ArrayDeque<String>, key: String, token: String) {
        keys.addLast(token)
        while (keys.size > KEPT_KEYS) keys.removeFirst()
        save(key, keys.toList())
    }

    // endregion

    // region Restore and refresh

    private suspend fun restoreFlow(mode: RestoreMode): RestoreResult {
        restoring++
        val result = try {
            restoreOnce(mode)
        } finally {
            restoring--
        }
        trackRestore(mode, result)
        return result
    }

    private suspend fun restoreOnce(mode: RestoreMode): RestoreResult {
        val rows = if (store == null) emptyList() else store.purchases()
        if (rows == null) {
            // Still the launch refresh: Play failing (disabled, updating) mustn't hide what RevenuRat knows.
            if (api != null) account?.let { refresh(it) }
            return RestoreResult.Failed(KitError.STORE_UNAVAILABLE)
        }
        storePurchases = rows
        if (api == null) {
            finishBacklog(rows)
            deviceApply(rows)
            val owned = rows.filter { it.state == PurchaseState.PURCHASED && it.productId in products }
            return RestoreResult.Ok(owned.map { RestoreItem(it.productId, RestoreOutcome.REFRESHED) }, _state.value.entitlements)
        }
        val account = account ?: return RestoreResult.Failed(KitError.NO_ACCOUNT)
        // Unfinished purchases go through the queue, never through restore.
        if (rows.filter(::unfinished).map { enqueue(it) }.any { it }) flush()
        val proofs = rows
            .filter { it.state == PurchaseState.PURCHASED && it.productId in products && queue.none { q -> q.token == it.token } }
            .groupBy { products.getValue(it.productId).type == ProductType.AUTO_RENEWABLE }.values
            .flatMap { list -> list.sortedByDescending { it.purchaseTime }.take(100) }
        val seq = ++requestSeq
        val answer = if (proofs.isEmpty()) api.subscriber(account) else api.restore(account, mode, proofs)
        if (answer == null) {
            unreachable(account)
            return RestoreResult.Failed(KitError.SERVER_UNAVAILABLE)
        }
        // pk_ answers carry no transaction ids: results follow the request order.
        val items = proofs.zip(answer.results).mapNotNull { (proof, result) ->
            RestoreOutcome.entries.firstOrNull { it.wire == result.outcome }?.let { RestoreItem(proof.productId, it, result.cooldownUntil) }
        }
        if (account == this.account) ownedElsewhere = items.filter { it.outcome == RestoreOutcome.OWNED_ELSEWHERE }.map { it.productId }.distinct()
        if (!apply(account, seq, answer)) publish()
        if (mode == RestoreMode.AUTO && ownedElsewhere.isNotEmpty()) track("iap_owned_elsewhere", "product_ids" to ownedElsewhere.joinToString(","))
        return RestoreResult.Ok(items, answer.entitlements)
    }

    /** Shows "Use it here" for an `owned_elsewhere` answer, until the next restore replaces the list. */
    private fun markOwnedElsewhere(productId: String) {
        ownedElsewhere = (ownedElsewhere + productId).distinct()
        publish()
    }

    private suspend fun foreground() {
        started.await()
        fetchedThisForeground = false
        if (api == null) return deviceRefresh()
        flush()
        val account = account
        val stale = !fresh || clock() - (base?.at ?: 0) > REFRESH_AFTER_MS
        if (account != null && !busy && restoring == 0 && (stale || refreshOnForeground)) {
            refreshOnForeground = false
            refresh(account)
        }
        publish() // grace windows move with the clock
    }

    private suspend fun refresh(account: String) {
        val seq = ++requestSeq
        api!!.subscriber(account)?.let { apply(account, seq, it) } ?: unreachable(account)
    }

    /** RevenuRat's answer is the state, applied in request-start order and only for the account it was asked for. */
    private suspend fun apply(account: String, seq: Long, answer: Answer): Boolean {
        if (account != this.account || seq <= appliedSeq) return false
        appliedSeq = seq
        base = Base(answer.entitlements, StateSource.REVENURAT, clock())
        fresh = true
        publish()
        cache = CacheSlot(account, answer.entitlements, clock()).also { save(CACHE, it) }
        return true
    }

    private fun unreachable(account: String) {
        if (account != this.account) return
        fresh = false
        publish()
    }

    // endregion

    // region Device-only mode (§10)

    /** Finish right after the transaction settles: Play refunds what isn't acknowledged within 3 days. */
    private suspend fun finishOnDevice(p: StorePurchase, via: Via, offer: String = "none") {
        if (!p.acknowledged && store?.acknowledge(p.token) != true) return
        report(p.productId, p.token, products[p.productId]?.type, null, null, offer, via)
    }

    private suspend fun finishBacklog(rows: List<StorePurchase>) {
        for (p in rows) if (p.state == PurchaseState.PURCHASED && p.productId in products && !p.acknowledged) finishOnDevice(p, Via.QUEUE)
    }

    private suspend fun deviceRefresh() {
        val store = store ?: return publish()
        fetchStore()
        val rows = store.purchases() ?: return publish()
        finishBacklog(rows)
        deviceApply(rows)
    }

    private suspend fun deviceApply(rows: List<StorePurchase>) {
        storePurchases = rows
        val entitlements = mutableMapOf<String, Entitlement>()
        for (p in rows) {
            if (p.state != PurchaseState.PURCHASED) continue
            for (name in products[p.productId]?.entitlements.orEmpty()) {
                entitlements[name] = Entitlement(active = true, productId = p.productId, store = PLAY, willRenew = p.autoRenewing)
            }
        }
        // Offline, Play answers from a stale copy where a renewed subscription reads lapsed (handpiece):
        // a negative lowers a cached grant only once the store answered a product fetch in this foreground.
        if (!fetchedThisForeground) base?.entitlements?.forEach { (name, e) -> if (e.active) entitlements.putIfAbsent(name, e) }
        base = Base(entitlements, StateSource.STORE, clock())
        fresh = true
        publish()
        // Nor does a stale answer replace another account's slot: that account's setAccount may land after launch.
        val slot = cache
        if (fetchedThisForeground || slot == null || slot.accountId == account) {
            cache = CacheSlot(account, entitlements, clock()).also { save(CACHE, it) }
        }
    }

    // endregion

    // region State

    private fun publish() {
        val next = derive()
        val previous = _state.value
        _state.value = next
        if (next.status != previous.status || next.activeNames() != previous.activeNames()) {
            track("iap_entitlement_changed", "status" to next.status.wire, "entitlements" to next.activeNames(), "source" to next.source.wire)
        }
    }

    private fun derive(): KitState {
        if (!accountSet) return KitState()
        val account = account
        if (api != null && account == null || api == null && store == null) return KitState(accountId = account, status = Status.INACTIVE)
        val base = base
        val now = clock()
        val entitlements = base?.entitlements.orEmpty()
            .mapValues { (_, e) -> if (fresh || !e.active) e else e.copy(active = e.withinGrace(now)) }
            .toMutableMap()
        var source = base?.source ?: StateSource.NONE
        if (api != null) {
            // RevenuRat unreachable: the store's purchases stamped for this account add; nobody else's ever do.
            if (!fresh) {
                for (p in storePurchases) {
                    if (p.state == PurchaseState.PURCHASED && p.stamp == account && p.token !in refused && grant(entitlements, p.productId)) {
                        source = StateSource.STORE
                    }
                }
            }
            // Queued purchases grant their stamped account until RevenuRat refuses them, for 3 days at most: Play
            // refunds what nobody acknowledged by then, so a blocked RevenuRat host can't keep a refunded purchase.
            for (entry in queue) if (entry.account == account && now < entry.firstSeenAt + GRACE_MS) grant(entitlements, entry.productId)
        }
        val active = entitlements.values.filter { it.active }
        return KitState(
            accountId = account,
            status = when {
                active.isNotEmpty() -> Status.ACTIVE
                base == null -> Status.UNKNOWN
                else -> Status.INACTIVE
            },
            entitlements = entitlements,
            source = source,
            checkedAt = base?.at,
            ownedElsewhere = ownedElsewhere,
            sandbox = active.isNotEmpty() && active.all { it.environment == "Sandbox" },
        )
    }

    /** True when it activated something. */
    private fun grant(into: MutableMap<String, Entitlement>, productId: String): Boolean {
        var granted = false
        for (name in products[productId]?.entitlements.orEmpty()) {
            if (into[name]?.active == true) continue
            into[name] = Entitlement(active = true, productId = productId, store = PLAY)
            granted = true
        }
        return granted
    }

    private fun KitState.activeNames() = entitlements.filterValues { it.active }.keys.sorted().joinToString(",")

    // endregion

    // region Store, storage, analytics

    /** One fetch per product type on every call: offers change and get used up elsewhere. False = the store failed. */
    private suspend fun fetchStore(): Boolean {
        val store = store ?: return false
        var answered = true
        val fetched = mutableMapOf<String, StoreProduct>()
        for ((subscriptions, configs) in config.products.groupBy { it.type == ProductType.AUTO_RENEWABLE }) {
            val got = store.products(configs.map { it.id }, subscriptions)
            if (got == null) answered = false else got.associateByTo(fetched) { it.id }
        }
        storeProducts = fetched
        if (answered) fetchedThisForeground = true
        return answered
    }

    private suspend inline fun <reified T> load(key: String): T? =
        runCatching { storage.read(key)?.let { WIRE.decodeFromString<T>(it) } }.getOrNull()

    private suspend inline fun <reified T> save(key: String, value: T?) {
        runCatching { storage.write(key, value?.let { WIRE.encodeToString(it) }) }
    }

    private fun track(name: String, vararg props: Pair<String, Any?>) {
        val sink = config.analytics ?: return
        runCatching { sink(name, mapOf(*props)) }
    }

    private fun trackRestore(mode: RestoreMode, result: RestoreResult) {
        val items = (result as? RestoreResult.Ok)?.items.orEmpty()
        val counts = RestoreOutcome.entries.map { outcome -> outcome.wire to items.count { it.outcome == outcome } }
        track(
            "iap_restore", "mode" to mode.wire, "status" to if (result is RestoreResult.Ok) "ok" else "failed",
            "items" to items.size, *counts.toTypedArray(), "error" to (result as? RestoreResult.Failed)?.error?.wire,
        )
    }

    // endregion
}

/** Offline, an entitlement ends at `expiresAt + 3 days`: renewals land late and the phone may be offline. */
private fun Entitlement.withinGrace(now: Long): Boolean {
    val expires = expiresAt ?: return true
    val at = runCatching { OffsetDateTime.parse(expires).toInstant().toEpochMilli() }.getOrNull() ?: return true
    return now < at + GRACE_MS
}
