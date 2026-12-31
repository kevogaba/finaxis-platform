package com.finaxis.platform.accounting

import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.application.reconciliation.ResolveReconciliationCommand
import com.finaxis.platform.accounting.application.reconciliation.RunReconciliationCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.foundation.ViewCoupledGrants
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONTROL_ACCOUNT_RECONCILIATION_RUN
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Registers the [FakeSavingsLedger] the control-account reconciliation suites share.
 *
 * Every suite that imports it imports it beside `PostgresTestConfiguration` and nothing else, so
 * they share one cached application context.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(WithoutLoanProofs::class)
class ControlAccountReconciliationTestProviders {
    @Bean
    fun fakeSavingsLedger(dsl: DSLContext) = FakeSavingsLedger(dsl)
}

/**
 * Takes lending's two proofs out of the context (#609). Every control class has an owner and only
 * one, so a suite that answers for the accrued interest itself makes room for that answer, and the
 * loan principal is then the class that nobody proves. A proof that is renamed fails here.
 */
class WithoutLoanProofs : BeanDefinitionRegistryPostProcessor {
    override fun postProcessBeanDefinitionRegistry(registry: BeanDefinitionRegistry) =
        listOf("loanPrincipalProof", "loanInterestProof").forEach(registry::removeBeanDefinition)
}

/**
 * The stand-in for a product module's subsidiary ledger. Answers whatever the test sets, and
 * records what accounting asked it, so the port's own obligations can be asserted from the
 * provider's side rather than inferred from the run row.
 */
class FakeSavingsLedger(
    private val dsl: DSLContext,
) : SubledgerProofProvider {
    var balance: BigDecimal = BigDecimal.ZERO

    var lastQuery: SubledgerProofQuery? = null
        private set

    /**
     * The isolation the provider itself observed, read on accounting's own connection.
     *
     * This is the half of the snapshot guarantee a run row cannot show: a provider reading in
     * accounting's transaction inherits its snapshot, and that is only worth anything if the
     * transaction is one whose snapshot does not move.
     */
    var observedIsolation: String? = null
        private set

    /**
     * Runs inside `aggregate`, between accounting's two reads. The interleaving seam.
     *
     * A test uses it to commit a posting mid-proof, which is the exact hazard the snapshot
     * exists to close and which no assertion about the run row alone can reach.
     */
    var duringAggregate: (() -> Unit)? = null

    /**
     * When set, the provider reports this general-ledger account's own total instead of
     * [balance] - a sub-ledger that moves in lockstep with the control account, which is what
     * a real one does. It reads on accounting's connection, so what it sees *is* the snapshot
     * question.
     */
    var mirrorsAccount: UUID? = null

    /** The drill-down detail the provider reports: references, counts and dates only (#366). */
    var detail: Map<String, Any?> = DEFAULT_DETAIL

    override val providerName = "savings-fake"

    // Lending's class: ownership is exclusive, so [WithoutLoanProofs] makes room.

    override fun supports(kind: ControlSubledgerKind) =
        kind == ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE

    override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate {
        lastQuery = query
        observedIsolation =
            dsl.fetchValue(
                DSL.field("current_setting('transaction_isolation')", String::class.java),
            )
        duringAggregate?.invoke()
        val account = mirrorsAccount
        return SubledgerAggregate(
            if (account == null) balance else mirroredBalance(query.organisationId, account),
            query.currencyCode,
            positionCount = 2,
            detail = detail,
        )
    }

    /** Resets every hook, so one test's interleaving cannot leak into the next. */
    fun reset() {
        balance = BigDecimal.ZERO
        duringAggregate = null
        mirrorsAccount = null
        detail = DEFAULT_DETAIL
    }

    private companion object {
        val DEFAULT_DETAIL: Map<String, Any?> = mapOf("newestPosition" to "SAV-0002")
    }

    private fun mirroredBalance(
        organisationId: UUID,
        accountId: UUID,
    ): BigDecimal =
        dsl
            .select(
                DSL.coalesce(DSL.sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT), BigDecimal.ZERO),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
            .fetchOne(0, BigDecimal::class.java) ?: BigDecimal.ZERO
}

/**
 * Everything the control-account reconciliation suites need to stand a tenant up and prove it:
 * an active organisation with an open period, a cash account and the savings-deposits control
 * account, a checker who may resolve a break, the deposit posting helpers and the run builders.
 *
 * Extracted from `ControlAccountReconciliationIntegrationTests` when it was split (#405), so the
 * suites that came out of it share one fixture instead of copies of it.
 */
internal class ControlAccountReconciliationFixture(
    private val dsl: DSLContext,
    private val engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val reconciliation: ControlAccountReconciliationService,
    private val tenants: TenantAdminOrganisationFixture,
    private val schema: JournalSchemaFixture,
) {
    data class Tenant(
        val organisationId: UUID,
        val branchId: UUID,
        val businessDate: LocalDate,
        val cashAccountId: UUID,
        val controlAccountId: UUID,
        val checker: UUID,
    )

    fun provisionTenant(label: String): Tenant {
        val organisationId = tenants.createActiveOrganisation(label, MAKER)
        val checker = newChecker("$label-${UUID.randomUUID()}")
        tenants.grantTenantAdmin(organisationId, checker)
        grantDirectly(organisationId, MAKER, AccountingPermissions.RECONCILIATION_RUN)
        grantDirectly(organisationId, MAKER, AccountingPermissions.RECONCILIATION_RESOLVE)
        grantDirectly(organisationId, checker, AccountingPermissions.RECONCILIATION_RESOLVE)
        val businessDate =
            requireNotNull(
                dsl
                    .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                    .from(BUSINESS_DATE)
                    .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                    .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE),
            )
        val branchId =
            requireNotNull(
                dsl
                    .select(BRANCH.ID)
                    .from(BRANCH)
                    .where(BRANCH.ORGANISATION_ID.eq(organisationId))
                    .and(BRANCH.BRANCH_CODE.eq("HEAD_OFFICE"))
                    .fetchOne(BRANCH.ID),
            )
        openPeriodCovering(organisationId, businessDate)
        return Tenant(
            organisationId = organisationId,
            branchId = branchId,
            businessDate = businessDate,
            cashAccountId = schema.insertAccount(organisationId, "1010", "ASSET"),
            controlAccountId =
                schema.insertControlAccount(
                    organisationId,
                    "2100",
                    "LIABILITY",
                    ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
                ),
            checker = checker,
        )
    }

    /** How much evidence this tenant's control account has accumulated so far. */
    fun runRowCount(tenant: Tenant): Int =
        dsl.fetchCount(
            CONTROL_ACCOUNT_RECONCILIATION_RUN,
            CONTROL_ACCOUNT_RECONCILIATION_RUN.ORGANISATION_ID.eq(tenant.organisationId),
        )

    private fun openPeriodCovering(
        organisationId: UUID,
        date: LocalDate,
    ) {
        val now = OffsetDateTime.now()
        val yearId =
            dsl
                .insertInto(ACCOUNTING_FISCAL_YEAR)
                .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, organisationId)
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY${date.year}")
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Financial year ${date.year}")
                .set(ACCOUNTING_FISCAL_YEAR.START_DATE, date.withDayOfYear(1))
                .set(ACCOUNTING_FISCAL_YEAR.END_DATE, date.withDayOfYear(date.lengthOfYear()))
                .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
                .returning(ACCOUNTING_FISCAL_YEAR.ID)
                .fetchOne()!!
                .id!!
        dsl
            .insertInto(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, organisationId)
            .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, yearId)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, date.monthValue)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Period ${date.monthValue}")
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, date.withDayOfMonth(1))
            .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, date.withDayOfMonth(date.lengthOfMonth()))
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "OPEN")
            .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
            .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
            .execute()
    }

    /**
     * A deposit: cash debited, the savings control account credited.
     *
     * Through [PostingTransactionBoundary], which is the only way a posting runs at all now - the
     * engine refuses any transaction below `SERIALIZABLE`. A template this suite opened for itself
     * would be a second, unverified answer to the question of what isolation a posting runs at.
     */
    fun post(
        tenant: Tenant,
        reference: String,
        amount: String,
    ): PostingReceipt =
        postLegs(
            tenant,
            reference,
            listOf(
                PostingLeg(tenant.cashAccountId, PostingSide.DEBIT, kes(amount)),
                PostingLeg(
                    tenant.controlAccountId,
                    PostingSide.CREDIT,
                    kes(amount),
                    subledgerReference = "SAV-0001",
                ),
            ),
        )

    /** A deposit of the given [legs], for a scenario whose legs are not a plain [post]'s. */
    fun postLegs(
        tenant: Tenant,
        reference: String,
        legs: List<PostingLeg>,
    ): PostingReceipt =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(tenant.organisationId),
                branch = BranchContext(tenant.branchId),
                actor = ActorContext(MAKER, null, null, null),
            ),
        ) {
            withRequestContext {
                postings.execute("Posting a reconciliation scenario's deposit") {
                    engine.post(
                        LedgerPostingRequest(
                            context =
                                AccountingContext(tenant.organisationId, tenant.branchId, MAKER),
                            source =
                                AccountingSourceReference(
                                    "savings",
                                    "SAVINGS_DEPOSIT",
                                    uuidV7(),
                                    reference,
                                ),
                            eventCode = "SAVINGS_DEPOSIT",
                            entryType = JournalEntryType.STANDARD,
                        ),
                    ) { ResolvedLegs(legs, null) }
                }
            }
        }

    /**
     * The same deposit, committed by another thread while the caller's transaction stays open.
     *
     * `REQUIRES_NEW` used to do this: it suspended the caller's transaction and took a second
     * connection. It is no longer available, because a posting now owns its transaction and
     * [PostingTransactionBoundary] refuses to start one inside another - joining would drop the
     * declared `SERIALIZABLE` silently, which is the wiring defect the check exists to catch. A
     * second thread keeps the one property this scenario actually needs: the posting runs on its
     * own connection and genuinely commits underneath a proof that is still open, which is the
     * only way to reproduce the interleaving the snapshot contract exists to survive.
     */
    fun postFromAnotherThread(
        tenant: Tenant,
        reference: String,
        amount: String,
    ): PostingReceipt =
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            executor
                .submit<PostingReceipt> { post(tenant, reference, amount) }
                .get(INTERLEAVED_POST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

    fun runCommand(
        tenant: Tenant,
        asOf: LocalDate = tenant.businessDate,
        branchId: UUID? = null,
    ) = RunReconciliationCommand(
        organisationId = tenant.organisationId,
        actorId = MAKER,
        accountId = tenant.controlAccountId,
        asOfDate = asOf,
        branchId = branchId,
    )

    fun resolve(
        tenant: Tenant,
        actor: UUID,
        runId: UUID,
        reason: String,
    ) = reconciliation.resolve(
        ResolveReconciliationCommand(tenant.organisationId, actor, runId, reason),
    )

    fun ledgerRows(tenant: Tenant): List<String> =
        dsl
            .selectFrom(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))
            .fetch { it.toString() } +
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId))
                .fetch { it.toString() }

    private fun kes(amount: String) = MonetaryAmount(BigDecimal(amount), "KES")

    private fun newChecker(label: String): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.USERNAME, "recon.checker.$label")
            .set(USER_ACCOUNT.EMAIL, "recon.checker.$label@finaxis.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Reconciliation Checker")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .returning(USER_ACCOUNT.ID)
            .fetchOne()!!
            .id!!
    }

    private fun grantDirectly(
        organisationId: UUID,
        actorId: UUID,
        permissionCode: String,
    ) {
        ViewCoupledGrants.grantDirectly(dsl, organisationId, actorId, permissionCode)
    }

    companion object {
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val STRANGER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")

        /**
         * Generous, and absolute rather than a sleep: the interleaved posting is awaited from
         * inside a proof that holds a connection, so a hang here means a lock cycle rather than a
         * slow machine, and a bound is what turns that into a failure instead of a stuck build.
         */
        const val INTERLEAVED_POST_TIMEOUT_SECONDS = 30L
    }
}
