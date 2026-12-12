package com.revenurat.kit

/**
 * The store as the core sees it. The Android module implements it with Play Billing; tests with a
 * fake. Failures are values, never exceptions.
 */
interface Store {
    /** Bound before anything connects: Play replays undelivered purchases as soon as it does. */
    fun setListener(listener: (StoreUpdate) -> Unit)

    /** One fetch of one product type. Null = the store failed. */
    suspend fun products(ids: List<String>, subscriptions: Boolean): List<StoreProduct>?

    /** Subscriptions and one-time purchases this Play account holds. Null = the store failed. */
    suspend fun purchases(): List<StorePurchase>?

    /** Opens the purchase sheet. OK = it opened; the outcome then arrives on the listener. */
    suspend fun launch(request: LaunchRequest): StoreStatus

    suspend fun consume(token: String): Boolean

    /** Device-only mode (RevenuRat acknowledges server-side). */
    suspend fun acknowledge(token: String): Boolean

    /** Play's subscription centre, on [productId] when there is one. */
    fun openSubscriptions(productId: String?): Boolean
}

/** A durable key-value store (Android: DataStore). */
interface KitStorage {
    suspend fun read(key: String): String?
    suspend fun write(key: String, value: String?)
}

data class StoreProduct(val id: String, val title: String, val offers: List<StoreOffer>)

/** A subscription offer or base plan (offerId null), or a one-time purchase option (legacy ones have no token). */
data class StoreOffer(val offerId: String?, val token: String?, val phases: List<PricePhase>)

data class PricePhase(val displayPrice: String, val priceMicros: Long, val currency: String, val period: String?)

enum class PurchaseState { PURCHASED, PENDING, OTHER }

data class StorePurchase(
    val token: String,
    val productId: String,
    val state: PurchaseState,
    val acknowledged: Boolean,
    val autoRenewing: Boolean,
    /** `obfuscatedAccountId`: the account the purchase was stamped for. */
    val stamp: String?,
    val purchaseTime: Long,
)

/** Play's response codes, as far as the kit tells them apart (§9). */
enum class StoreCode { OK, USER_CANCELED, ITEM_ALREADY_OWNED, ITEM_UNAVAILABLE, UNAVAILABLE, OTHER }

data class StoreStatus(val code: StoreCode, val raw: Int)

data class StoreUpdate(val status: StoreStatus, val purchases: List<StorePurchase>)

data class LaunchRequest(
    val productId: String,
    val offerToken: String?,
    /** Stamped as `obfuscatedAccountId` (never `obfuscatedProfileId`). */
    val accountId: String?,
    /** Another active subscription of this app on this Play account: replaced WITH_TIME_PRORATION. */
    val replacing: StorePurchase?,
)
