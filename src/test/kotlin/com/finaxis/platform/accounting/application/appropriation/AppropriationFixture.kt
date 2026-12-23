package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.JournalReversalFixture
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.ledger.JournalReversalService
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.opening.OpeningBatchPostingService
import com.finaxis.platform.accounting.application.opening.OpeningBatchPreparationService
import com.finaxis.platform.accounting.application.opening.OpeningLineInput
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.accounting.domain.SurplusSource
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * A tenant whose fiscal year is closed with a surplus, bound to a test-only pack of market `XA`
 * that holds the statutory-reserve percentage. No seeded pack is changed: the tenant's binding is
 * re-pointed at the test's own pack, as the owner.
 */
internal class AppropriationFixture(
    private val dsl: DSLContext,
    private val ownerDsl: DSLContext,
    jdbcTemplate: JdbcTemplate,
    context: ApplicationContext,
    private val currency: String = "KES",
) {
    private val engine = context.getBean(PostingEngine::class.java)
    val postings: PostingTransactionBoundary =
        context.getBean(PostingTransactionBoundary::class.java)
    val preparation: AppropriationPreparationService =
        context.getBean(AppropriationPreparationService::class.java)
    val posting: AppropriationPostingService =
        context.getBean(AppropriationPostingService::class.java)
    val periods: FiscalPeriodLifecycleService =
        context.getBean(FiscalPeriodLifecycleService::class.java)
    private val reversal = context.getBean(JournalReversalService::class.java)
    private val openingPreparation =
        context.getBean(OpeningBatchPreparationService::class.java)
    private val openingPosting = context.getBean(OpeningBatchPostingService::class.java)
    private val tenants =
        TenantAdminOrganisationFixture(
            context.getBean(OrganisationProvisioningService::class.java),
            dsl,
        )
    val reversalFixture =
        JournalReversalFixture(dsl, engine, tenants, JournalSchemaFixture(dsl), postings)
    private val chart = AccountingSchemaFixture(jdbcTemplate)
    private val packs =
        RegulatoryQueryTestSupport(
            ownerDsl,
            context.getBean(PackVersionProposalService::class.java),
            context.getBean(PackVersionDecisionService::class.java),
        )

    /** The people who prepare, check and correct. */
    data class People(
        val maker: UUID,
        val checker: UUID,
        val third: UUID,
    )

    /** The scenario's accounts. */
    data class Accounts(
        val income: UUID,
        val expense: UUID,
        val retained: UUID,
        val statutory: UUID,
        val general: UUID,
    )

    class Scenario(
        val tenant: JournalReversalFixture.Tenant,
        private val people: People,
        val year: Int,
        private val accounts: Accounts,
    ) {
        val maker: UUID get() = people.maker
        val checker: UUID get() = people.checker
        val third: UUID get() = people.third
        val income: UUID get() = accounts.income
        val expense: UUID get() = accounts.expense
        val retained: UUID get() = accounts.retained
        val statutory: UUID get() = accounts.statutory
        val general: UUID get() = accounts.general
        val organisationId: UUID get() = tenant.organisationId
        val day: LocalDate get() = LocalDate.of(year, BUSINESS_MONTH, BUSINESS_DAY)
        val yearEnd: LocalDate get() = LocalDate.of(year, 12, 31)
        val agm: LocalDate get() = LocalDate.of(year + 1, 1, 5)
        val postingDate: LocalDate get() = LocalDate.of(year + 1, 1, 20)
    }

    /**
     * A tenant with its accounts and a fiscal year of one period, January to December, whose
     * business date is in that year. The year is far ahead of today, because a pack version is
     * approved only when it starts after the current date.
     */
    fun tenant(label: String): Scenario {
        val maker = reversalFixture.newChecker("$label-maker-${UUID.randomUUID()}")
        val tenant = reversalFixture.provisionTenant(label, maker)
        val checker = administrator(tenant.organisationId, "$label-checker")
        val third = administrator(tenant.organisationId, "$label-third")
        val year = YEAR
        val yearId =
            requireNotNull(
                dsl
                    .select(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID)
                    .from(ACCOUNTING_FISCAL_PERIOD)
                    .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(tenant.periodId))
                    .fetchOne(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID),
            )
        dsl
            .update(ACCOUNTING_FISCAL_YEAR)
            .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY$year")
            .set(ACCOUNTING_FISCAL_YEAR.START_DATE, LocalDate.of(year, 1, 1))
            .set(ACCOUNTING_FISCAL_YEAR.END_DATE, LocalDate.of(year, 12, 31))
            .where(ACCOUNTING_FISCAL_YEAR.ID.eq(yearId))
            .execute()
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, LocalDate.of(year, 1, 1))
            .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, LocalDate.of(year, 12, 31))
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(tenant.periodId))
            .execute()
        moveBusinessDate(tenant.organisationId, LocalDate.of(year, BUSINESS_MONTH, BUSINESS_DAY))
        return Scenario(
            tenant = tenant,
            people = People(maker, checker, third),
            year = year,
            accounts =
                Accounts(
                    income =
                        chart.insertAccount(
                            tenant.organisationId,
                            "4010",
                            accountClass = "INCOME",
                        ),
                    expense =
                        chart.insertAccount(
                            tenant.organisationId,
                            "5010",
                            accountClass = "EXPENSE",
                        ),
                    retained = equity(tenant.organisationId, "3100", "RETAINED_EARNINGS"),
                    statutory = equity(tenant.organisationId, "3200", "STATUTORY_RESERVE"),
                    general = equity(tenant.organisationId, "3300", null),
                ),
        )
    }

    /** A tenant with a surplus of 5,000 in a closed year, bound to a pack asking for 20%. */
    fun closedYear(
        label: String,
        percent: String? = "20",
    ): Scenario {
        val s = tenant(label)
        post(s, s.income, PostingSide.CREDIT, "3000")
        post(s, s.income, PostingSide.CREDIT, "2000", branch = false)
        endYear(s)
        close(s)
        bind(s, publish(percent))
        return s
    }

    /** Moves the business date into the next year and opens January there. */
    fun endYear(s: Scenario) {
        moveBusinessDate(s.organisationId, s.postingDate)
        reversalFixture.openPeriodCovering(s.organisationId, s.postingDate)
    }

    private fun moveBusinessDate(
        organisationId: UUID,
        date: LocalDate,
    ) {
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .execute()
    }

    fun close(s: Scenario) {
        reversalFixture.atTenantLevel(s.tenant, s.maker) {
            postings.execute("Closing a fiscal period") {
                periods.close(periodCommand(s, s.maker, "Year end"))
            }
        }
    }

    fun reopen(s: Scenario) {
        reversalFixture.atTenantLevel(s.tenant, s.checker) {
            periods.reopen(periodCommand(s, s.checker, "A correction"))
        }
    }

    private fun periodCommand(
        s: Scenario,
        actor: UUID,
        reason: String,
    ) = FiscalPeriodStateChangeCommand(
        FiscalPeriodKey(s.organisationId, s.tenant.periodId),
        actor,
        reason = reason,
    )

    /** A journal of [amount] on [account] against the tenant's cash account. */
    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    fun post(
        s: Scenario,
        account: UUID,
        side: PostingSide,
        amount: String,
        branch: Boolean = true,
        entryType: JournalEntryType = JournalEntryType.STANDARD,
        day: LocalDate = s.day,
    ) {
        val other = if (side == PostingSide.DEBIT) PostingSide.CREDIT else PostingSide.DEBIT
        val act = {
            postings.execute("Posting an appropriation scenario's journal") {
                engine.post(
                    LedgerPostingRequest(
                        context =
                            AccountingContext(
                                s.organisationId,
                                if (branch) s.tenant.branchId else null,
                                s.maker,
                            ),
                        source =
                            AccountingSourceReference(
                                AccountingSourceReference.ACCOUNTING_MODULE,
                                "APPROPRIATION_SCENARIO",
                                uuidV7(),
                                "appropriation-scenario-${uuidV7()}",
                            ),
                        eventCode = "APPROPRIATION_SCENARIO",
                        entryType = entryType,
                        dates = PostingDateRequest(postingDate = day),
                    ),
                ) {
                    ResolvedLegs(
                        listOf(
                            PostingLeg(account, side, money(amount)),
                            PostingLeg(s.tenant.debitAccountId, other, money(amount)),
                        ),
                        null,
                    )
                }
            }
        }
        if (branch) {
            reversalFixture.inContext(s.tenant, s.maker) { act() }
        } else {
            reversalFixture.atTenantLevel(s.tenant, s.maker) { act() }
        }
    }

    /**
     * A pack of market `XA` approved from [YEAR] whose `reserve_transfer_min_of_surplus` is
     * [percent], or absent when null.
     */
    fun publish(percent: String?): RegulatoryQueryTestSupport.QueryPack {
        val pack = packs.freshPack(MARKET)
        publishVersion(pack, percent, LocalDate.of(YEAR, 1, 1))
        return pack
    }

    fun publishVersion(
        pack: RegulatoryQueryTestSupport.QueryPack,
        percent: String?,
        from: LocalDate,
    ) {
        val others = packs.parametersOf(pack).filterNot { it.parameterKey == KEY }
        val parameters =
            if (percent == null) {
                others
            } else {
                others + ProposedParameter(KEY, null, "\"$percent\"", CITATION)
            }
        packs.approved(
            tenants.createPlatformOperator("appropriation-maker"),
            tenants.createPlatformOperator("appropriation-checker"),
            pack,
            from,
            parameters,
        )
    }

    fun bind(
        s: Scenario,
        pack: RegulatoryQueryTestSupport.QueryPack,
    ) {
        ownerDsl.execute(
            "UPDATE public.organisation_regulatory_binding SET pack_id = ? " +
                "WHERE organisation_id = ? AND status = 'ACTIVE'",
            pack.id,
            s.organisationId,
        )
    }

    fun unbind(s: Scenario) {
        ownerDsl.execute(
            "DELETE FROM public.organisation_regulatory_binding WHERE organisation_id = ?",
            s.organisationId,
        )
    }

    /**
     * Posts and approves opening balances as of [date]: 10,000 of cash against retained earnings.
     * Only for a tenant that has posted nothing else.
     */
    fun openingAsOf(
        s: Scenario,
        date: LocalDate,
    ) {
        val maker = context(s, s.maker)
        val batch =
            reversalFixture.atTenantLevel(s.tenant, s.maker) {
                val draft = openingPreparation.create(maker, date, null)
                openingPreparation.replaceLines(
                    maker,
                    draft.id,
                    listOf(
                        openingLine(1, s.tenant.debitAccountId, PostingSide.DEBIT),
                        openingLine(2, s.retained, PostingSide.CREDIT),
                    ),
                    draft.rowVersion,
                )
                openingPreparation.submit(maker, draft.id)
            }
        reversalFixture.atTenantLevel(s.tenant, s.checker) {
            postings.execute("Approving opening balances") {
                openingPosting.approve(context(s, s.checker), batch.id, null)
            }
        }
    }

    /** The generic journal reversal, as the third person, on the business date. */
    fun reverseJournal(
        s: Scenario,
        journal: UUID,
    ) {
        reversalFixture.inContext(s.tenant, s.third) {
            postings.execute("Reversing a journal") {
                reversal.reverse(
                    ReversePostingCommand(
                        AccountingContext(s.organisationId, s.tenant.branchId, s.third),
                        journal,
                        "Passed in error",
                    ),
                )
            }
        }
    }

    fun context(
        s: Scenario,
        actor: UUID,
    ) = AccountingContext(s.organisationId, null, actor)

    /** What a test varies of the input: a LEDGER 1,000 to statutory and 500 to general. */
    data class Draft(
        val statutory: String? = "1000",
        val transfer: String? = "500",
        val source: SurplusSource = SurplusSource.LEDGER,
        val declared: String? = null,
        val postingDate: LocalDate? = null,
        val yearEnd: LocalDate? = null,
    )

    fun input(
        s: Scenario,
        draft: Draft = Draft(),
    ): AppropriationInput {
        val yearEnd = draft.yearEnd ?: s.yearEnd
        return AppropriationInput(
            yearEndDate = yearEnd,
            agmDate = yearEnd.plusDays(AGM_DAYS),
            postingDate = draft.postingDate ?: s.postingDate,
            surplusSource = draft.source,
            declaredNetSurplus = draft.declared?.let(::BigDecimal),
            statutoryReserveAmount = draft.statutory?.let(::BigDecimal),
            transfers =
                listOfNotNull(
                    draft.transfer?.let { AppropriationTransfer(s.general, BigDecimal(it)) },
                ),
            narrative = null,
        )
    }

    fun create(
        s: Scenario,
        input: AppropriationInput = input(s),
        actor: UUID = s.maker,
    ): SurplusAppropriation =
        reversalFixture.atTenantLevel(s.tenant, actor) {
            preparation.create(context(s, actor), input)
        }

    fun submit(
        s: Scenario,
        id: UUID,
        actor: UUID = s.maker,
    ): SurplusAppropriation =
        reversalFixture.atTenantLevel(s.tenant, actor) {
            preparation.submit(context(s, actor), id)
        }

    fun submitted(
        s: Scenario,
        input: AppropriationInput = input(s),
    ): SurplusAppropriation = submit(s, create(s, input).id)

    fun approve(
        s: Scenario,
        id: UUID,
        actor: UUID = s.checker,
    ): AppropriationPosting =
        reversalFixture.atTenantLevel(s.tenant, actor) {
            postings.execute("Approving a surplus appropriation") {
                posting.approve(context(s, actor), id, null)
            }
        }

    fun reverse(
        s: Scenario,
        id: UUID,
        actor: UUID = s.third,
        date: LocalDate? = null,
    ): AppropriationPosting =
        reversalFixture.atTenantLevel(s.tenant, actor) {
            postings.execute("Reversing a surplus appropriation") {
                posting.reverse(context(s, actor), id, "Passed in error", date)
            }
        }

    private fun administrator(
        organisationId: UUID,
        label: String,
    ): UUID {
        val id = reversalFixture.newChecker("$label-${UUID.randomUUID()}")
        tenants.grantTenantAdmin(organisationId, id)
        return id
    }

    private fun equity(
        organisationId: UUID,
        code: String,
        designation: String?,
    ) = chart.insertAccount(
        organisationId,
        code,
        accountClass = "EQUITY",
        designation = designation,
    )

    private fun openingLine(
        number: Int,
        account: UUID,
        side: PostingSide,
    ) = OpeningLineInput(
        lineNumber = number,
        accountId = account,
        branchId = null,
        branchUnresolved = false,
        side = side,
        amount = BigDecimal("10000"),
        currencyCode = currency,
        exchangeRate = null,
        subledgerItemCount = null,
    )

    private fun money(amount: String) = MonetaryAmount(BigDecimal(amount), currency)

    private companion object {
        const val MARKET = "XA"
        const val KEY = "reserve_transfer_min_of_surplus"
        const val CITATION = "GN 675 of 2019, reg 21"
        const val AGM_DAYS = 5L
        const val YEAR = 2087
        const val BUSINESS_MONTH = 6
        const val BUSINESS_DAY = 15
    }
}
