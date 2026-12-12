package com.revenurat.kit

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

const val A = "aaaaaaaa-0000-4000-8000-00000000000a"
const val B = "bbbbbbbb-0000-4000-8000-00000000000b"
const val MONTHLY = "pro_monthly"
const val YEARLY = "pro_yearly"
const val LIFETIME = "lifetime"
const val GEMS = "gems_100"
const val BASE_URL = "https://revenurat.test"
val T0: Long = Instant.parse("2026-12-12T00:00:00Z").toEpochMilli()
/** Every subscription the fake RevenuRat grants ends here (T0 + 10 days). */
const val EXPIRES = "2026-12-22T00:00:00Z"
const val DAY = 24 * 3_600_000L

val PRODUCTS = listOf(
    ProductConfig(MONTHLY, ProductType.AUTO_RENEWABLE, listOf("pro")),
    ProductConfig(YEARLY, ProductType.AUTO_RENEWABLE, listOf("pro")),
    ProductConfig(LIFETIME, ProductType.NON_CONSUMABLE, listOf("pro")),
    ProductConfig(GEMS, ProductType.CONSUMABLE),
)

internal class Harness(test: TestScope) {
    var now = T0
    /**
     * The kit's own scope on the test scheduler, so advanceUntilIdle drives it (it skips backgroundScope);
     * a crash inside the kit fails the test.
     */
    private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler) + CoroutineExceptionHandler { _, e -> throw e })
    val store = FakeStore()
    val server = FakeRevenuRat { now }.also { server ->
        // RevenuRat acknowledges server-side; consumables are the kit's to consume.
        server.onRecorded = { token, productId -> if (productId != GEMS) store.ack(token) }
    }
    val storage = MemoryStorage()
    val events = mutableListOf<Pair<String, Map<String, Any?>>>()

    fun kit(verification: Verification = Verification.REVENURAT, products: List<ProductConfig> = PRODUCTS, baseUrl: String? = BASE_URL) = RevenuRatKit(
        Config(products, "pk_test", baseUrl, verification, analytics = { name, props -> events += name to props }),
        store, storage, scope, server,
    ) { now }

    fun count(event: String) = events.count { it.first == event }
    val queue: String? get() = storage.map["revenurat.queue"]
}

class MemoryStorage : KitStorage {
    val map = mutableMapOf<String, String>()
    override suspend fun read(key: String) = map[key]
    override suspend fun write(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}

fun phase(price: Long, period: String?) = PricePhase(if (price == 0L) "Free" else "$${price / 1_000_000.0}", price, "USD", period)

class FakeStore : Store {
    private var listener: (StoreUpdate) -> Unit = {}
    val catalog = mutableMapOf(
        MONTHLY to StoreProduct(MONTHLY, "Pro", listOf(StoreOffer(null, "$MONTHLY:base", listOf(phase(4_990_000, "P1M"))))),
        YEARLY to StoreProduct(YEARLY, "Pro", listOf(StoreOffer(null, "$YEARLY:base", listOf(phase(29_990_000, "P1Y"))))),
        LIFETIME to StoreProduct(LIFETIME, "Lifetime", listOf(StoreOffer(null, "$LIFETIME:buy", listOf(phase(59_990_000, null))))),
        GEMS to StoreProduct(GEMS, "100 gems", listOf(StoreOffer(null, "$GEMS:buy", listOf(phase(990_000, null))))),
    )
    /** What queryPurchasesAsync lists. */
    val owned = mutableListOf<StorePurchase>()
    var online = true
    var catalogOnline = true
    var nextState = PurchaseState.PURCHASED
    /** Play consumes, but the client never hears back. */
    var consumeAnswerLost = false
    /** Play delivering one purchase more than once. */
    var deliveries = 1
    val launches = mutableListOf<LaunchRequest>()
    val consumed = mutableListOf<String>()
    val acknowledged = mutableListOf<String>()
    private var serial = 0

    override fun setListener(listener: (StoreUpdate) -> Unit) {
        this.listener = listener
    }

    override suspend fun products(ids: List<String>, subscriptions: Boolean) = if (catalogOnline) ids.mapNotNull(catalog::get) else null
    override suspend fun purchases() = if (online) owned.toList() else null

    override suspend fun launch(request: LaunchRequest): StoreStatus {
        launches += request
        if (owned.any { it.productId == request.productId && it.state == PurchaseState.PURCHASED }) return StoreStatus(StoreCode.ITEM_ALREADY_OWNED, 7)
        val purchase = buy(request.productId, request.accountId, nextState)
        repeat(deliveries) { deliver(purchase) }
        return StoreStatus(StoreCode.OK, 0)
    }

    fun buy(productId: String, stamp: String?, state: PurchaseState = PurchaseState.PURCHASED, acknowledged: Boolean = false) =
        StorePurchase("token-${++serial}", productId, state, acknowledged, productId == MONTHLY || productId == YEARLY, stamp, T0 + serial)
            .also { owned += it }

    fun deliver(purchase: StorePurchase) = listener(StoreUpdate(StoreStatus(StoreCode.OK, 0), listOf(purchase)))

    fun approve(token: String) {
        val i = owned.indexOfFirst { it.token == token }
        owned[i] = owned[i].copy(state = PurchaseState.PURCHASED)
        deliver(owned[i])
    }

    fun ack(token: String) {
        val i = owned.indexOfFirst { it.token == token }
        if (i >= 0) owned[i] = owned[i].copy(acknowledged = true)
    }

    override suspend fun consume(token: String) = owned.removeIf { it.token == token }.also { if (it) consumed += token } && !consumeAnswerLost

    override suspend fun acknowledge(token: String): Boolean {
        ack(token)
        acknowledged += token
        return true
    }

    override fun openSubscriptions(productId: String?) = true
}

/**
 * A small RevenuRat: who owns which purchase token, claims, moves with a 30-day cooldown, and the
 * contract's answer shapes. Consumables grant nothing; everything else grants `pro`.
 */
internal class FakeRevenuRat(private val clock: () -> Long) : HttpTransport {
    val requests = mutableListOf<Pair<HttpRequest, JsonObject?>>()
    var down = false
    /** Thrown instead of an answer: not an IOException (OkHttp refusing to build the request). */
    var broken: RuntimeException? = null
    /** Every subscription's `expires_at`. */
    var expires = EXPIRES
    /** Answers every receipt with this instead. */
    var receiptAnswer: HttpResponse? = null
    var onRecorded: (token: String, productId: String) -> Unit = { _, _ -> }
    /** Holds GET /v1/subscribers/<account> until completed. */
    val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val owners = mutableMapOf<String, Pair<String, String>>()
    private val movedAt = mutableMapOf<String, Long>()

    fun record(token: String, account: String, productId: String) {
        owners[token] = account to productId
    }

    fun receipts() = requests.filter { it.first.url.endsWith("/v1/receipts") }.map { it.second!! }
    fun receiptAccounts() = receipts().map { it.string("app_user_id") }

    override suspend fun send(request: HttpRequest): HttpResponse {
        val body = request.body?.let { Json.parseToJsonElement(it).jsonObject }
        requests += request to body
        if (down) throw IOException("RevenuRat is down")
        broken?.let { throw it }
        val path = request.url.removePrefix(BASE_URL)
        val account = path.removePrefix("/v1/subscribers/").substringBefore('/')
        return when {
            path == "/v1/receipts" -> receiptAnswer ?: receipt(body!!)
            path.endsWith("/restore") -> restore(account, body!!)
            else -> {
                gates[account]?.await()
                answer(account)
            }
        }
    }

    private fun receipt(body: JsonObject): HttpResponse {
        val account = body.string("app_user_id")
        val token = body.string("purchase_token")
        val productId = body.string("product_id")
        val owner = owners[token]?.first
        if (owner != null && owner != account) return HttpResponse(409, """{"error":"owned","code":"owned_by_other_user"}""")
        owners[token] = account to productId
        onRecorded(token, productId)
        return answer(account)
    }

    private fun restore(account: String, body: JsonObject): HttpResponse {
        val explicit = body.string("mode") == "explicit"
        val results = body.getValue("play_purchases").jsonArray.map { item ->
            val token = item.jsonObject.string("purchase_token")
            val productId = item.jsonObject.string("product_id")
            val owner = owners[token]?.first
            val cooldownUntil = movedAt[token]?.plus(30 * DAY)?.takeIf { clock() < it }
            when {
                owner == null -> "claimed".also { owners[token] = account to productId }
                owner == account -> "refreshed"
                !explicit -> "owned_elsewhere"
                cooldownUntil != null -> "cooldown"
                else -> "transferred".also {
                    owners[token] = account to productId
                    movedAt[token] = clock()
                }
            } to cooldownUntil
        }
        return answer(account, results)
    }

    private fun answer(account: String, results: List<Pair<String, Long?>>? = null) = HttpResponse(
        200,
        buildJsonObject {
            putJsonObject("entitlements") {
                owners.values.filter { (owner, productId) -> owner == account && productId != GEMS }.forEach { (_, productId) ->
                    putJsonObject("pro") {
                        put("active", true)
                        put("expires_at", if (productId == LIFETIME) JsonNull else JsonPrimitive(expires))
                        put("product_id", productId)
                        put("store", "play_store")
                        put("environment", "Production")
                    }
                }
            }
            put("environment", "Production")
            if (results != null) {
                putJsonArray("results") {
                    results.forEach { (outcome, until) ->
                        add(
                            buildJsonObject {
                                put("outcome", outcome)
                                until?.let { put("cooldown_until", Instant.ofEpochMilli(it).toString()) }
                            },
                        )
                    }
                }
            }
        }.toString(),
    )
}

fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
