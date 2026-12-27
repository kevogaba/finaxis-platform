package com.finaxis.platform.payments

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.PostingRuleFixture
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.approvedMappingSet
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.roleLeg
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.payments.PaymentFixture.Tenant
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.till.NewTill
import com.finaxis.platform.payments.application.till.TillService
import com.finaxis.platform.payments.application.till.TillSession
import com.finaxis.platform.payments.application.till.TillSessionService
import com.finaxis.platform.payments.domain.TillKind
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A society that can move cash (#570): what [PaymentFixture] gives, with open books, the rule of
 * a cash transfer, a vault and a till. The maker holds the vault and the checker the till.
 */
internal class TillFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
) {
    /** The tenants, their people and settings. */
    val payments = PaymentFixture(context, dsl)
    private val schema = JournalSchemaFixture(dsl)

    /** The society, its cash account and its two tills, both empty and in nobody's hands. */
    data class Society(
        val tenant: Tenant,
        val today: LocalDate,
        val cash: UUID,
        val vault: UUID,
        val till: UUID,
    )

    /** A new society. */
    fun society(): Society {
        val tenant = payments.tenant()
        val today =
            dsl
                .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                .from(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.id))
                .fetchSingle()
                .value1()!!
        openBooks(tenant, today)
        val cash =
            schema.insertControlAccount(
                tenant.id,
                "1001",
                "ASSET",
                ControlSubledgerKind.TELLER_CASH,
            )
        val set =
            approvedMappingSet(
                context.getBean(AccountMappingSetService::class.java),
                payments.ledger(tenant),
                mapOf(AccountRole.CASH to cash),
            )
        payments.store(tenant, "payments_mapping_set_id", set.id.toString())
        approveRule(tenant, today)
        return Society(
            tenant = tenant,
            today = today,
            cash = cash,
            vault = till(tenant, "VAULT", TillKind.VAULT),
            till = till(tenant, "TILL-1", TillKind.TILL),
        )
    }

    /** One more till [code] in [branch]; a teller's till holds at most 1000. */
    fun till(
        tenant: Tenant,
        code: String,
        kind: TillKind,
        branch: UUID = tenant.branch,
    ): UUID =
        withRequestContext {
            context
                .getBean(TillService::class.java)
                .create(
                    PaymentActor(tenant.maker, tenant.id),
                    NewTill(
                        branchId = branch,
                        code = code,
                        name = "Till $code",
                        kind = kind,
                        cashLimit = BigDecimal("1000").takeIf { kind == TillKind.TILL },
                    ),
                ).id
        }

    /** One more active branch of [tenant]. */
    fun branch(
        tenant: Tenant,
        code: String,
    ): UUID = schema.insertBranch(tenant.id, code)

    /** Puts [amount] in the empty [till], which nothing but an opening balance does (#574). */
    fun stock(
        till: UUID,
        amount: String,
    ) {
        dsl
            .update(TILL)
            .set(TILL.CASH_BALANCE, BigDecimal(amount))
            .where(TILL.ID.eq(till))
            .execute()
    }

    /** What [till] holds. */
    fun held(till: UUID): BigDecimal =
        dsl.fetchSingle(TILL, TILL.ID.eq(till)).cashBalance!!.stripTrailingZeros()

    /** Lets [person] take [till] for the day. */
    fun open(
        society: Society,
        till: UUID,
        person: UUID,
    ): TillSession =
        withRequestContext {
            context
                .getBean(TillSessionService::class.java)
                .open(PaymentActor(person, society.tenant.id), till)
        }

    /** Gives [society] the account that links the journals of two branches. */
    fun linkBranches(society: Society): UUID {
        val account = schema.insertAccount(society.tenant.id, "1900", "ASSET")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .where(GL_ACCOUNT.ID.eq(account))
            .execute()
        return account
    }

    /** Runs [block] as a request of [person] at the society's branch, as the ledger checks. */
    fun <T> asTeller(
        society: Society,
        person: UUID,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(society.tenant.id),
                branch = BranchContext(society.tenant.branch),
                actor = ActorContext(person, null, null, null),
            ),
        ) { withRequestContext { block() } }

    private fun openBooks(
        tenant: Tenant,
        today: LocalDate,
    ) {
        val now = OffsetDateTime.now()
        val year =
            dsl
                .insertInto(ACCOUNTING_FISCAL_YEAR)
                .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, tenant.id)
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY${today.year}")
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Financial year ${today.year}")
                .set(ACCOUNTING_FISCAL_YEAR.START_DATE, today.withDayOfYear(1))
                .set(ACCOUNTING_FISCAL_YEAR.END_DATE, today.withDayOfYear(today.lengthOfYear()))
                .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
                .returning(ACCOUNTING_FISCAL_YEAR.ID)
                .fetchSingle()
                .id!!
        dsl
            .insertInto(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, tenant.id)
            .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, year)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, today.monthValue)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Period ${today.monthValue}")
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, today.withDayOfMonth(1))
            .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, today.withDayOfMonth(today.lengthOfMonth()))
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "OPEN")
            .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
            .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
            .execute()
    }

    /** Cash that arrives is debited and cash that left is credited, both on the role `CASH`. */
    private fun approveRule(
        tenant: Tenant,
        today: LocalDate,
    ) = approveRule(
        tenant,
        today,
        "CASH_TRANSFERRED",
        listOf(
            roleLeg(1, PostingSide.DEBIT, AccountRole.CASH).copy(amountSource = "CASH_IN"),
            roleLeg(2, PostingSide.CREDIT, AccountRole.CASH).copy(amountSource = "CASH_OUT"),
        ),
    )

    /** The approved rule of [event], in force from [today], with [legs] of equal amounts. */
    fun approveRule(
        tenant: Tenant,
        today: LocalDate,
        event: String,
        legs: List<PostingRuleLeg>,
    ) {
        val service = context.getBean(PostingRuleService::class.java)
        val tenants =
            TenantAdminOrganisationFixture(
                context.getBean(OrganisationProvisioningService::class.java),
                dsl,
            )
        val rules = PostingRuleFixture(dsl, service, tenants, schema)
        val ledger = payments.ledger(tenant)
        val rule =
            withRequestContext {
                service.createRule(
                    CreatePostingRuleCommand(
                        organisationId = tenant.id,
                        actorId = tenant.maker,
                        code = event.replace('_', '-'),
                        name = "Rule of $event",
                        selector = PostingRuleSelector(event, null, null),
                    ),
                )
            }
        val version = rules.draftVersion(ledger, today, rule = rule.id, versionLegs = legs)
        val samples =
            legs.mapNotNull { it.amountSource }.distinct().map {
                FinancialFact(it, MonetaryAmount(BigDecimal("100"), "KES"))
            }
        rules.submit(ledger, version, samples)
        withRequestContext {
            service.approve(rules.transition(ledger, version.id, tenant.checker))
        }
    }
}
