package com.revenurat.kit

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Public types of docs/kit-contract.md (RevenuRat repo), spelled the Kotlin way. Wire names are
// the enum names lower-cased (`AUTO_RENEWABLE` = "auto_renewable").

/** RevenuRat's `products.type`. */
@Serializable
enum class ProductType { AUTO_RENEWABLE, NON_RENEWING, CONSUMABLE, NON_CONSUMABLE }

data class FallbackPrice(val displayPrice: String, val price: Double, val currency: String)

data class ProductConfig(
    val id: String,
    val type: ProductType,
    /**
     * Device-only mode's names. RevenuRat owns the mapping otherwise; these only name a purchase's
     * provisional grant (queued, or the store's fallback) until RevenuRat answers.
     */
    val entitlements: List<String> = if (type == ProductType.CONSUMABLE) emptyList() else listOf("default"),
    val fallbackPrice: FallbackPrice? = null,
)

enum class Verification { REVENURAT, NONE }

class Config(
    val products: List<ProductConfig>,
    /** `pk_…`; RevenuRat mode only. */
    val apiKey: String? = null,
    val baseUrl: String? = null,
    val verification: Verification = Verification.REVENURAT,
    /** Called synchronously; exceptions are swallowed. Props never carry an account id or a proof. */
    val analytics: ((name: String, props: Map<String, Any?>) -> Unit)? = null,
    /** false = the stub (§12): never touches Play Billing. */
    val enabled: Boolean = true,
)

data class IntroOffer(val kind: Kind, val period: String?, val displayPrice: String?) {
    enum class Kind { TRIAL, DISCOUNT }
}

data class Product(
    val id: String,
    val type: ProductType,
    val title: String,
    val displayPrice: String,
    val price: Double,
    val currency: String,
    /** ISO 8601, subscriptions only. */
    val period: String?,
    val introOffer: IntroOffer?,
    /** Play lists only offers this account can take: true when it listed one, else null (can't tell). */
    val introEligible: Boolean?,
    /** false = from [ProductConfig.fallbackPrice]: shown on a paywall, can't be bought. */
    val fromStore: Boolean,
)

enum class ProductsSource { STORE, FALLBACK, NONE }

data class ProductsResult(val products: List<Product>, val source: ProductsSource, val error: KitError? = null)

enum class KitError {
    NO_ACCOUNT, INVALID_ACCOUNT, BUSY, PRODUCT_UNAVAILABLE, PURCHASE_NOT_ALLOWED,
    STORE_UNAVAILABLE, SERVER_UNAVAILABLE, SERVER_REFUSED, UNKNOWN,
}

sealed interface PurchaseResult {
    data class Purchased(
        val entitlements: Map<String, Entitlement>,
        /** One-time purchases only (RevenuRat's ledger row). */
        val purchase: OneTimePurchase?,
        val environment: String?,
    ) : PurchaseResult

    /** The store charged; RevenuRat hasn't recorded it yet. Show "purchase received, confirming", never "failed". */
    data object Queued : PurchaseResult
    /** Play PENDING: no grant until it's approved (then [RevenuRatKit.purchases] reports it). */
    data object Pending : PurchaseResult
    data object Cancelled : PurchaseResult
    /** Another account holds this purchase: offer "Use it here" = `restore(EXPLICIT)`. */
    data object OwnedElsewhere : PurchaseResult
    data class Failed(val error: KitError, val code: String? = null, val storeCode: String? = null) : PurchaseResult
}

enum class RestoreMode { AUTO, EXPLICIT }

enum class RestoreOutcome { CLAIMED, REFRESHED, TRANSFERRED, OWNED_ELSEWHERE, COOLDOWN, REFUSED, INVALID }

data class RestoreItem(val productId: String, val outcome: RestoreOutcome, val cooldownUntil: String? = null)

sealed interface RestoreResult {
    /** `items` empty = nothing to restore. */
    data class Ok(val items: List<RestoreItem>, val entitlements: Map<String, Entitlement>) : RestoreResult
    data class Failed(val error: KitError) : RestoreResult
}

enum class Status { UNKNOWN, ACTIVE, INACTIVE }

enum class StateSource { NONE, CACHE, REVENURAT, STORE }

/** RevenuRat's entitlement, as it answers and as the cache keeps it. */
@Serializable
data class Entitlement(
    val active: Boolean,
    @SerialName("expires_at") val expiresAt: String? = null,
    @SerialName("product_id") val productId: String? = null,
    val store: String? = null,
    val environment: String? = null,
    /** Never gates access: a cancelled subscription is paid until it expires. */
    @SerialName("will_renew") val willRenew: Boolean? = null,
    val grace: Boolean = false,
)

data class KitState(
    val accountId: String? = null,
    val status: Status = Status.UNKNOWN,
    val entitlements: Map<String, Entitlement> = emptyMap(),
    val source: StateSource = StateSource.NONE,
    /** Epoch ms of the answer (or cache) the state stands on. */
    val checkedAt: Long? = null,
    /** Product ids another account holds: the last restore's, plus any `OwnedElsewhere` purchase answer since. */
    val ownedElsewhere: List<String> = emptyList(),
    /** Every active entitlement is Sandbox. Reported, never acted on. */
    val sandbox: Boolean = false,
)

/** RevenuRat's ledger row for a one-time purchase (the fields kits read). */
@Serializable
data class OneTimePurchase(
    val id: String,
    @SerialName("product_id") val productId: String,
    val type: String? = null,
    val environment: String? = null,
    val quantity: Int = 1,
    val status: String? = null,
    @SerialName("purchased_at") val purchasedAt: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
)

enum class Via { PURCHASE, LISTENER, QUEUE }

/** A transaction RevenuRat recorded (device-only: the kit finished), once per purchase token. */
data class PurchaseEvent(
    val productId: String,
    val type: ProductType?,
    val environment: String?,
    val purchase: OneTimePurchase?,
    val via: Via,
)
