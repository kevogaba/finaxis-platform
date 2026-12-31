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
import com.finaxis.platform.deposits.application.account.AccountOpening
import com.finaxis.platform.deposits.application.account.CreditDepositCommand
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.account.DepositAccountService
import com.finaxis.platform.deposits.application.account.DepositMovementService
import com.finaxis.platform.deposits.application.account.OpenDepositAccountCommand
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
import com.finaxis.platform.iam.application.authorization.PermissionCacheInvalidator
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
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
    private val database: IsolatedPostgresDatabase,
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
    fun society(
        memberTransfers: Boolean? = null,
        interestTax: String? = null,
        unclaimed: Map<String, String> = emptyMap(),
    ): Society {
        val tenant =
            products.tenant(
                memberTransfers = memberTransfers,
                interestTax = interestTax,
                unclaimed = unclaimed,
            )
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
        change: (DepositTerms) -> DepositTerms = { it },
    ): UUID =
        withRequestContext {
            val (product, version) = proposeTerms(tenant, policy, type, code, change)
            bean<DepositProductVersionService>()
                .approve(DepositActor(tenant.checker, tenant.id), policy, version)
            product
        }

    /** The same with its terms still to be approved; answers the product and its terms. */
    fun proposeTerms(
        tenant: Tenant,
        policy: FamilyPolicy,
        type: DepositProductType,
        code: String,
        change: (DepositTerms) -> DepositTerms = { it },
    ): Pair<UUID, UUID> =
        withRequestContext {
            val maker = DepositActor(tenant.maker, tenant.id)
            val created =
                bean<DepositProductService>().create(
                    maker,
                    policy,
                    CreateDepositProductCommand(code, "Product $code", type),
                )
            val terms = change(terms(tenant, policy))
            val version =
                bean<DepositProductVersionService>().propose(maker, policy, created.id, terms)
            created.id to version.id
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
        admittedOn: LocalDate = LocalDate.parse("2027-01-01"),
    ): UUID =
        members.member(
            society.id,
            branch,
            MemberSchemaFixture.Row(
                number,
                status,
                admittedOn = number?.let { admittedOn },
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

    /** Gives [person], who is an officer already, [codes] tenant-wide too. */
    fun grant(
        organisation: UUID,
        person: UUID,
        vararg codes: String,
    ) {
        withRequestContext {
            tenants.grantTenantPermissionsWithViews(organisation, person, *codes)
        }
        dsl
            .selectFrom(USER_ORGANISATION_MEMBERSHIP)
            .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(organisation))
            .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(person))
            .forEach { bean<PermissionCacheInvalidator>().evictMembership(checkNotNull(it.id)) }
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

    /** A group [number] any two of [signatories] sign for. */
    fun group(
        society: Society,
        number: String,
        signatories: List<UUID>,
    ): UUID {
        val group =
            members.member(
                society.id,
                society.branch,
                MemberSchemaFixture.Row(number, type = "GROUP"),
            )
        dsl
            .update(MEMBER)
            .set(MEMBER.MANDATE_RULE, "ANY_TWO")
            .where(MEMBER.ID.eq(group))
            .execute()
        val now = OffsetDateTime.now()
        signatories.forEach {
            dsl
                .insertInto(MEMBER_SIGNATORY)
                .set(MEMBER_SIGNATORY.ORGANISATION_ID, society.id)
                .set(MEMBER_SIGNATORY.MEMBER_ID, group)
                .set(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID, it)
                .set(MEMBER_SIGNATORY.ROLE, "Official")
                .set(MEMBER_SIGNATORY.CREATED_AT, now)
                .set(MEMBER_SIGNATORY.UPDATED_AT, now)
                .execute()
        }
        return group
    }

    /** An empty account of [product] for [member], of the ordinary savings product by default. */
    fun openSavings(
        society: Society,
        member: UUID,
        product: UUID = society.savings,
    ): UUID = open(society, member, SavingsPolicy, product)

    /** An empty account of [product], a product of [policy]'s family, for [member]. */
    fun open(
        society: Society,
        member: UUID,
        policy: FamilyPolicy,
        product: UUID,
        monthly: String? = null,
    ): UUID {
        val officer = officer(society.id, policy.accountMaintain)
        return asOfficer(society, officer, society.branch) {
            bean<DepositAccountService>()
                .open(
                    DepositActor(officer, society.id),
                    policy,
                    OpenDepositAccountCommand(
                        member,
                        product,
                        AccountOpening(),
                        monthly?.let(::BigDecimal),
                    ),
                ).id
        }
    }

    /** Moves the open business date of [society] to [date], as closing the days before would. */
    fun moveTo(
        society: Society,
        date: LocalDate,
    ) {
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(society.id))
            .execute()
    }

    /** Makes [account] one whose member was last seen on [date]. */
    fun silentSince(
        account: UUID,
        date: LocalDate,
    ) {
        database.ownerDsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.OPENED_ON, date)
            .where(DEPOSIT_ACCOUNT.ID.eq(account))
            .execute()
        dsl
            .update(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.LAST_MEMBER_ACTIVITY_ON, date)
            .where(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .execute()
    }

    /** Gives [society] the account that links the journals of two branches. */
    fun linkBranches(society: Society) {
        val account = journals.insertAccount(society.id, "1900", "ASSET")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .where(GL_ACCOUNT.ID.eq(account))
            .execute()
    }

    /** Puts [member] in [status], as the register's own acts would. */
    fun setMemberStatus(
        member: UUID,
        status: String,
    ) {
        dsl
            .update(MEMBER)
            .set(MEMBER.STATUS, status)
            .where(MEMBER.ID.eq(member))
            .execute()
    }

    /** Undoes the credit that [journal] posted, as [by] in [branch]. */
    fun reverse(
        society: Society,
        journal: UUID,
        by: UUID,
        branch: UUID = society.branch,
    ) = posting(society, branch, by) {
        bean<DepositMovementService>().undo(society.id, by, journal)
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

    /** The fiscal periods from [tenant]'s last month to three months on, open, and the counter. */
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
        (-1L..3L).map(today::plusMonths).filter { it.year == today.year }.forEach { day ->
            dsl
                .insertInto(ACCOUNTING_FISCAL_PERIOD)
                .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, tenant.id)
                .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, year)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, day.monthValue)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Period ${day.monthValue}")
                .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, day.withDayOfMonth(1))
                .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, day.withDayOfMonth(day.lengthOfMonth()))
                .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "OPEN")
                .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
                .execute()
        }
        journals.insertJournalCounter(tenant.id, 1)
    }

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    private companion object {
        const val SIX_MONTHS = 6
    }
}
