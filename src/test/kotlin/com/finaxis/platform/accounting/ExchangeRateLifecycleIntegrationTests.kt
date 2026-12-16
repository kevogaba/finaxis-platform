package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ExchangeRateTenantFixture.Companion.DATE
import com.finaxis.platform.accounting.ExchangeRateTenantFixture.Companion.usd
import com.finaxis.platform.accounting.ExchangeRateTenantFixture.Companion.valueIs
import com.finaxis.platform.accounting.application.rates.ExchangeRateDecisionCommand
import com.finaxis.platform.accounting.application.rates.ExchangeRateFilter
import com.finaxis.platform.accounting.application.rates.ExchangeRateService
import com.finaxis.platform.accounting.application.rates.ExchangeRateSnapshot
import com.finaxis.platform.accounting.application.rates.ListExchangeRatesQuery
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRatesCommand
import com.finaxis.platform.accounting.application.rates.ProposedExchangeRate
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Reference exchange rates as a request and an approval, through the real service, guard, audit
 * writer and PostgreSQL (#444, ADR 0054 decisions 1, 2 and 8): who may propose and decide, the
 * second-person rule and its `DENIED` rows, the supersession of an approved rate by an approved
 * correction, an all-or-nothing batch, and audit rows that never carry a rate or a reason.
 *
 * Rates are reference data and post no journal, so this is not a balance-bearing write path and
 * registers no `FinancialTransactionAtomicityFixture` probe (ADR 0018).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ExchangeRateLifecycleIntegrationTests(
    private val rates: ExchangeRateService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `an operator proposes a batch, an approver approves, and the audit rows carry no value`() {
        val tenant = tenant("lifecycle")
        val batch =
            tenant.propose(
                tenant.operator,
                usd("129.5"),
                usd("130.25", date = DATE.plusDays(1)),
                usd("131", type = ExchangeRateType.CLOSING),
            )

        assertEquals(3, batch.size)
        assertTrue(batch.all { it.status == ExchangeRateStatus.PENDING })
        assertTrue(batch.first().valueIs("129.5"))
        assertEquals("KES", batch.first().functionalCurrencyCode)
        assertEquals(3, tenant.auditCount("exchange_rate.propose", "SUCCESS"))

        val approved = tenant.decide(tenant.approver, batch.first()) { rates.approve(it) }

        assertEquals(ExchangeRateStatus.APPROVED, approved.status)
        assertEquals(tenant.approver, approved.decidedBy)
        assertEquals(1, tenant.auditCount("exchange_rate.approve", "SUCCESS"))
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "129.5",
            "130.25",
        )
    }

    @Test
    fun `the proposer never approves or rejects, and an approver never proposes or withdraws`() {
        val tenant = tenant("duties")
        val rate = tenant.propose(tenant.admin, usd("1.5")).single()

        val self =
            assertFailsWith<ForbiddenOperationException> {
                tenant.decide(tenant.admin, rate) { rates.approve(it) }
            }
        assertEquals(SELF_APPROVAL, self.code)
        assertEquals(
            SELF_APPROVAL,
            assertFailsWith<ForbiddenOperationException> {
                tenant.decide(tenant.admin, rate, "No") { rates.reject(it) }
            }.code,
        )
        assertEquals(1, tenant.denied("exchange_rate.approve", SELF_APPROVAL))
        assertEquals(1, tenant.denied("exchange_rate.reject", SELF_APPROVAL))
        assertEquals(
            NOT_THE_PROPOSER,
            assertFailsWith<ForbiddenOperationException> {
                tenant.decide(tenant.secondAdmin, rate) { rates.withdraw(it) }
            }.code,
        )
        assertEquals(1, tenant.denied("exchange_rate.withdraw", NOT_THE_PROPOSER))
        assertEquals(ExchangeRateStatus.PENDING, tenant.row(rate.id).status)

        assertFailsWith<MissingPermissionException> { tenant.propose(tenant.approver, usd("2")) }
        assertFailsWith<MissingPermissionException> {
            tenant.decide(tenant.operator, rate) { rates.approve(it) }
        }
        assertEquals(ExchangeRateStatus.PENDING, tenant.row(rate.id).status)
    }

    @Test
    fun `a rejection keeps its reason on the rate and out of the audit row`() {
        val tenant = tenant("reject")
        val rate = tenant.propose(tenant.operator, usd("1.5")).single()

        assertEquals(
            REASON_REQUIRED,
            assertFailsWith<ApplicationException> {
                tenant.decide(tenant.approver, rate, " ") { rates.reject(it) }
            }.code,
        )
        assertEquals(1, tenant.denied("exchange_rate.reject", REASON_REQUIRED))
        assertEquals(
            REASON_TOO_LONG,
            assertFailsWith<ApplicationException> {
                tenant.decide(tenant.approver, rate, "r".repeat(501)) { rates.reject(it) }
            }.code,
        )

        val rejected =
            tenant.decide(
                tenant.approver,
                rate,
                "Quoted from the wrong fixing",
            ) { rates.reject(it) }

        assertEquals(ExchangeRateStatus.REJECTED, rejected.status)
        assertEquals("Quoted from the wrong fixing", tenant.row(rate.id).decisionReason)
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "Quoted from the wrong fixing",
        )
        assertEquals(
            NOT_PENDING,
            assertFailsWith<ApplicationException> {
                tenant.decide(tenant.approver, rate) { rates.approve(it) }
            }.code,
        )
    }

    @Test
    fun `a proposer withdraws, and the key can be proposed again`() {
        val tenant = tenant("withdraw")
        val rate = tenant.propose(tenant.operator, usd("1.5")).single()

        val withdrawn = tenant.decide(tenant.operator, rate) { rates.withdraw(it) }

        assertEquals(ExchangeRateStatus.WITHDRAWN, withdrawn.status)
        assertEquals(tenant.operator, withdrawn.decidedBy)
        assertEquals(1, tenant.propose(tenant.operator, usd("1.6")).size)
    }

    @Test
    fun `an approved correction supersedes the earlier approved rate in one transaction`() {
        val tenant = tenant("supersede")
        val first = tenant.propose(tenant.operator, usd("1.5")).single()
        tenant.decide(tenant.approver, first) { rates.approve(it) }
        val correction = tenant.propose(tenant.operator, usd("1.6")).single()

        tenant.decide(tenant.approver, correction) { rates.approve(it) }

        assertEquals(ExchangeRateStatus.SUPERSEDED, tenant.row(first.id).status)
        assertEquals(tenant.approver, tenant.row(first.id).decidedBy, "its approval is kept")
        assertEquals(ExchangeRateStatus.APPROVED, tenant.row(correction.id).status)
        assertEquals(
            1,
            dsl.fetchCount(
                EXCHANGE_RATE,
                EXCHANGE_RATE.ORGANISATION_ID
                    .eq(tenant.organisationId)
                    .and(EXCHANGE_RATE.STATUS.eq("APPROVED")),
            ),
        )
        val page =
            tenant.page(ExchangeRateFilter(status = ExchangeRateStatus.SUPERSEDED))
        assertEquals(listOf(first.id), page.items.map { it.id })
    }

    @Test
    fun `a batch is all or none, bounded to a hundred, and a pending key is a conflict`() {
        val tenant = tenant("batch")
        tenant.propose(tenant.operator, usd("1.5"))

        assertEquals(
            PENDING,
            assertFailsWith<ApplicationException> {
                tenant.propose(tenant.operator, usd("2", date = DATE.plusDays(1)), usd("1.6"))
            }.code,
        )
        assertEquals(1L, tenant.page().totalItems, "the refused batch wrote nothing")
        assertEquals(
            BATCH_INVALID,
            assertFailsWith<ApplicationException> {
                tenant.propose(
                    tenant.operator,
                    *(1..101).map { usd("1.5", date = DATE.plusDays(it + 10L)) }.toTypedArray(),
                )
            }.code,
        )
        assertEquals(
            BATCH_INVALID,
            assertFailsWith<ApplicationException> { tenant.propose(tenant.operator) }.code,
        )
        assertEquals(
            100,
            tenant
                .propose(
                    tenant.operator,
                    *(1..100).map { usd("1.5", date = DATE.plusDays(it + 10L)) }.toTypedArray(),
                ).size,
        )
        assertEquals(101L, tenant.page().totalItems)
    }

    @Test
    fun `a rate that does not fit, or is for the functional currency, is refused and not stored`() {
        val tenant = tenant("invalid")

        listOf("0", "-2", "0.00000000001", "12345678901").forEach {
            assertEquals(
                RATE_INVALID,
                assertFailsWith<ApplicationException> {
                    tenant.propose(tenant.operator, usd(it))
                }.code,
                it,
            )
        }
        assertEquals(
            "accounting.exchange_rate_currency_functional",
            assertFailsWith<ApplicationException> {
                tenant.propose(
                    tenant.operator,
                    ProposedExchangeRate("KES", ExchangeRateType.DAILY, DATE, BigDecimal.ONE),
                )
            }.code,
        )
        assertEquals(
            "accounting.currency_invalid",
            assertFailsWith<ApplicationException> {
                tenant.propose(
                    tenant.operator,
                    ProposedExchangeRate("XXX", ExchangeRateType.DAILY, DATE, BigDecimal.ONE),
                )
            }.code,
        )
        assertEquals(0L, tenant.page().totalItems)
    }

    @Test
    fun `reads need the view, are filtered and paged, and never cross a tenant`() {
        val tenant = tenant("reads")
        val stranger = tenant("reads-other")
        val batch =
            tenant.propose(tenant.operator, usd("1.5"), usd("1.6", date = DATE.plusDays(1)))
        stranger.propose(stranger.operator, usd("9"))
        val blind = tenant.memberHolding(AccountingPermissions.EXCHANGE_RATE_PROPOSE)

        assertEquals(2L, tenant.page().totalItems)
        assertEquals(1, tenant.page(page = 1, pageSize = 1).items.size)
        assertEquals(
            0L,
            tenant.page(ExchangeRateFilter(currencyCode = "EUR")).totalItems,
        )
        assertEquals(batch.first().id, tenant.get(tenant.approver, batch.first().id).id)
        assertFailsWith<MissingPermissionException> { tenant.get(blind, batch.first().id) }
        assertEquals(
            NOT_FOUND,
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    rates.get(stranger.organisationId, batch.first().id, stranger.approver)
                }
            }.code,
        )
        assertEquals(
            NOT_FOUND,
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    rates.approve(
                        ExchangeRateDecisionCommand(
                            stranger.organisationId,
                            batch.first().id,
                            stranger.approver,
                        ),
                    )
                }
            }.code,
        )
        assertEquals(ExchangeRateStatus.PENDING, tenant.row(batch.first().id).status)
    }

    @Test
    fun `two proposals of one key race and exactly one is pending`() {
        val tenant = tenant("race-propose")
        val start = CountDownLatch(1)

        val outcomes =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                listOf(tenant.operator, tenant.admin)
                    .map { actor ->
                        executor.submit<String> {
                            start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            runCatching { tenant.propose(actor, usd("1.5")) }
                                .fold(
                                    { "proposed" },
                                    { (it as? ApplicationException)?.code ?: "$it" },
                                )
                        }
                    }.also { start.countDown() }
                    .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            }

        assertEquals(listOf("proposed", PENDING).sorted(), outcomes.sorted())
        assertEquals(1L, tenant.page().totalItems)
    }

    @Test
    fun `two approvals of one rate race and exactly one decides`() {
        val tenant = tenant("race-approve")
        val rate = tenant.propose(tenant.operator, usd("1.5")).single()
        val start = CountDownLatch(1)

        val outcomes =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                listOf(tenant.approver, tenant.admin)
                    .map { actor ->
                        executor.submit<String> {
                            start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            runCatching { tenant.decide(actor, rate) { rates.approve(it) } }
                                .fold(
                                    { "approved" },
                                    { (it as? ApplicationException)?.code ?: "$it" },
                                )
                        }
                    }.also { start.countDown() }
                    .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            }

        assertEquals(listOf("approved", NOT_PENDING).sorted(), outcomes.sorted())
        assertEquals(ExchangeRateStatus.APPROVED, tenant.row(rate.id).status)
    }

    private fun tenant(label: String) = Tenant(ExchangeRateTenantFixture(tenants, dsl, label))

    /** One tenant's moves, through the service in a request context. */
    private inner class Tenant(
        private val fixture: ExchangeRateTenantFixture,
    ) {
        val organisationId get() = fixture.organisationId
        val operator get() = fixture.operator
        val approver get() = fixture.approver
        val admin get() = fixture.admin
        val secondAdmin get() = fixture.secondAdmin

        fun memberHolding(vararg codes: String) = fixture.memberHolding(*codes)

        fun auditCount(
            action: String,
            outcome: String,
        ) = fixture.auditCount(action, outcome)

        fun denied(
            action: String,
            refusalCode: String,
        ) = fixture.denied(action, refusalCode)

        fun propose(
            actor: UUID,
            vararg proposed: ProposedExchangeRate,
        ): List<ExchangeRateSnapshot> =
            withRequestContext {
                rates.propose(ProposeExchangeRatesCommand(organisationId, actor, proposed.toList()))
            }

        fun decide(
            actor: UUID,
            rate: ExchangeRateSnapshot,
            reason: String? = null,
            act: (ExchangeRateDecisionCommand) -> ExchangeRateSnapshot,
        ): ExchangeRateSnapshot =
            withRequestContext {
                act(ExchangeRateDecisionCommand(organisationId, rate.id, actor, reason))
            }

        fun get(
            actor: UUID,
            id: UUID,
        ) = withRequestContext { rates.get(organisationId, id, actor) }

        fun page(
            filter: ExchangeRateFilter = ExchangeRateFilter(),
            page: Int = 0,
            pageSize: Int? = null,
        ) = withRequestContext {
            rates.list(ListExchangeRatesQuery(organisationId, approver, filter, page, pageSize))
        }

        fun row(id: UUID) =
            dsl.selectFrom(EXCHANGE_RATE).where(EXCHANGE_RATE.ID.eq(id)).fetchSingle().let {
                RowView(ExchangeRateStatus.valueOf(it.status!!), it.decidedBy, it.decisionReason)
            }
    }

    private data class RowView(
        val status: ExchangeRateStatus,
        val decidedBy: UUID?,
        val decisionReason: String?,
    )

    private companion object {
        const val SELF_APPROVAL = "accounting.exchange_rate_self_approval"
        const val NOT_THE_PROPOSER = "accounting.exchange_rate_not_the_proposer"
        const val NOT_PENDING = "accounting.exchange_rate_not_pending"
        const val NOT_FOUND = "accounting.exchange_rate_not_found"
        const val PENDING = "accounting.exchange_rate_pending"
        const val BATCH_INVALID = "accounting.exchange_rate_batch_invalid"
        const val RATE_INVALID = "accounting.exchange_rate_invalid"
        const val REASON_REQUIRED = "accounting.exchange_rate_reason_required"
        const val REASON_TOO_LONG = "accounting.exchange_rate_reason_too_long"
        const val TIMEOUT_SECONDS = 30L
    }
}
