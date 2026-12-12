package com.revenurat.kit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The kit contract's conformance scenarios (§13), against a fake Play store and a fake RevenuRat. */
@OptIn(ExperimentalCoroutinesApi::class)
class ConformanceTest {
    private fun TestScope.collect(kit: RevenuRatKit) =
        mutableListOf<PurchaseEvent>().also { list -> backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { kit.purchases.toList(list) } }

    /** §13.1 */
    @Test
    fun revenuratDownAtPurchaseQueuesWithAProvisionalGrantThenRecordsOnceAfterRelaunch() = runTest {
        val h = Harness(this)
        val kit = h.kit()
        kit.setAccount(A)
        advanceUntilIdle()
        h.server.down = true
        assertEquals(PurchaseResult.Queued, kit.purchase(MONTHLY))
        assertEquals(4, h.server.receipts().size, "one flush = 4 attempts")
        assertEquals(Status.ACTIVE, kit.state.value.status, "provisional grant for the stamped account")
        assertTrue(h.queue!!.contains("token-1"))
        assertTrue(!h.store.owned.single().acknowledged)

        h.server.down = false
        h.server.requests.clear()
        val relaunched = h.kit()
        val reported = collect(relaunched)
        relaunched.setAccount(A)
        advanceUntilIdle()
        // The stored queue and Play's unacknowledged row are the same purchase: one POST.
        assertEquals(1, h.server.receipts().size)
        assertEquals("[]", h.queue)
        assertTrue(h.store.owned.single().acknowledged, "RevenuRat acknowledged it")
        assertEquals(StateSource.REVENURAT, relaunched.state.value.source)
        assertEquals(Status.ACTIVE, relaunched.state.value.status)
        assertEquals(listOf(Via.QUEUE), reported.map { it.via })
        assertEquals(1, h.count("iap_purchase_completed"))
    }

    /** §13.2: Play delivering the purchase twice makes one POST, one consume and one onPurchase. */
    @Test
    fun oneTransactionDeliveredTwiceIsSubmittedFinishedAndReportedOnce() = runTest {
        val h = Harness(this)
        val kit = h.kit()
        val reported = collect(kit)
        kit.setAccount(A)
        advanceUntilIdle()
        h.store.deliveries = 2
        assertIs<PurchaseResult.Purchased>(kit.purchase(GEMS))
        advanceUntilIdle()
        assertEquals(1, h.server.receipts().size)
        assertEquals(listOf("token-1"), h.store.consumed)
        assertEquals(1, reported.size)
        assertEquals(1, h.count("iap_purchase_completed"))
    }

    /** §13.3 */
    @Test
    fun aDeliveryBeforeSetAccountWaitsUnfinishedThenGoesToItsStampsAccount() = runTest {
        val h = Harness(this)
        val kit = h.kit()
        assertFailsWith<IllegalArgumentException> { kit.setAccount("guest-42") }
        advanceUntilIdle()
        h.store.deliver(h.store.buy(GEMS, stamp = A))
        advanceUntilIdle()
        assertTrue(h.server.receipts().isEmpty())
        assertTrue(h.store.consumed.isEmpty())
        assertEquals(Status.UNKNOWN, kit.state.value.status)

        kit.setAccount(B.uppercase())
        advanceUntilIdle()
        assertEquals(listOf(A), h.server.receiptAccounts())
        assertEquals(listOf("token-1"), h.store.consumed)
        assertEquals(B, kit.state.value.accountId)
    }

    /** §13.4: Play PENDING. */
    @Test
    fun aPendingPurchaseGrantsNothingUntilApprovedThroughTheListener() = runTest {
        val h = Harness(this)
        val kit = h.kit()
        val reported = collect(kit)
        kit.setAccount(A)
        advanceUntilIdle()
        h.store.nextState = PurchaseState.PENDING
        assertEquals(PurchaseResult.Pending, kit.purchase(LIFETIME))
        advanceUntilIdle()
        assertTrue(h.server.receipts().isEmpty())
        assertEquals(Status.INACTIVE, kit.state.value.status)

        h.store.approve("token-1")
        advanceUntilIdle()
        assertEquals(1, h.server.receipts().size)
        assertEquals(Status.ACTIVE, kit.state.value.status)
        assertEquals(listOf(Via.LISTENER), reported.map { it.via })
    }

    /** §13.5 and §9: what each RevenuRat answer does to the purchase, its queue entry and its grant. */
    @Test
    fun purchasesFinishOnlyAfterRevenuRatRecordedThemAndRefusalsDropOnlyDefinitiveOnes() = runTest {
        class Case(val status: Int, val code: String?, val expected: PurchaseResult?, val kept: Boolean)
        val cases = listOf(
            Case(200, null, null, kept = false),
            Case(409, "owned_by_other_user", PurchaseResult.OwnedElsewhere, kept = false),
            Case(400, "invalid_purchase_token", PurchaseResult.Failed(KitError.SERVER_REFUSED, "invalid_purchase_token"), kept = false),
            Case(503, "product_not_configured", PurchaseResult.Queued, kept = true),
            Case(400, "store_not_configured", PurchaseResult.Queued, kept = true),
        )
        for (case in cases) {
            for (product in listOf(GEMS, LIFETIME)) {
                val h = Harness(this)
                val kit = h.kit()
                kit.setAccount(A)
                advanceUntilIdle()
                if (case.status != 200) h.server.receiptAnswer = HttpResponse(case.status, """{"error":"x","code":"${case.code}"}""")
                val result = kit.purchase(product)
                val label = "${case.status} ${case.code} $product"
                if (case.expected == null) assertIs<PurchaseResult.Purchased>(result, label) else assertEquals(case.expected, result, label)
                assertEquals(case.kept, h.queue != "[]", label)
                assertEquals(product == GEMS && case.status == 200, h.store.consumed.isNotEmpty(), label)
                assertTrue(h.store.acknowledged.isEmpty(), "RevenuRat acknowledges, never the kit: $label")
                if (product == LIFETIME) {
                    val granted = case.kept || case.status == 200
                    assertEquals(granted, kit.state.value.status == Status.ACTIVE, "provisional grant, withdrawn on refusal: $label")
                }
            }
        }
    }

    /** §13.6 */
    @Test
    fun switchingAccountsDropsTheOldAccountsCacheAndLateAnswersButStillSendsItsStampedPurchases() = runTest {
        val h = Harness(this)
        h.server.record("old-token", A, MONTHLY)
        val kit = h.kit()
        kit.setAccount(A)
        advanceUntilIdle()
        assertEquals(Status.ACTIVE, kit.state.value.status)
        assertTrue(h.storage.map["revenurat.cache"]!!.contains(A))

        // A's refresh is still in flight when B signs in.
        val gate = CompletableDeferred<Unit>().also { h.server.gates[A] = it }
        h.now += 6 * 60_000
        kit.onForeground()
        runCurrent()
        kit.setAccount(B)
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(B, kit.state.value.accountId)
        assertEquals(Status.INACTIVE, kit.state.value.status)
        assertTrue(kit.state.value.entitlements.isEmpty())
        assertTrue(h.storage.map["revenurat.cache"]?.contains(A) != true, "A's cache is deleted")

        h.store.deliver(h.store.buy(LIFETIME, stamp = A))
        advanceUntilIdle()
        assertEquals(A, h.server.receiptAccounts().last())
        assertEquals(Status.INACTIVE, kit.state.value.status, "A's purchase never shows for B")
    }

    /** §13.7, and §4.1's guard when the restore couldn't tell (RevenuRat unreachable): the stamp decides. */
    @Test
    fun aSubscriptionOwnedElsewhereMovesOnAnExplicitRestoreThenCoolsDown() = runTest {
        val h = Harness(this)
        val token = h.store.buy(MONTHLY, stamp = A, acknowledged = true).token
        h.server.record(token, A, MONTHLY)
        h.server.down = true
        val kit = h.kit()
        kit.setAccount(B)
        advanceUntilIdle()
        // B's restore failed, so nothing says A owns it, but A's stamp does: no sheet that would replace A's plan.
        assertEquals(PurchaseResult.OwnedElsewhere, kit.purchase(YEARLY))
        assertTrue(h.store.launches.isEmpty())

        h.server.down = false
        assertIs<RestoreResult.Ok>(kit.restore(RestoreMode.AUTO))
        assertEquals(listOf(MONTHLY), kit.state.value.ownedElsewhere)
        assertEquals(Status.INACTIVE, kit.state.value.status)
        // Buying another plan would make Play change A's subscription and RevenuRat refuse after the charge.
        assertEquals(PurchaseResult.OwnedElsewhere, kit.purchase(YEARLY))
        assertTrue(h.store.launches.isEmpty())

        val moved = assertIs<RestoreResult.Ok>(kit.restore(RestoreMode.EXPLICIT))
        assertEquals(listOf(RestoreItem(MONTHLY, RestoreOutcome.TRANSFERRED)), moved.items)
        assertEquals(Status.ACTIVE, kit.state.value.status)
        assertTrue(kit.state.value.ownedElsewhere.isEmpty())

        h.now += 5 * DAY
        kit.setAccount(A)
        advanceUntilIdle()
        val back = assertIs<RestoreResult.Ok>(kit.restore(RestoreMode.EXPLICIT))
        assertEquals(RestoreOutcome.COOLDOWN, back.items.single().outcome)
        assertEquals("2027-01-11T00:00:00Z", back.items.single().cooldownUntil)
        assertEquals(Status.INACTIVE, kit.state.value.status)

        // Moved to B with A's stamp still on it: B may change that plan.
        kit.setAccount(B)
        advanceUntilIdle()
        assertIs<PurchaseResult.Purchased>(kit.purchase(YEARLY))
        assertEquals(token, h.store.launches.single().replacing?.token)
    }

    /** §13.8, and the limits of a provisional grant. */
    @Test
    fun offlineTheCacheHoldsUntilExpiryPlusThreeDaysAndOnlyThisAccountsStorePurchasesGrant() = runTest {
        val h = Harness(this)
        h.server.record("paid", A, MONTHLY)
        h.kit().setAccount(A)
        advanceUntilIdle()

        // Play failing at launch (disabled, updating) doesn't skip the launch refresh from RevenuRat.
        h.store.online = false
        val playDown = h.kit()
        playDown.setAccount(A)
        advanceUntilIdle()
        assertEquals(StateSource.REVENURAT, playDown.state.value.source)
        h.store.online = true

        h.server.down = true
        h.store.buy(YEARLY, stamp = B, acknowledged = true) // someone else's subscription on this Play account
        h.now = T0 + 12 * DAY // EXPIRES + 2 days
        val kit = h.kit()
        kit.setAccount(A)
        advanceUntilIdle()
        assertEquals(Status.ACTIVE, kit.state.value.status)
        assertEquals(StateSource.CACHE, kit.state.value.source)

        h.now = T0 + 13 * DAY + 1
        kit.onForeground()
        advanceUntilIdle()
        assertEquals(Status.INACTIVE, kit.state.value.status, "B's stamp never grants A")

        // Play's own subscription stamped for A does grant A while RevenuRat is unreachable.
        h.store.buy(MONTHLY, stamp = A, acknowledged = true)
        val relaunched = h.kit()
        relaunched.setAccount(A)
        advanceUntilIdle()
        assertEquals(StateSource.STORE, relaunched.state.value.source)
        assertEquals(Status.ACTIVE, relaunched.state.value.status)

        // RevenuRat's host stays blocked: a queued purchase grants until Play refunds it, unacknowledged, on day 3.
        h.store.owned.clear()
        assertEquals(PurchaseResult.Queued, relaunched.purchase(LIFETIME))
        assertEquals(Status.ACTIVE, relaunched.state.value.status)
        h.now += 3 * DAY
        h.store.owned.clear()
        val refunded = h.kit()
        refunded.setAccount(A)
        advanceUntilIdle()
        assertEquals(Status.INACTIVE, refunded.state.value.status)
        assertTrue(h.queue!!.contains(LIFETIME), "the entry itself is never dropped")
    }

    /** §7's offline end read from RevenuRat's ISO dates, offset included. */
    @Test
    fun offlineGraceEndsThreeDaysAfterAZuluOrOffsetExpiry() = runTest {
        val cases = listOf(
            "2026-12-22T00:00:00.000Z" to T0 + 13 * DAY, // RevenuRat's own form (toISOString)
            "2026-12-22T00:00:00+02:00" to T0 + 13 * DAY - 2 * 3_600_000L,
        )
        for ((expires, end) in cases) {
            val h = Harness(this)
            h.server.expires = expires
            h.server.record("paid", A, MONTHLY)
            h.kit().setAccount(A)
            advanceUntilIdle()

            h.server.down = true
            h.now = end - 1
            val kit = h.kit()
            kit.setAccount(A)
            advanceUntilIdle()
            assertEquals(Status.ACTIVE, kit.state.value.status, expires)
            h.now = end
            kit.onForeground()
            advanceUntilIdle()
            assertEquals(Status.INACTIVE, kit.state.value.status, expires)
        }
    }

    /** minSdk is 24 and java.time needs 26: there it throws, and an unread expiry would keep a lapsed grant forever. */
    @Test
    fun theCoreNeverTouchesJavaTime() {
        val classes = File(RevenuRatKit::class.java.protectionDomain.codeSource.location.toURI()).walk().filter { it.extension == "class" }.toList()
        assertTrue(classes.any { it.name == "RevenuRatKit.class" }, "the core's compiled classes")
        assertEquals(emptyList(), classes.filter { "java/time/" in it.readText(Charsets.ISO_8859_1) }.map { it.name })
    }

    /** §9: Play lists a refused purchase unacknowledged until its refund; no launch queues, sends or grants it again. */
    @Test
    fun aRefusedPurchaseStaysRefusedAcrossLaunches() = runTest {
        val h = Harness(this)
        h.server.record("token-1", B, MONTHLY) // the token is B's: 409
        val kit = h.kit()
        kit.setAccount(A)
        advanceUntilIdle()
        assertEquals(PurchaseResult.OwnedElsewhere, kit.purchase(MONTHLY))
        assertEquals(listOf(MONTHLY), kit.state.value.ownedElsewhere, "Use it here")

        h.server.down = true
        val offline = h.kit()
        offline.setAccount(A)
        advanceUntilIdle()
        assertEquals(Status.INACTIVE, offline.state.value.status, "neither a queued nor a store grant")

        h.server.down = false
        val online = h.kit()
        online.setAccount(A)
        advanceUntilIdle()
        assertEquals(1, h.server.receipts().size, "never sent again")
        assertEquals(listOf(MONTHLY), online.state.value.ownedElsewhere, "and still after the launch restore")
    }

    /** A consumable never gets stuck unconsumed: Play's "already owned" sends this account's own, a lost consume answer still finishes. */
    @Test
    fun gemsPlaySaysAreAlreadyOwnedAreSentAndALostConsumeAnswerStillFinishes() = runTest {
        val h = Harness(this)
        val kit = h.kit()
        kit.setAccount(A)
        advanceUntilIdle()
        h.server.down = true
        assertEquals(PurchaseResult.Queued, kit.purchase(GEMS))

        h.server.down = false
        assertIs<PurchaseResult.Purchased>(kit.purchase(GEMS), "not owned_elsewhere")
        assertEquals(listOf("token-1"), h.store.consumed)
        assertEquals("[]", h.queue)

        h.store.consumeAnswerLost = true
        assertIs<PurchaseResult.Purchased>(kit.purchase(GEMS))
        assertEquals("[]", h.queue, "Play no longer lists it: consumed")
    }

    /** §4.2: the stamp, the offer (requested, else trial, else discount, else base) and the plan change. */
    @Test
    fun aPurchaseIsStampedTakesTheRightOfferAndReplacesTheOtherPlan() = runTest {
        val h = Harness(this)
        val base = StoreOffer(null, "yearly:base", listOf(phase(29_990_000, "P1Y")))
        val discount = StoreOffer("half-off", "yearly:half", listOf(phase(14_990_000, "P1Y"), phase(29_990_000, "P1Y")))
        val trial = StoreOffer("free-week", "yearly:trial", listOf(phase(0, "P1W"), phase(29_990_000, "P1Y")))
        h.store.catalog[YEARLY] = StoreProduct(YEARLY, "Pro", listOf(base, discount, trial))
        val monthly = h.store.buy(MONTHLY, stamp = A, acknowledged = true)
        h.server.record(monthly.token, A, MONTHLY)
        val kit = h.kit()
        kit.setAccount(A)
        advanceUntilIdle()

        assertIs<PurchaseResult.Purchased>(kit.purchase(YEARLY))
        val request = h.store.launches.single()
        assertEquals("yearly:trial", request.offerToken)
        assertEquals(A, request.accountId)
        assertEquals(monthly.token, request.replacing?.token, "else Play bills both plans")

        val product = h.store.catalog.getValue(YEARLY)
        assertEquals(discount, product.copy(offers = listOf(base, discount)).chooseOffer(null))
        assertEquals(base, product.copy(offers = listOf(base)).chooseOffer(null))
        assertEquals(discount, product.chooseOffer("half-off"))
        assertNull(product.chooseOffer("gone"))
        assertEquals(PurchaseResult.Failed(KitError.PRODUCT_UNAVAILABLE), kit.purchase(YEARLY, "gone"))
    }

    /** §10: no server; Play acknowledges right away, and a stale offline negative never lowers a cached grant. */
    @Test
    fun deviceOnlyAcknowledgesAtOnceAndKeepsItsGrantThroughAStaleOfflineStore() = runTest {
        val h = Harness(this)
        val products = PRODUCTS.filter { it.type != ProductType.CONSUMABLE }
        val kit = h.kit(Verification.NONE, products)
        kit.setAccount(A)
        advanceUntilIdle()
        assertIs<PurchaseResult.Purchased>(kit.purchase(MONTHLY))
        assertEquals(listOf("token-1"), h.store.acknowledged)
        assertEquals(Status.ACTIVE, kit.state.value.status)
        assertTrue(h.server.requests.isEmpty())

        h.store.owned.clear() // Play's stale offline copy reads lapsed
        h.store.catalogOnline = false
        val relaunched = h.kit(Verification.NONE, products)
        advanceUntilIdle()
        relaunched.setAccount(A) // the app's sign-in loads after launch
        advanceUntilIdle()
        assertEquals(Status.ACTIVE, relaunched.state.value.status)

        h.store.catalogOnline = true // the store answers: now its negative counts
        relaunched.onForeground()
        advanceUntilIdle()
        assertEquals(Status.INACTIVE, relaunched.state.value.status)
    }

    /** A baseUrl no request can use fails at configure, like a missing pk_ key, not in the first background request. */
    @Test
    fun aBlankOrSchemelessBaseUrlFailsAtConfigure() = runTest {
        val h = Harness(this)
        for (url in listOf(null, "", "  ", "revenurat.test", "ftp://revenurat.test")) {
            assertFailsWith<IllegalArgumentException>("$url") { h.kit(baseUrl = url) }
        }
    }

    /** A request failing with anything but an IOException is RevenuRat unreachable: queued and retried, never a crash. */
    @Test
    fun aRequestThatThrowsIsUnreachableAndNeverCrashesTheApp() = runTest {
        val h = Harness(this)
        h.server.broken = IllegalArgumentException("Expected URL scheme 'http' or 'https'")
        val kit = h.kit()
        kit.setAccount(A) // the launch restore
        advanceUntilIdle()
        assertEquals(PurchaseResult.Queued, kit.purchase(LIFETIME))
        h.store.deliver(h.store.buy(GEMS, stamp = A)) // the listener's flush
        advanceUntilIdle()
        assertEquals(Status.ACTIVE, kit.state.value.status, "provisional grant")
        assertEquals(2, h.store.owned.size)

        h.server.broken = null
        kit.onForeground()
        advanceUntilIdle()
        assertEquals("[]", h.queue)
        assertEquals(StateSource.REVENURAT, kit.state.value.source)
        assertEquals(Status.ACTIVE, kit.state.value.status)
    }
}
