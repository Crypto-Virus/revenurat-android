package com.revenurat.kit.android

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.consumePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import com.revenurat.kit.LaunchRequest
import com.revenurat.kit.PricePhase
import com.revenurat.kit.PurchaseState
import com.revenurat.kit.Store
import com.revenurat.kit.StoreCode
import com.revenurat.kit.StoreOffer
import com.revenurat.kit.StoreProduct
import com.revenurat.kit.StorePurchase
import com.revenurat.kit.StoreStatus
import com.revenurat.kit.StoreUpdate
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Play Billing behind the core's [Store]. Decisions live in the core; this only translates. */
internal class PlayStore(private val app: Application) : Store, Application.ActivityLifecycleCallbacks {
    @Volatile
    private var listener: (StoreUpdate) -> Unit = {}

    /** The sheet needs an Activity; the contract's `purchase(productId)` takes none, so track the resumed one. */
    @Volatile
    private var resumed: WeakReference<Activity>? = null

    /** The ProductDetails each offer token came from (launch needs both). */
    private val details = ConcurrentHashMap<String, ProductDetails>()
    private val connecting = Mutex()

    private val client = BillingClient.newBuilder(app)
        .setListener { result, purchases -> listener(StoreUpdate(result.status(), purchases.orEmpty().mapNotNull { it.toStore() })) }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    init {
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun setListener(listener: (StoreUpdate) -> Unit) {
        this.listener = listener
    }

    override suspend fun products(ids: List<String>, subscriptions: Boolean): List<StoreProduct>? {
        if (!ready()) return null
        val type = if (subscriptions) BillingClient.ProductType.SUBS else BillingClient.ProductType.INAPP
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(ids.map { QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(type).build() })
            .build()
        val result = client.queryProductDetails(params)
        if (result.billingResult.responseCode != BillingResponseCode.OK) return null
        return result.productDetailsList.orEmpty().map { product ->
            details[product.productId] = product
            product.toStore()
        }
    }

    override suspend fun purchases(): List<StorePurchase>? {
        if (!ready()) return null
        return listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP).flatMap { type ->
            val result = client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build())
            if (result.billingResult.responseCode != BillingResponseCode.OK) return null
            result.purchasesList.mapNotNull { it.toStore() }
        }
    }

    override suspend fun launch(request: LaunchRequest): StoreStatus {
        if (!ready()) return StoreStatus(StoreCode.UNAVAILABLE, BillingResponseCode.SERVICE_DISCONNECTED)
        val activity = resumed?.get() ?: return StoreStatus(StoreCode.OTHER, BillingResponseCode.DEVELOPER_ERROR)
        val product = details[request.productId] ?: return StoreStatus(StoreCode.ITEM_UNAVAILABLE, BillingResponseCode.ITEM_UNAVAILABLE)
        val item = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(product)
        request.offerToken?.let(item::setOfferToken)
        val flow = BillingFlowParams.newBuilder()
        request.accountId?.let(flow::setObfuscatedAccountId)
        request.replacing?.let { old ->
            item.setSubscriptionProductReplacementParams(
                SubscriptionProductReplacementParams.newBuilder()
                    .setOldProductId(old.productId)
                    .setReplacementMode(SubscriptionProductReplacementParams.ReplacementMode.WITH_TIME_PRORATION)
                    .build(),
            )
            flow.setSubscriptionUpdateParams(BillingFlowParams.SubscriptionUpdateParams.newBuilder().setOldPurchaseToken(old.token).build())
        }
        val params = flow.setProductDetailsParamsList(listOf(item.build())).build()
        return withContext(Dispatchers.Main) { client.launchBillingFlow(activity, params) }.status()
    }

    override suspend fun consume(token: String): Boolean = ready() &&
        client.consumePurchase(ConsumeParams.newBuilder().setPurchaseToken(token).build()).billingResult.responseCode == BillingResponseCode.OK

    override suspend fun acknowledge(token: String): Boolean = ready() &&
        client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()).responseCode == BillingResponseCode.OK

    override fun openSubscriptions(productId: String?): Boolean {
        val query = productId?.let { "?sku=${Uri.encode(it)}&package=${app.packageName}" }.orEmpty()
        val activity = resumed?.get()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/account/subscriptions$query"))
        if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { (activity ?: app).startActivity(intent) }.isSuccess
    }

    /** Connects on first use; Play's auto-reconnection handles later drops (a failed call says store_unavailable, the next retries). */
    private suspend fun ready(): Boolean = connecting.withLock {
        client.isReady || suspendCancellableCoroutine { cont ->
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    if (cont.isActive) cont.resume(result.responseCode == BillingResponseCode.OK)
                }

                override fun onBillingServiceDisconnected() = Unit
            })
        }
    }

    override fun onActivityResumed(activity: Activity) {
        resumed = WeakReference(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

/** §9: Play's codes as the core tells them apart. Play doesn't separate "payments disabled": store_unavailable. */
private fun BillingResult.status() = StoreStatus(
    when (responseCode) {
        BillingResponseCode.OK -> StoreCode.OK
        BillingResponseCode.USER_CANCELED -> StoreCode.USER_CANCELED
        BillingResponseCode.ITEM_ALREADY_OWNED -> StoreCode.ITEM_ALREADY_OWNED
        BillingResponseCode.ITEM_UNAVAILABLE -> StoreCode.ITEM_UNAVAILABLE
        BillingResponseCode.SERVICE_DISCONNECTED, BillingResponseCode.SERVICE_UNAVAILABLE,
        BillingResponseCode.BILLING_UNAVAILABLE, BillingResponseCode.NETWORK_ERROR,
        -> StoreCode.UNAVAILABLE
        else -> StoreCode.OTHER
    },
    responseCode,
)

private fun Purchase.toStore(): StorePurchase? {
    val product = productsList.firstOrNull() ?: return null
    return StorePurchase(
        token = purchaseToken,
        productId = product.productId,
        state = when (purchaseState) {
            Purchase.PurchaseState.PURCHASED -> PurchaseState.PURCHASED
            Purchase.PurchaseState.PENDING -> PurchaseState.PENDING
            else -> PurchaseState.OTHER
        },
        acknowledged = isAcknowledged,
        autoRenewing = product.isAutoRenewing() == true,
        stamp = accountIdentifiers?.obfuscatedAccountId,
        purchaseTime = purchaseTime,
    )
}

private fun ProductDetails.toStore() = StoreProduct(
    id = productId,
    title = name,
    offers = subscriptionOfferDetails?.map { offer ->
        val phases = offer.pricingPhases.pricingPhaseList.map {
            PricePhase(it.formattedPrice, it.priceAmountMicros, it.priceCurrencyCode, it.billingPeriod)
        }
        StoreOffer(offer.offerId, offer.offerToken, phases)
    } ?: (oneTimePurchaseOfferDetailsList ?: listOfNotNull(oneTimePurchaseOfferDetails)).map {
        StoreOffer(it.offerId, it.offerToken, listOf(PricePhase(it.formattedPrice, it.priceAmountMicros, it.priceCurrencyCode, null)))
    },
)
