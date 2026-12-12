package com.revenurat.kit

internal enum class OfferKind { TRIAL, DISCOUNT, BASE }

/** Play lists only the offers this account can take, so a listed trial is one it can start. */
internal val StoreOffer.kind: OfferKind
    get() = when {
        offerId == null -> OfferKind.BASE
        phases.firstOrNull()?.priceMicros == 0L -> OfferKind.TRIAL
        else -> OfferKind.DISCOUNT
    }

/** `offerId` when given (null if Play doesn't list it), else the free trial, else the discount, else the base plan. */
internal fun StoreProduct.chooseOffer(offerId: String?): StoreOffer? =
    if (offerId != null) {
        offers.firstOrNull { it.offerId == offerId }
    } else {
        OfferKind.entries.firstNotNullOfOrNull { kind -> offers.firstOrNull { it.kind == kind } }
    }

/** The price the product renews at (one-time: its price). */
internal val StoreProduct.regularPhase: PricePhase?
    get() = (offers.firstOrNull { it.kind == OfferKind.BASE } ?: offers.firstOrNull())?.phases?.lastOrNull()

/** Null when Play can't sell it: a subscription with no offers has an inactive base plan. */
internal fun StoreProduct.toProduct(config: ProductConfig): Product? {
    val regular = regularPhase ?: return null
    val intro = chooseOffer(null)
        ?.takeIf { config.type == ProductType.AUTO_RENEWABLE && it.kind != OfferKind.BASE }
        ?.let { offer ->
            val phase = offer.phases.first()
            val kind = if (offer.kind == OfferKind.TRIAL) IntroOffer.Kind.TRIAL else IntroOffer.Kind.DISCOUNT
            IntroOffer(kind, phase.period, phase.displayPrice)
        }
    return Product(
        id = id,
        type = config.type,
        title = title,
        displayPrice = regular.displayPrice,
        price = regular.priceMicros / 1_000_000.0,
        currency = regular.currency,
        period = regular.period,
        introOffer = intro,
        introEligible = if (intro != null) true else null,
        fromStore = true,
    )
}

internal fun ProductConfig.fallbackProduct(): Product? = fallbackPrice?.let {
    Product(id, type, id, it.displayPrice, it.price, it.currency, null, null, null, fromStore = false)
}
