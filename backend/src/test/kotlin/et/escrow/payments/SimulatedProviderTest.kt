package et.escrow.payments

import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SimulatedProviderTest {
    private val wallet = PayoutDestination("telebirr:0911000000")

    private fun request(amount: String = "4950.00") = PayoutRequest(Ids.newId(), Money.parse(amount), wallet)

    @Test
    fun `succeed pays once and the lookup agrees`() {
        val provider = SimulatedProvider()
        val request = request()
        val result = provider.submitPayout(request)
        assertEquals(ProviderStatus.SUCCEEDED, result.status)
        assertEquals(result, provider.lookupPayout(request.reference))
        assertEquals(listOf(Money.parse("4950.00")), provider.paid().map { it.amount })
    }

    @Test
    fun `fail pays nothing and is reported as definitive`() {
        val provider = SimulatedProvider(SimulatedMode.FAIL)
        val request = request()
        val result = provider.submitPayout(request)
        assertEquals(ProviderStatus.FAILED, result.status)
        assertNull(result.providerReference)
        assertEquals(ProviderStatus.FAILED, provider.lookupPayout(request.reference).status)
        assertTrue(provider.paid().isEmpty())
    }

    @Test
    fun `timeout throws and the provider never received the payout`() {
        val provider = SimulatedProvider(SimulatedMode.TIMEOUT)
        val request = request()
        assertFailsWith<ProviderTimeoutException> { provider.submitPayout(request) }
        assertEquals(ProviderStatus.NOT_FOUND, provider.lookupPayout(request.reference).status)
        assertTrue(provider.payouts().isEmpty())
    }

    @Test
    fun `succeeded-but-timed-out throws although the money was paid`() {
        val provider = SimulatedProvider(SimulatedMode.SUCCEED_THEN_TIMEOUT)
        val request = request()
        assertFailsWith<ProviderTimeoutException> { provider.submitPayout(request) }
        val lookup = provider.lookupPayout(request.reference)
        assertEquals(ProviderStatus.SUCCEEDED, lookup.status)
        assertNotNull(lookup.providerReference)
        assertEquals(1, provider.paid().size)

        val repeat = provider.submitPayout(request)
        assertEquals(lookup, repeat, "a repeat gets the recorded outcome")
        assertEquals(1, provider.paid().size, "and never pays twice")
    }

    @Test
    fun `pending settles later either way`() {
        val provider = SimulatedProvider(SimulatedMode.PENDING)
        val paid = request()
        val refused = request()
        assertEquals(ProviderStatus.PENDING, provider.submitPayout(paid).status)
        assertEquals(ProviderStatus.PENDING, provider.submitPayout(refused).status)
        assertTrue(provider.paid().isEmpty())

        provider.settle(paid.reference, succeeded = true)
        provider.settle(refused.reference, succeeded = false)
        assertEquals(ProviderStatus.SUCCEEDED, provider.lookupPayout(paid.reference).status)
        assertEquals(ProviderStatus.FAILED, provider.lookupPayout(refused.reference).status)
        assertFailsWith<IllegalStateException> { provider.settle(paid.reference, succeeded = false) }
    }

    @Test
    fun `a scripted mode overrides the default for one payout`() {
        val provider = SimulatedProvider(SimulatedMode.SUCCEED)
        val scripted = request()
        provider.script(scripted.reference, SimulatedMode.FAIL)
        assertEquals(ProviderStatus.FAILED, provider.submitPayout(scripted).status)
        assertEquals(ProviderStatus.SUCCEEDED, provider.submitPayout(request()).status)
    }

    @Test
    fun `concurrent submissions of one payout pay it exactly once`() {
        val provider = SimulatedProvider()
        val request = request()
        val pool = Executors.newFixedThreadPool(8)
        val results =
            try {
                pool.invokeAll(List(50) { Callable { provider.submitPayout(request) } }).map { it.get() }
            } finally {
                pool.shutdownNow()
            }
        assertEquals(1, results.toSet().size)
        assertEquals(1, provider.paid().size)
    }

    @Test
    fun `reusing a reference for a different payout is rejected`() {
        val provider = SimulatedProvider()
        val request = request()
        provider.submitPayout(request)
        assertFailsWith<IllegalArgumentException> { provider.submitPayout(request.copy(amount = Money.parse("1.00"))) }
    }

    @Test
    fun `an unsupported destination or amount is refused without paying`() {
        val provider = SimulatedProvider()
        val card = PayoutRequest(Ids.newId(), Money.parse("10.00"), PayoutDestination("card:test-0001"))
        assertEquals(ProviderStatus.FAILED, provider.submitPayout(card).status)
        assertEquals(ProviderStatus.FAILED, provider.submitPayout(request("1000000.01")).status)
        assertTrue(provider.paid().isEmpty())
    }

    @Test
    fun `capabilities bound the destination scheme, the operation and the amount`() {
        val caps = SimulatedProvider.CAPABILITIES
        assertTrue(caps.canPayOut(wallet, Money.ofCentimes(1)))
        assertTrue(caps.canPayOut(wallet, Money.ofBirr(1_000_000)))
        assertTrue(!caps.canPayOut(wallet, Money.ofBirr(1_000_000) + Money.ofCentimes(1)))
        assertTrue(!caps.canPayOut(PayoutDestination("card:test-0001"), Money.ofBirr(1)))
        val lookupOnly = caps.copy(operations = setOf(ProviderOperation.PAYOUT_LOOKUP))
        assertTrue(!lookupOnly.canPayOut(wallet, Money.ofBirr(1)))
        assertFailsWith<IllegalArgumentException> { caps.copy(minPayout = Money.ZERO) }
        assertFailsWith<IllegalArgumentException> { caps.copy(maxPayout = Money.ofCentimes(0)) }
    }

    @Test
    fun `results carry a reference whenever money may have moved`() {
        assertFailsWith<IllegalArgumentException> { ProviderResult(ProviderStatus.SUCCEEDED) }
        assertFailsWith<IllegalArgumentException> { ProviderResult(ProviderStatus.PENDING, providerReference = " ") }
        ProviderResult(ProviderStatus.FAILED)
        ProviderResult(ProviderStatus.NOT_FOUND)
    }

    @Test
    fun `destinations are validated and redacted when printed`() {
        assertEquals("telebirr", wallet.scheme)
        assertEquals("telebirr:***", wallet.toString())
        for (bad in listOf("", "telebirr", "telebirr:", "Telebirr:09", "telebirr:09 11")) {
            assertFailsWith<IllegalArgumentException>(bad) { PayoutDestination(bad) }
        }
    }

    @Test
    fun `the registry finds providers by name and by capability`() {
        val simulated = SimulatedProvider()
        val bankOnly =
            SimulatedProvider(
                name = "bank_only",
                capabilities = SimulatedProvider.CAPABILITIES.copy(destinationSchemes = setOf("bank")),
            )
        val providers = PaymentProviders(listOf(simulated, bankOnly))
        assertEquals(setOf("simulated", "bank_only"), providers.names)
        assertEquals(simulated, providers.get("simulated"))
        assertFailsWith<UnknownProviderException> { providers.get("chapa") }
        assertEquals(listOf(simulated), providers.capableOfPayout(wallet, Money.ofBirr(10)))
        assertEquals(listOf(simulated, bankOnly), providers.capableOfPayout(PayoutDestination("bank:cbe:1000"), Money.ofBirr(10)))
    }

    @Test
    fun `provider names must be unique and valid`() {
        assertFailsWith<IllegalArgumentException> { PaymentProviders(listOf(SimulatedProvider(), SimulatedProvider())) }
        assertFailsWith<IllegalArgumentException> { PaymentProviders(listOf(SimulatedProvider(name = "Has Space"))) }
        assertTrue(PaymentProviders(emptyList()).names.isEmpty())
    }
}
