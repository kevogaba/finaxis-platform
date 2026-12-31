package com.finaxis.platform.accounting

import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.rates.ExchangeRateDecisionCommand
import com.finaxis.platform.accounting.application.rates.ExchangeRateService
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRatesCommand
import com.finaxis.platform.accounting.application.rates.ProposedExchangeRate
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationCommand
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationRunResult
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.ExchangeRateType
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * A tenant for the period-end revaluation suites (#445, ADR 0055): the reversal fixture's tenant
 * (an `OPEN` period around the business date, a head-office branch), a second tenant
 * administrator, a monetary USD asset and a monetary USD liability, and the `FX_REVALUATION`
 * account. [endPeriod] moves the business date past the period's last day, as it is when a period
 * is ready to close; every journal a scenario posts before that is dated inside the period.
 */
@Suppress("LongParameterList")
internal class FxRevaluationRunFixture(
    private val dsl: DSLContext,
    private val engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val rates: ExchangeRateService,
    private val revaluations: FxRevaluationService,
    val fx: JournalReversalFixture,
    private val tenants: TenantAdminOrganisationFixture,
    private val schema: JournalSchemaFixture,
    private val chart: AccountingSchemaFixture,
) {
    /** One tenant and its accounts. */
    data class Scenario(
        val tenant: JournalReversalFixture.Tenant,
        val usdAsset: UUID,
        val usdLiability: UUID,
        val revaluationAccount: UUID?,
        val periodEnd: LocalDate,
        val postingDay: LocalDate,
        val second: UUID,
        val admin: UUID,
    ) {
        /** The tenant's organisation. */
        val organisationId: UUID get() = tenant.organisationId
    }

    /** A scenario; [withAccount] off leaves the `FX_REVALUATION` account out. */
    fun scenario(
        label: String,
        withAccount: Boolean = true,
    ): Scenario {
        // A user of its own, so no tenant here joins the local administrator's memberships, which
        // other suites sharing the Spring context count.
        val admin = fx.newChecker("$label-admin-${UUID.randomUUID()}")
        val tenant = fx.provisionTenant(label, admin)
        val second = fx.newChecker("$label-second-${UUID.randomUUID()}")
        tenants.grantTenantAdmin(tenant.organisationId, second)
        val periodEnd = tenant.businessDate.withDayOfMonth(tenant.businessDate.lengthOfMonth())
        return Scenario(
            tenant = tenant,
            usdAsset = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD", true),
            usdLiability =
                schema.insertAccount(tenant.organisationId, "2020", "LIABILITY", "USD", true),
            revaluationAccount =
                if (withAccount) {
                    chart.insertAccount(
                        tenant.organisationId,
                        "5990",
                        accountClass = "EXPENSE",
                        designation = "FX_REVALUATION",
                    )
                } else {
                    null
                },
            periodEnd = periodEnd,
            postingDay = tenant.businessDate,
            second = second,
            admin = admin,
        )
    }

    /** Moves the business date past the period end, as the close of the period requires. */
    fun endPeriod(scenario: Scenario) = moveTo(scenario, scenario.periodEnd.plusDays(1))

    /** Puts the business date before the period's last day, which today itself may be. */
    fun beforePeriodEnd(scenario: Scenario) = moveTo(scenario, scenario.periodEnd.minusDays(1))

    private fun moveTo(
        scenario: Scenario,
        date: LocalDate,
    ) {
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(scenario.organisationId))
            .execute()
    }

    /** Approves a USD `CLOSING` rate for the period end. */
    fun approveClosing(
        scenario: Scenario,
        rate: String,
    ) {
        val pending =
            withRequestContext {
                rates.propose(
                    ProposeExchangeRatesCommand(
                        scenario.organisationId,
                        scenario.admin,
                        listOf(
                            ProposedExchangeRate(
                                "USD",
                                ExchangeRateType.CLOSING,
                                scenario.periodEnd,
                                BigDecimal(rate),
                            ),
                        ),
                    ),
                )
            }.single()
        withRequestContext {
            rates.approve(
                ExchangeRateDecisionCommand(scenario.organisationId, pending.id, scenario.second),
            )
        }
    }

    /**
     * Posts a STANDARD journal moving [usdAccount] by [usd] at [rate] against a KES account,
     * dated [day] (the business date unless it names another), in [branchId].
     */
    @Suppress("LongParameterList")
    fun post(
        scenario: Scenario,
        usdAccount: UUID,
        side: PostingSide,
        usd: String,
        rate: String,
        day: LocalDate = scenario.postingDay,
        branchId: UUID? = scenario.tenant.branchId,
        subledgerReference: String? = null,
    ): PostingReceipt {
        val functional = BigDecimal(usd).multiply(BigDecimal(rate))
        val other = if (side == PostingSide.DEBIT) PostingSide.CREDIT else PostingSide.DEBIT
        val kesCounter =
            if (side == PostingSide.DEBIT) {
                scenario.tenant.creditAccountId
            } else {
                scenario.tenant.debitAccountId
            }
        val session: (() -> PostingReceipt) -> PostingReceipt =
            if (branchId == null) {
                { fx.atTenantLevel(scenario.tenant, scenario.admin, it) }
            } else {
                { fx.inContext(scenario.tenant, scenario.admin, it) }
            }
        return session {
            postings.execute("Posting a revaluation scenario's journal") {
                engine.post(
                    LedgerPostingRequest(
                        context =
                            AccountingContext(
                                scenario.organisationId,
                                branchId,
                                scenario.admin,
                            ),
                        source =
                            AccountingSourceReference(
                                AccountingSourceReference.ACCOUNTING_MODULE,
                                "FX_SCENARIO",
                                uuidV7(),
                                "scenario-${uuidV7()}",
                            ),
                        eventCode = "FX_SCENARIO",
                        entryType = JournalEntryType.STANDARD,
                        dates = PostingDateRequest(postingDate = day),
                    ),
                ) {
                    ResolvedLegs(
                        listOf(
                            PostingLeg(
                                usdAccount,
                                side,
                                MonetaryAmount(BigDecimal(usd), "USD"),
                                functionalPerUnitRate = BigDecimal(rate),
                                functionalAmount = functional,
                                subledgerReference = subledgerReference,
                            ),
                            PostingLeg(kesCounter, other, MonetaryAmount(functional, "KES")),
                        ),
                        null,
                    )
                }
            }
        }
    }

    /** Runs the revaluation of the scenario's period as [actor]. */
    fun run(
        scenario: Scenario,
        actor: UUID = scenario.admin,
    ): FxRevaluationRunResult =
        fx.atTenantLevel(scenario.tenant, actor) {
            postings.execute("Running a revaluation") {
                revaluations.runInTransaction(command(scenario, actor))
            }
        }

    /** The command a run or preview of the scenario's period makes. */
    fun command(
        scenario: Scenario,
        actor: UUID = scenario.admin,
    ) = FxRevaluationCommand(scenario.organisationId, actor, scenario.tenant.periodId)
}
