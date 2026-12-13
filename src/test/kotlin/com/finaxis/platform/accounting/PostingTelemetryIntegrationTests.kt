package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.config.AccountingObservabilityGuard
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture.Tenant
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import io.micrometer.core.instrument.MeterRegistry
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The posting path's telemetry against the real [MeterRegistry] and PostgreSQL (ADR 0052).
 *
 * The registry is shared by the whole test context, so every assertion reads a delta: a counter
 * before a scenario is subtracted from the same counter after it. Each scenario runs for its own
 * tenant, and the posting goes through [PostingTransactions], the entry a product module uses, so
 * the transaction counters are the ones production increments.
 *
 * The sentinel scan at the end posts a narrative, a source reference, an account code and an amount
 * that are unique to it, then searches the text of every registered meter for them, for any UUID
 * and for any e-mail address. The meter registry is the one place a leak would be exported from,
 * so it is searched whole, not sampled.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingTelemetryIntegrationTests(
    private val postingTransactions: PostingTransactions,
    private val postingService: PostingService,
    private val engine: PostingEngine,
    private val meterRegistry: MeterRegistry,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val posting = PostingTenantFixture(dsl, organisationProvisioningService, engine, ACTOR)
    private val schema = JournalSchemaFixture(dsl)

    @Test
    fun `a posting counts one attempt and one committed transaction`() {
        val tenant = posting.provisionTenant("telemetry-post-once")

        val delta =
            measure(
                attempts("standard", "posted"),
                transactions("attempt"),
                transactions("committed"),
                transactions("refused"),
            ) {
                posting.inContext(tenant) {
                    postingTransactions.execute("A deposit") {
                        posting.post(tenant, reference = "tel-once")
                    }
                }
            }

        assertEquals(1.0, delta.getValue(attempts("standard", "posted")))
        assertEquals(1.0, delta.getValue(transactions("attempt")))
        assertEquals(1.0, delta.getValue(transactions("committed")))
        assertEquals(0.0, delta.getValue(transactions("refused")))
    }

    @Test
    fun `the same source posted twice counts a replay and a second committed transaction`() {
        val tenant = posting.provisionTenant("telemetry-replay")
        posting.inContext(tenant) {
            postingTransactions.execute("A deposit") {
                posting.post(tenant, reference = "tel-twice")
            }
        }

        var replayed = false
        val delta =
            measure(
                attempts("standard", "replayed"),
                attempts("standard", "posted"),
                transactions("attempt"),
                transactions("committed"),
            ) {
                replayed =
                    posting
                        .inContext(tenant) {
                            postingTransactions.execute("A deposit") {
                                posting.post(tenant, reference = "tel-twice")
                            }
                        }.replayed
            }

        assertTrue(replayed, "the second post is the replay of the first")
        assertEquals(1.0, delta.getValue(attempts("standard", "replayed")))
        assertEquals(0.0, delta.getValue(attempts("standard", "posted")))
        assertEquals(1.0, delta.getValue(transactions("attempt")))
        assertEquals(
            1.0,
            delta.getValue(transactions("committed")),
            "a replay returns normally, so its transaction commits",
        )
    }

    @Test
    fun `a posting into a closed period counts a rejection and a refused transaction`() {
        val tenant = posting.provisionTenant("telemetry-closed")
        setPeriodStatus(tenant, "CLOSED")

        var refusal: ConflictException? = null
        val delta =
            measure(
                rejections("standard", "period_closed"),
                attempts("standard", "rejected"),
                transactions("refused"),
                transactions("committed"),
            ) {
                refusal =
                    assertFailsWith<ConflictException> {
                        posting.inContext(tenant) {
                            postingTransactions.execute("A deposit") {
                                posting.post(tenant, reference = "tel-closed")
                            }
                        }
                    }
            }

        assertEquals(PostingErrorCodes.PERIOD_CLOSED, refusal?.code)
        assertEquals(1.0, delta.getValue(rejections("standard", "period_closed")))
        assertEquals(1.0, delta.getValue(attempts("standard", "rejected")))
        assertEquals(1.0, delta.getValue(transactions("refused")))
        assertEquals(0.0, delta.getValue(transactions("committed")))
    }

    @Test
    fun `an event with no posting rule counts a rule_not_found rejection`() {
        val tenant = posting.provisionTenant("telemetry-unknown-event")

        var refusal: InvalidOperationException? = null
        val delta =
            measure(rejections("standard", "rule_not_found"), transactions("refused")) {
                refusal =
                    assertFailsWith<InvalidOperationException> {
                        posting.inContext(tenant) {
                            postingTransactions.execute("An unknown event") {
                                postingService.post(
                                    command(
                                        tenant,
                                        eventCode = "NO_SUCH_EVENT",
                                        reference = "tel-unknown",
                                    ),
                                )
                            }
                        }
                    }
            }

        assertEquals(PostingErrorCodes.POSTING_RULE_NOT_FOUND, refusal?.code)
        assertEquals(1.0, delta.getValue(rejections("standard", "rule_not_found")))
        assertEquals(1.0, delta.getValue(transactions("refused")))
    }

    @Test
    fun `every accounting meter carries only the allow-listed tag keys`() {
        val tenant = posting.provisionTenant("telemetry-tags")
        posting.inContext(tenant) {
            postingTransactions.execute("A deposit") {
                posting.post(tenant, reference = "tel-tags")
            }
        }

        val accounting = meterRegistry.meters.filter { it.id.name.startsWith(ACCOUNTING_PREFIX) }
        assertTrue(accounting.isNotEmpty(), "the posting must have registered accounting meters")
        val offending =
            accounting.flatMap { meter ->
                meter.id.tags
                    .map { it.key }
                    .filter { it !in AccountingObservabilityGuard.ALLOWED_TAG_KEYS }
                    .map { "${meter.id.name}:$it" }
            }
        assertEquals(
            emptyList(),
            offending,
            "a tag key outside the allow-list reached the registry",
        )
    }

    @Test
    fun `no meter carries a narrative, reference, account code, amount, identifier or e-mail`() {
        val tenant = posting.provisionTenant("telemetry-sentinel")
        val sentinelAccount = schema.insertAccount(tenant.organisationId, SENTINEL_ACCOUNT, "ASSET")

        posting.inContext(tenant) {
            postingTransactions.execute("A sentinel deposit") {
                engine.post(sentinelRequest(tenant, SENTINEL_REFERENCE)) {
                    sentinelLegs(tenant, sentinelAccount)
                }
            }
        }
        // A refused posting carries the same free text, so the refusal counters are
        // searched too.
        setPeriodStatus(tenant, "CLOSED")
        assertFailsWith<ConflictException> {
            posting.inContext(tenant) {
                postingTransactions.execute("A sentinel refused deposit") {
                    engine.post(sentinelRequest(tenant, "$SENTINEL_REFERENCE-refused")) {
                        sentinelLegs(tenant, sentinelAccount)
                    }
                }
            }
        }

        val text = meterText()
        listOf(
            SENTINEL_NARRATIVE,
            SENTINEL_REFERENCE,
            SENTINEL_ACCOUNT,
            SENTINEL_AMOUNT,
            SENTINEL_EMAIL,
            tenant.organisationId.toString(),
        ).forEach { value ->
            assertTrue(!text.contains(value), "a meter carries the sentinel '$value'")
        }
        assertTrue(UUID_PATTERN.find(text) == null, "a meter carries a UUID")
        assertTrue(EMAIL_PATTERN.find(text) == null, "a meter carries an e-mail address")
        assertTrue(DECIMAL_PATTERN.find(text) == null, "a meter carries a decimal amount")
    }

    private fun sentinelRequest(
        tenant: Tenant,
        reference: String,
    ) = LedgerPostingRequest(
        context = posting.context(tenant),
        source =
            AccountingSourceReference(
                "savings",
                "SAVINGS_DEPOSIT",
                UUID.nameUUIDFromBytes(reference.toByteArray()),
                reference,
            ),
        eventCode = "SAVINGS_DEPOSIT",
        entryType = JournalEntryType.STANDARD,
        dates = PostingDateRequest(),
        narrative = "$SENTINEL_NARRATIVE $SENTINEL_EMAIL",
        financialFacts = listOf(FinancialFact("AMOUNT", amount(SENTINEL_AMOUNT))),
    )

    private fun sentinelLegs(
        tenant: Tenant,
        sentinelAccount: UUID,
    ): ResolvedLegs =
        ResolvedLegs(
            posting.legs(tenant, SENTINEL_AMOUNT, debitAccount = sentinelAccount),
            null,
        )

    private fun command(
        tenant: Tenant,
        eventCode: String,
        reference: String,
    ) = PostFinancialFactsCommand(
        context = posting.context(tenant),
        source = posting.source(reference),
        intent =
            PostingIntent.Facts(
                eventCode = eventCode,
                facts = listOf(FinancialFact("AMOUNT", amount("500.00"))),
            ),
    )

    private fun amount(value: String) = MonetaryAmount(BigDecimal(value), "KES")

    private fun setPeriodStatus(
        tenant: Tenant,
        status: String,
    ) {
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, status)
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(tenant.periodId))
            .execute()
    }

    /**
     * Reads each counter before and after [action], and returns what each one grew by. A counter
     * not yet registered reads as zero, so a scenario that creates it is measured from zero.
     */
    private fun measure(
        vararg counters: Counter,
        action: () -> Unit,
    ): Map<Counter, Double> {
        val before = counters.associateWith { it.read(meterRegistry) }
        action()
        return counters.associateWith { it.read(meterRegistry) - before.getValue(it) }
    }

    /**
     * The text of every accounting meter: its name, tags, unit and description. Other meters
     * (JVM, pool, broker, scheduler) carry versions and identifiers that are not accounting data,
     * so the sentinel scan is scoped to `finaxis.accounting.`.
     */
    private fun meterText(): String =
        meterRegistry.meters
            .filter { it.id.name.startsWith(ACCOUNTING_PREFIX) }
            .joinToString("\n") { meter ->
                buildString {
                    append(meter.id.name)
                    meter.id.tags.forEach {
                        append(' ').append(it.key).append('=').append(it.value)
                    }
                    meter.id.baseUnit?.let { append(' ').append(it) }
                    meter.id.description?.let { append(' ').append(it) }
                }
            }

    /** One counter, named with the tags a scenario reads it by. */
    private data class Counter(
        val name: String,
        val tags: List<String>,
    ) {
        fun read(registry: MeterRegistry): Double =
            registry
                .find(name)
                .tags(*tags.toTypedArray())
                .counter()
                ?.count() ?: 0.0
    }

    private fun attempts(
        entry: String,
        outcome: String,
    ) = Counter(ATTEMPTS, listOf("entry_type", entry, "outcome", outcome))

    private fun rejections(
        entry: String,
        reason: String,
    ) = Counter(REJECTIONS, listOf("entry_type", entry, "reason", reason))

    private fun transactions(outcome: String) = Counter(TRANSACTIONS, listOf("outcome", outcome))

    private companion object {
        val ACTOR: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        const val ATTEMPTS = "finaxis.accounting.posting.attempts"
        const val REJECTIONS = "finaxis.accounting.posting.rejections"
        const val TRANSACTIONS = "finaxis.accounting.posting.transactions"
        const val ACCOUNTING_PREFIX = "finaxis.accounting."
        const val SENTINEL_NARRATIVE = "sentinel-narrative-k7Qp2"
        const val SENTINEL_REFERENCE = "sentinel-reference-x4Ld9"
        const val SENTINEL_ACCOUNT = "SENTACCT01"
        const val SENTINEL_AMOUNT = "98765.43"
        const val SENTINEL_EMAIL = "ops.sentinel@example.test"
        val UUID_PATTERN =
            Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        val EMAIL_PATTERN = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        val DECIMAL_PATTERN = Regex("\\d+\\.\\d{2}\\b")
    }
}
