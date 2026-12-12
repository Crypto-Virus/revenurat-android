# RevenuRat Android kit

Google Play purchases for Kotlin apps (minSdk 24), verified by **RevenuRat**, the owner's own purchase backend (not
RevenueCat). Behaviour: [`docs/kit-contract.md`](../revenuerat/docs/kit-contract.md) in the RevenuRat repo, which wins
over this README.

## Install

```kotlin
// settings.gradle.kts. A local composite build: you get the commit checked out there.
includeBuild("../revenurat-android")
// app/build.gradle.kts
implementation("com.revenurat.kit:android")
```

## Use

**Configure** once per process, in `Application.onCreate`:

```kotlin
import com.revenurat.kit.*
import com.revenurat.kit.android.RevenuRat

RevenuRat.configure(this, Config(
    apiKey = "pk_…",                      // public key; secret keys are refused
    baseUrl = BuildConfig.REVENURAT_URL,  // http(s); a blank key or URL throws: skip configure when either is unset
    products = listOf(ProductConfig("pro_yearly", ProductType.AUTO_RENEWABLE,
        entitlements = listOf("pro"),     // RevenuRat's name, for the kit's provisional grants
        fallbackPrice = FallbackPrice("$29.99", 29.99, "USD"))),
))
val kit = RevenuRat.kit // anywhere after configure
```

**Set the account** on every sign-in change (it flushes the queue and runs the automatic restore):

```kotlin
kit.setAccount(user.id) // the app's account UUID; null on sign-out
```

**Buy** (suspending):

```kotlin
val products = kit.getProducts().products // never fails; fromStore == false is a fallback price, not buyable

// purchase(id, offerId) picks that Play offer; default: free trial, else discount, else base plan
note = when (val r = kit.purchase("pro_yearly")) {
    is PurchaseResult.Purchased -> null
    PurchaseResult.Queued -> "Purchase received, confirming…" // the store charged: never say "failed"
    PurchaseResult.Pending -> "Waiting for approval"
    PurchaseResult.OwnedElsewhere -> "Another account has this: tap Use it here"
    PurchaseResult.Cancelled -> null
    is PurchaseResult.Failed -> "Couldn't buy (${r.error})"
}
```

**Restore:** the automatic restore never moves a purchase between accounts; what another account holds lands in
`state.ownedElsewhere`. `EXPLICIT` moves it here: call it only from a user tap (Restore, or "Use it here").

```kotlin
if (state.ownedElsewhere.isNotEmpty()) {
    Button(onClick = { scope.launch { kit.restore(RestoreMode.EXPLICIT) } }) { Text("Use it here") }
}
```

**Read state** (a `StateFlow<KitState>`):

```kotlin
val state by kit.state.collectAsState()
val isPro = state.entitlements["pro"]?.active == true
```

Also: `kit.purchases` (`SharedFlow`), `manageSubscriptions()`; `Config` `analytics`, `verification =
Verification.NONE` (no server), `enabled = false` (kill switch).

## Rules

- The account id is the app's own account UUID, never a Google or device id; anything else throws.
- Never acknowledge or consume a purchase yourself or let another billing library do it: RevenuRat acknowledges, and
  the kit consumes only after RevenuRat recorded it.
- `Queued` means the store charged: show "confirming", never "failed".
- The kit's state gates the UI only. The app's server owns value (Pro, gems), credited from RevenuRat's webhooks,
  never from `kit.purchases`.
- Don't create developer-determined offers in Play Console: Play lists them to every user, so the kit's default
  offer choice would give them to everybody.

The rest is in the contract.

## Tests

`nice -n 10 ./gradlew test`
