package com.finaxis.platform.accounting

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleCommand
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.rules.PostingRuleVersionTransitionCommand
import com.finaxis.platform.accounting.application.rules.PreviewPostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.SubmitPostingRuleVersionCommand
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.PostingRuleSampleFacts
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.foundation.ViewCoupledGrants
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.MEMBERSHIP_PERMISSION
import com.finaxis.platform.jooq.tables.references.PERMISSION
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Everything the posting-rule suites need to stand a tenant up and drive a version through its
 * lifecycle: an active organisation with open periods, three accounts, a rule, a checker who may
 * approve, and the maker-checker moves themselves.
 *
 * Extracted from [PostingRuleLifecycleIntegrationTests] rather than duplicated into the other
 * posting-rule suites, so they prove different things about one fixture instead of drifting
 * apart - the same reason `JournalReversalFixture` exists.
 *
 * Every call that reaches an application service does so inside [withRequestContext], because the
 * permission guard resolves a request-scoped bean and there is no controller layer driving these
 * services yet.
 */
internal class PostingRuleFixture(
    private val dsl: DSLContext,
    private val rules: PostingRuleService,
    private val tenants: TenantAdminOrganisationFixture,
    private val schema: JournalSchemaFixture,
) {
    /** An active organisation with a rule, three accounts, open periods and a checker. */
    data class Tenant(
        val organisationId: UUID,
        val branchId: UUID,
        val businessDate: LocalDate,
        val cashAccountId: UUID,
        val liabilityAccountId: UUID,
        val feeAccountId: UUID,
        val ruleId: UUID,
        val checker: UUID,
        val maker: UUID = MAKER,
    )

    /**
     * Provisions the tenant and its first rule, `SAVINGS-DEPOSIT`, with no versions yet. [maker]
     * defaults to the seeded bootstrap administrator; a test in a context other suites share
     * passes a [newUser] instead, so the organisations it creates never appear on that seeded
     * user's memberships.
     */
    fun provisionTenant(
        label: String,
        maker: UUID = MAKER,
    ): Tenant {
        val organisationId = tenants.createActiveOrganisation(label, maker)
        val checker = newChecker("$label-${UUID.randomUUID()}")
        tenants.grantTenantAdmin(organisationId, checker)
        grantDirectly(organisationId, checker, AccountingPermissions.POSTING_RULE_APPROVE)
        grantDirectly(organisationId, maker, AccountingPermissions.POSTING_RULE_APPROVE)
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
        openPeriodsCovering(organisationId, businessDate)
        val partial =
            Tenant(
                organisationId = organisationId,
                branchId = branchId,
                businessDate = businessDate,
                cashAccountId = schema.insertAccount(organisationId, "1010", "ASSET"),
                liabilityAccountId = schema.insertAccount(organisationId, "2010", "LIABILITY"),
                feeAccountId = schema.insertAccount(organisationId, "4010", "INCOME"),
                ruleId = UUID(0, 0),
                checker = checker,
                maker = maker,
            )
        return partial.copy(ruleId = createRule(partial, "SAVINGS-DEPOSIT"))
    }

    /** Creates a rule and returns its identifier. */
    fun createRule(
        tenant: Tenant,
        code: String,
        productClass: String? = null,
        currencyCode: String? = null,
        actor: UUID = tenant.maker,
    ): UUID =
        withRequestContext {
            rules
                .createRule(
                    CreatePostingRuleCommand(
                        organisationId = tenant.organisationId,
                        actorId = actor,
                        code = code,
                        name = "Rule $code",
                        selector =
                            PostingRuleSelector("SAVINGS_DEPOSIT", productClass, currencyCode),
                    ),
                ).id
        }

    /** The legs of a version: two without [feeShare], three with a percentage split when given. */
    fun legs(
        tenant: Tenant,
        feeShare: String? = null,
    ): List<PostingRuleLeg> =
        buildList {
            add(leg(1, PostingSide.DEBIT, tenant.cashAccountId))
            if (feeShare != null) {
                add(leg(2, PostingSide.CREDIT, tenant.feeAccountId, percentage = feeShare))
                add(leg(3, PostingSide.CREDIT, tenant.liabilityAccountId, residual = true))
            } else {
                add(leg(2, PostingSide.CREDIT, tenant.liabilityAccountId))
            }
        }

    /**
     * Creates the next `DRAFT` version of [rule], effective from [from].
     *
     * [versionLegs] defaults to the well-formed pair or triple [legs] builds. It is explicit only
     * where a suite needs a draft that creation accepts and approval would not - `createVersion`
     * checks numbering, field storability and account postability, never the debit-credit shape.
     */
    fun draftVersion(
        tenant: Tenant,
        from: LocalDate,
        feeShare: String? = null,
        rule: UUID = tenant.ruleId,
        versionLegs: List<PostingRuleLeg> = legs(tenant, feeShare),
    ) = withRequestContext {
        rules.createVersion(
            CreatePostingRuleVersionCommand(
                organisationId = tenant.organisationId,
                actorId = tenant.maker,
                ruleId = rule,
                effectiveFrom = from,
                legs = versionLegs,
            ),
        )
    }

    /** Two debit legs and no credit: storable as a draft, refused by submission and by preview. */
    fun oneSidedLegs(tenant: Tenant) =
        listOf(
            leg(1, PostingSide.DEBIT, tenant.cashAccountId),
            leg(2, PostingSide.DEBIT, tenant.feeAccountId),
        )

    /** The submission of [versionId] by [actor], previewing its legs against [facts]. */
    fun submission(
        tenant: Tenant,
        versionId: UUID,
        actor: UUID = tenant.maker,
        facts: List<FinancialFact> = PostingRuleSampleFacts.principal(),
    ) = SubmitPostingRuleVersionCommand(tenant.organisationId, actor, versionId, facts)

    /** Submits as the maker, leaving the version `PENDING_APPROVAL` for a checker to look at. */
    fun submit(
        tenant: Tenant,
        version: PostingRuleVersion,
        facts: List<FinancialFact> = PostingRuleSampleFacts.principal(),
    ) = withRequestContext { rules.submit(submission(tenant, version.id, tenant.maker, facts)) }

    /** Submits as the maker and approves as the tenant's checker, so the version activates. */
    fun activate(
        tenant: Tenant,
        version: PostingRuleVersion,
    ): PostingRuleVersion {
        submit(tenant, version)
        return withRequestContext { rules.approve(transition(tenant, version.id, tenant.checker)) }
    }

    /** Reads one version back through the service, permission-gated as any caller would. */
    fun version(
        tenant: Tenant,
        versionId: UUID,
    ) = withRequestContext { rules.getVersion(tenant.organisationId, versionId, tenant.maker) }

    fun transition(
        tenant: Tenant,
        versionId: UUID,
        actor: UUID,
        reason: String? = null,
    ) = PostingRuleVersionTransitionCommand(tenant.organisationId, actor, versionId, reason)

    /** Retires a version, closing its window on [effectiveTo]. Both arguments are mandatory. */
    fun retire(
        tenant: Tenant,
        versionId: UUID,
        actor: UUID,
        reason: String? = "Product withdrawn",
        effectiveTo: LocalDate? = tenant.businessDate,
    ) = rules.retire(
        PostingRuleVersionTransitionCommand(
            organisationId = tenant.organisationId,
            actorId = actor,
            versionId = versionId,
            reason = reason,
            effectiveTo = effectiveTo,
        ),
    )

    /**
     * A tenant member who may approve, and who has approved nothing yet.
     *
     * Retirement refuses the actor who approved the version exactly as approval refuses the actor
     * who submitted it, so closing an activated version always needs a third person.
     */
    fun approver(
        tenant: Tenant,
        label: String,
    ): UUID {
        val actor = newChecker("$label-${UUID.randomUUID()}")
        tenants.grantTenantAdmin(tenant.organisationId, actor)
        grantDirectly(tenant.organisationId, actor, AccountingPermissions.POSTING_RULE_APPROVE)
        return actor
    }

    /**
     * A `SAVINGS_DEPOSIT` intent of one `PRINCIPAL` fact.
     *
     * [currency] defaults to the tenant's functional currency, which is what every case but one
     * wants. The exception is issue #95's first defect: facts supplied in a currency the tenant
     * does not post in used to dry-run clean and post red, and stating that needs an intent whose
     * amount is denominated elsewhere.
     */
    fun intent(
        principal: String,
        productClass: String? = null,
        positionReference: String? = null,
        currency: String = FUNCTIONAL_CURRENCY,
    ) = PostingIntent.Facts(
        "SAVINGS_DEPOSIT",
        listOf(
            FinancialFact(
                "PRINCIPAL",
                MonetaryAmount(BigDecimal(principal), currency),
                positionReference,
            ),
        ),
        productClass,
    )

    fun context(
        tenant: Tenant,
        actor: UUID,
    ) = AccountingContext(tenant.organisationId, tenant.branchId, actor)

    /**
     * Asks what a posting of [principal] would do on [postingDate].
     *
     * [currency] and [mode] exist for issue #95: the first denominates the facts somewhere other
     * than the tenant's functional currency, and the second asks for a defect as data instead of
     * as a throw. Both default to what every pre-existing caller already asked for.
     */
    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    fun dryRun(
        tenant: Tenant,
        principal: String,
        postingDate: LocalDate,
        actor: UUID = tenant.maker,
        currency: String = FUNCTIONAL_CURRENCY,
        mode: PostingRuleDryRunMode = PostingRuleDryRunMode.STRICT,
    ) = rules.dryRun(
        PostingRuleDryRunCommand(
            context(tenant, actor),
            intent(principal, currency = currency),
            postingDate,
            mode,
        ),
    )

    /**
     * Asks what the version [versionId] names would post for [principal], selecting nothing.
     *
     * The facts come from [intent] so that a preview and a dry run of the same amount are asked
     * the same question; the event code and product class that intent also carries are dropped,
     * because preview bypasses the selection that would have consumed them.
     */
    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    fun preview(
        tenant: Tenant,
        versionId: UUID,
        principal: String,
        actor: UUID = tenant.maker,
        currency: String = FUNCTIONAL_CURRENCY,
        mode: PostingRuleDryRunMode = PostingRuleDryRunMode.REPORT_PROBLEM,
    ) = rules.previewVersion(
        PreviewPostingRuleVersionCommand(
            organisationId = tenant.organisationId,
            actorId = actor,
            versionId = versionId,
            facts = intent(principal, currency = currency).facts,
            mode = mode,
        ),
    )

    /** Withdraws an account from use, as an administrator would after a version was approved. */
    fun deactivateAccount(
        tenant: Tenant,
        accountId: UUID,
    ) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, "INACTIVE")
            .set(GL_ACCOUNT.UPDATED_AT, OffsetDateTime.now())
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(tenant.organisationId))
            .and(GL_ACCOUNT.ID.eq(accountId))
            .execute()
    }

    /** Runs [block] with the tenant, branch and actor bound, as the engine needs. */
    fun <T> inContext(
        tenant: Tenant,
        actorId: UUID,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(tenant.organisationId),
                branch = BranchContext(tenant.branchId),
                actor = ActorContext(actorId, null, null, null),
            ),
        ) { withRequestContext(block) }

    fun journalCount(tenant: Tenant) =
        dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))

    fun transitionNames(
        tenant: Tenant,
        versionId: UUID,
    ) = dsl
        .select(POSTING_RULE_VERSION_TRANSITION_LOG.TRANSITION_NAME)
        .from(POSTING_RULE_VERSION_TRANSITION_LOG)
        .where(POSTING_RULE_VERSION_TRANSITION_LOG.ORGANISATION_ID.eq(tenant.organisationId))
        .and(POSTING_RULE_VERSION_TRANSITION_LOG.ENTITY_ID.eq(versionId))
        .orderBy(POSTING_RULE_VERSION_TRANSITION_LOG.ID)
        .fetch(POSTING_RULE_VERSION_TRANSITION_LOG.TRANSITION_NAME)
        .filterNotNull()

    /**
     * The tenant's successful posting-rule audit actions, sorted. A refused attempt writes a
     * `DENIED` row under the same action (#364); [deniedActions] reads those.
     */
    fun auditActions(tenant: Tenant) =
        dsl
            .select(AUDIT_EVENT.ACTION)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
            .and(AUDIT_EVENT.ACTION.like("posting_rule.%"))
            .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
            .fetch(AUDIT_EVENT.ACTION)
            .filterNotNull()
            .sorted()

    /** The tenant's refused (`DENIED`) posting-rule audit actions, sorted (#364). */
    fun deniedActions(tenant: Tenant) =
        dsl
            .select(AUDIT_EVENT.ACTION)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
            .and(AUDIT_EVENT.ACTION.like("posting_rule.%"))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .fetch(AUDIT_EVENT.ACTION)
            .filterNotNull()
            .sorted()

    /**
     * The metadata of the tenant's only successful audit row for [action], as the audit store
     * holds it; a refused attempt's `DENIED` row under the same action is not it (#364).
     */
    fun auditMetadata(
        tenant: Tenant,
        action: String,
    ): Map<String, Any?> =
        MAPPER.readValue(
            dsl
                .select(AUDIT_EVENT.METADATA_JSONB)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
                .and(AUDIT_EVENT.ACTION.eq(action))
                .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
                .fetchOne(AUDIT_EVENT.METADATA_JSONB)!!
                .data(),
            object : TypeReference<Map<String, Any?>>() {},
        )

    private fun leg(
        number: Int,
        side: PostingSide,
        account: UUID,
        percentage: String = "100",
        residual: Boolean = false,
    ) = PostingRuleLeg(
        number,
        side,
        LegAccount.Fixed(account),
        "PRINCIPAL",
        BigDecimal(percentage),
        residual,
        null,
    )

    /** Two fiscal years of open monthly periods around the business date. */
    private fun openPeriodsCovering(
        organisationId: UUID,
        date: LocalDate,
    ) {
        val now = OffsetDateTime.now()
        listOf(date.year - 2, date.year - 1, date.year).forEach { year ->
            val yearId =
                dsl
                    .insertInto(ACCOUNTING_FISCAL_YEAR)
                    .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, organisationId)
                    .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY$year")
                    .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Financial year $year")
                    .set(ACCOUNTING_FISCAL_YEAR.START_DATE, LocalDate.of(year, 1, 1))
                    .set(ACCOUNTING_FISCAL_YEAR.END_DATE, LocalDate.of(year, 12, 31))
                    .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
                    .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
                    .returning(ACCOUNTING_FISCAL_YEAR.ID)
                    .fetchOne()!!
                    .id!!
            (1..12).forEach { month ->
                val first = LocalDate.of(year, month, 1)
                dsl
                    .insertInto(ACCOUNTING_FISCAL_PERIOD)
                    .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, organisationId)
                    .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, yearId)
                    .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, month)
                    .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Period $month")
                    .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, first)
                    .set(
                        ACCOUNTING_FISCAL_PERIOD.END_DATE,
                        first.withDayOfMonth(first.lengthOfMonth()),
                    ).set(ACCOUNTING_FISCAL_PERIOD.STATUS, "OPEN")
                    .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
                    .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
                    .execute()
            }
        }
    }

    /** A fresh active user with no membership, to act as a tenant's maker. */
    fun newUser(label: String): UUID = newChecker("$label-${UUID.randomUUID()}")

    private fun newChecker(label: String): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.USERNAME, "rule.checker.$label")
            .set(USER_ACCOUNT.EMAIL, "rule.checker.$label@finaxis.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Rule Checker")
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
        private val MAPPER = ObjectMapper()

        /** The functional currency every organisation this fixture provisions is denominated in. */
        const val FUNCTIONAL_CURRENCY = "KES"

        /** The `V3` bootstrap administrator, and the maker of every version here. */
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        /** A user with no membership in the tenant, for the permission-gate assertions. */
        val STRANGER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
    }
}
