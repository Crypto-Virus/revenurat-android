# RevenuRat Android kit

Google Play purchases for native Kotlin/Compose apps, verified and owned by **RevenuRat**, the owner's own
purchase backend (`~/repos/revenuerat`). It is **not RevenueCat**. The behaviour is
`docs/kit-contract.md` in the RevenuRat repo, identical to `expo-iap-kit` and the Swift kit; this README
only covers what is Android-specific.

| Module | What |
|---|---|
| `:core` | Pure Kotlin: purchase state machine, durable queue, restore, cache, RevenuRat v1 HTTP, offer choice. Tested on the JVM against a fake Play store and a fake RevenuRat (`ConformanceTest`, the contract's §13 scenarios). |
| `:android` | Thin adapter: Play Billing 9.2.1, DataStore storage, the resumed Activity, foreground refresh. `RevenuRat.configure`. |

## Use it

```kotlin
// settings.gradle.kts of the app
includeBuild("../revenurat-android")
// app/build.gradle.kts
implementation("com.revenurat.kit:android")
```

```kotlin
// Application.onCreate: once per process
RevenuRat.configure(this, Config(
    products = listOf(ProductConfig("pro_yearly", ProductType.AUTO_RENEWABLE, listOf("pro"), FallbackPrice("$29.99", 29.99, "USD"))),
    apiKey = "pk_…", baseUrl = BuildConfig.REVENURAT_URL,
))
RevenuRat.kit.setAccount(userId) // the app's account UUID (Speed67: users.id); null on sign-out

@Composable
fun Paywall(kit: RevenuRatKit = RevenuRat.kit) {
    val state by kit.state.collectAsState()
    val scope = rememberCoroutineScope()
    var products by remember { mutableStateOf(emptyList<Product>()) }
    var note by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { products = kit.getProducts().products }
    if (state.status == Status.ACTIVE) return Text("Pro is on")
    if (state.ownedElsewhere.isNotEmpty()) Button({ scope.launch { kit.restore(RestoreMode.EXPLICIT) } }) { Text("Use it here") }
    for (p in products) Button(enabled = p.fromStore, onClick = { scope.launch {
        note = when (val r = kit.purchase(p.id)) {
            PurchaseResult.Queued -> "Purchase received, confirming…" // charged: never say "failed"
            PurchaseResult.Pending -> "Waiting for approval"
            PurchaseResult.OwnedElsewhere -> "Another account has this: tap Use it here"
            is PurchaseResult.Failed -> "Couldn't buy (${r.error})"
            else -> null
        }
    } }) { Text("${p.title} ${p.displayPrice}") }
    note?.let { Text(it) }
}
```

`kit.purchases` (a `SharedFlow`) reports every purchase RevenuRat recorded, whatever delivered it: pending
approvals, purchases from another device, queued ones once they go through. `Config(enabled = false)` is the
stub: it never touches Play Billing and still reads the cache and RevenuRat.

## Play specifics

- Every purchase is stamped `setObfuscatedAccountId(accountId)` (never the profile id). `setAccount` refuses
  anything but a UUID (`IllegalArgumentException("invalid_account")`).
- Offer: `purchase(id, offerId)` if given, else the free trial Play lists, else the discount, else the base
  plan. Play lists a *developer-determined* offer to every user, so the default would give it to everybody:
  don't create one in Play Console (the contract doesn't yet say how kits skip them).
- Buying a subscription while another of the app's subscriptions is active on the Play account replaces it
  (`WITH_TIME_PRORATION`), else Play bills both. If that one is stamped for another account and RevenuRat
  doesn't show it as this account's, `purchase()` answers `OwnedElsewhere` without the sheet.
- RevenuRat acknowledges subscriptions and non-consumables server-side; the kit consumes a consumable only
  after RevenuRat recorded it, and never finishes a refused purchase (Play refunds it after 3 days). Play
  lists a refused purchase until then: the kit remembers it and never queues or grants it again.
- A queued purchase grants for 3 days at most: Play refunds what nobody acknowledged by then.
- The purchase result comes from Play's `PurchasesUpdatedListener`, which always reports the sheet's outcome,
  so there is no 30 s timer (the user may take longer on the sheet).
- `purchase()` needs a resumed Activity (tracked for you); none → `Failed(UNKNOWN, storeCode = "5")`.
- Device-only mode (`Verification.NONE`) acknowledges right after the purchase settles; no consumables.

## Build and test

```sh
nice -n 10 ./gradlew test                    # core JVM tests
nice -n 10 ./gradlew :android:assembleRelease
```

Toolchain as the owner's apps: Gradle 9.8.1, AGP 9.4.1, Kotlin 2.4.21, compileSdk 37, minSdk 26.
