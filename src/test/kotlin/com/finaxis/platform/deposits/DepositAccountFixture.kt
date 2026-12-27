package com.finaxis.platform.deposits

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.DepositProductFixture.Tenant
import com.finaxis.platform.deposits.application.account.CreditDepositCommand
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.account.DepositMovementService
import com.finaxis.platform.deposits.application.product.CreateDepositProductCommand
import com.finaxis.platform.deposits.application.product.DepositProductService
import com.finaxis.platform.deposits.application.product.DepositProductVersionService
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DayCount
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.RateTier
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.deposits.domain.TierMethod
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.MemberSchemaFixture
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A society that can take deposits (#588): what [DepositProductFixture] gives, with a branch, open
 * books and one BOSA and one ordinary savings product whose terms are in force. Money is added
 * through the movement service, in the posting transaction its callers open.
 */
internal class DepositAccountFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    /** The products, packs and settings of the tenant. */
    val products = DepositProductFixture(context, dsl, database)
    private val tenants =
        TenantAdminOrganisationFixture(bean<OrganisationProvisioningService>(), dsl)
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    /** A tenant with a branch, a product of each family, and one who takes the money in. */
    data class Society(
        val tenant: Tenant,
        val branch: UUID,
        val bosa: UUID,
        val savings: UUID,
        val cashier: UUID,
    ) {
        val id: UUID = tenant.id
        val today: LocalDate = tenant.today
    }

    /** A society with the products `DEP` and `SAV`. */
    fun society(): Society {
        val tenant = products.tenant()
        val branch = branch(tenant.id, "HQ")
        openBooks(tenant)
        bean<TenantDataKeyService>().createInitialKey(tenant.id, SystemActor.ID)
        return Society(
            tenant = tenant,
            branch = branch,
            bosa = product(tenant, BosaPolicy, DepositProductType.MEMBER_DEPOSIT, "DEP"),
            savings = product(tenant, SavingsPolicy, DepositProductType.ORDINARY, "SAV"),
            cashier = products.outsider(),
        )
    }

    /** An ACTIVE branch [code] of the organisation. */
    fun branch(
        organisation: UUID,
        code: String,
    ): UUID = members.branch(organisation, code)

    /** A product [code] of [tenant] of the [type], its terms approved from today. */
    fun product(
        tenant: Tenant,
        policy: FamilyPolicy,
        type: DepositProductType,
        code: String,
    ): UUID =
        withRequestContext {
            val maker = DepositActor(tenant.maker, tenant.id)
            val created =
                bean<DepositProductService>().create(
                    maker,
                    policy,
                    CreateDepositProductCommand(code, "Product $code", type),
                )
            val versions = bean<DepositProductVersionService>()
            val terms = terms(tenant, policy)
            val version = versions.propose(maker, policy, created.id, terms)
            versions.approve(DepositActor(tenant.checker, tenant.id), policy, version.id)
            created.id
        }

    /** A product of [society] with no terms in force. */
    fun productWithoutTerms(
        society: Society,
        policy: FamilyPolicy,
        type: DepositProductType,
        code: String,
    ): UUID =
        withRequestContext {
            bean<DepositProductService>()
                .create(
                    DepositActor(society.tenant.maker, society.id),
                    policy,
                    CreateDepositProductCommand(code, "Product $code", type),
                ).id
        }

    private fun terms(
        tenant: Tenant,
        policy: FamilyPolicy,
    ): DepositTerms {
        val plain =
            DepositTerms(
                effectiveFrom = tenant.today,
                dayCount = DayCount.ACTUAL_365,
                interestPayment = InterestPayment.YEARLY,
                mappingSetId = tenant.mappingSetId,
            )
        if (policy == BosaPolicy) return plain
        return plain.copy(
            interestPayment = InterestPayment.MONTHLY,
            rateTiers = listOf(RateTier(BigDecimal.ZERO, BigDecimal("3"))),
            tierMethod = TierMethod.WHOLE,
            dormancyMonths = SIX_MONTHS,
        )
    }

    /** A member [number] of [society]'s branch, `ACTIVE` unless [status] says otherwise. */
    fun member(
        society: Society,
        number: String?,
        status: String = "ACTIVE",
        branch: UUID = society.branch,
    ): UUID =
        members.member(
            society.id,
            branch,
            MemberSchemaFixture.Row(
                number,
                status,
                admittedOn = number?.let { LocalDate.parse("2027-01-01") },
            ),
        )

    /** A person holding [codes], and the views they imply, tenant-wide or at [branch] only. */
    fun officer(
        organisation: UUID,
        vararg codes: String,
        branch: UUID? = null,
    ): UUID {
        val person = products.outsider()
        withRequestContext {
            if (branch == null) {
                tenants.grantTenantPermissionsWithViews(organisation, person, *codes)
            } else {
                tenants.grantBranchPermissionsWithViews(organisation, branch, person, *codes)
            }
        }
        return person
    }

    /** Adds [amount] to the member's one BOSA account, which the first payment opens. */
    fun contribute(
        society: Society,
        member: UUID,
        amount: String,
        reference: String = "receipt-${uuidV7()}",
    ): ObligationOutcome =
        credit(
            society,
            member,
            CreditTarget.Product(BosaPolicy, society.bosa),
            amount,
            reference,
        )

    /** Adds [amount] to [target] for [member], in a posting transaction of its own. */
    fun credit(
        society: Society,
        member: UUID,
        target: CreditTarget,
        amount: String,
        reference: String = "receipt-${uuidV7()}",
    ): ObligationOutcome =
        posting(society, homeBranch(member)) {
            bean<DepositMovementService>()
                .credit(command(society, member, target, amount, reference))
        }

    /** The credit [credit] makes. */
    fun command(
        society: Society,
        member: UUID,
        target: CreditTarget,
        amount: String,
        reference: String,
    ) = CreditDepositCommand(
        society.id,
        society.cashier,
        member,
        target,
        BigDecimal(amount),
        reference,
    )

    /** Undoes the credit that [journal] posted, as [by] in [branch]. */
    fun reverse(
        society: Society,
        journal: UUID,
        by: UUID,
        branch: UUID = society.branch,
    ) = posting(society, branch, by) {
        bean<DepositMovementService>().reverseCredit(society.id, by, journal)
    }

    /** Runs [block] in a posting transaction of [person] in [branch], as a receipt does. */
    fun <T : Any> posting(
        society: Society,
        branch: UUID = society.branch,
        person: UUID = society.cashier,
        block: () -> T,
    ): T =
        asOfficer(society, person, branch) {
            bean<PostingTransactionBoundary>().execute("deposit test", block)
        }

    /** Runs [block] as a request of [person] in [branch] would, which the ledger checks. */
    fun <T> asOfficer(
        society: Society,
        person: UUID,
        branch: UUID,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(society.id),
                branch = BranchContext(branch),
                actor = ActorContext(person, null, null, null),
            ),
        ) { withRequestContext { block() } }

    /** Stores the society's switch for the second person on an account request (N13). */
    fun switchRequests(
        society: Society,
        on: Boolean,
    ) = products.switchSecondPerson(
        society.tenant,
        on,
        "require_maker_checker_for_deposit_accounts",
    )

    private fun homeBranch(member: UUID): UUID =
        dsl
            .select(MEMBER.HOME_BRANCH_ID)
            .from(MEMBER)
            .where(MEMBER.ID.eq(member))
            .fetchSingle()
            .value1()!!

    /** The fiscal period of [tenant]'s business date, open, and the journal counter. */
    private fun openBooks(tenant: Tenant) {
        val today = tenant.today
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
        journals.insertJournalCounter(tenant.id, 1)
    }

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    private companion object {
        const val SIX_MONTHS = 6
    }
}
