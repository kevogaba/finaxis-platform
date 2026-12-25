package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.accounting.application.mapping.AccountMappingSetDecisionCommand
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.mapping.CreateAccountMappingSetCommand
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleCommand
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.rules.PostingRuleVersionTransitionCommand
import com.finaxis.platform.accounting.application.rules.SubmitPostingRuleVersionCommand
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** The books of a society that charges an entrance fee, and what can be wrong with them. */
open class MemberEntranceFeeTestSupport(
    mockMvc: MockMvc,
    dsl: DSLContext,
    apiJsonCodec: ApiJsonCodec,
    organisationProvisioningService: OrganisationProvisioningService,
) : MemberApplicationApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
    @Autowired private lateinit var rules: PostingRuleService

    @Autowired private lateinit var mappingSets: AccountMappingSetService

    /** The accounts, rule and mapping set of a society that charges a fee. */
    protected class Books(
        val cash: UUID,
        val income: UUID,
        val mappingSet: UUID,
    )

    /** An open January 2045, two accounts, the posting rule and the mapping set of [society]. */
    protected fun books(
        society: Society,
        chooseMappingSet: Boolean = true,
    ): Books {
        val organisation = society.tenant.id
        val maker = seedUser("books-maker")
        val checker = seedUser("books-checker")
        fixture.grantTenantAdmin(organisation, maker)
        fixture.grantTenantAdmin(organisation, checker)
        openYear(organisation)
        val schema = JournalSchemaFixture(dsl)
        val currency = society.rules.currency
        val cash = schema.insertAccount(organisation, "1010", "ASSET", currency)
        val income = schema.insertAccount(organisation, "4010", "INCOME", currency)
        rule(organisation, currency, maker, checker)
        val set = mappingSet(organisation, maker, checker, cash, income)
        if (chooseMappingSet) chooseMappingSet(society, set)
        return Books(cash, income, set)
    }

    private fun rule(
        organisation: UUID,
        currency: String,
        maker: UUID,
        checker: UUID,
    ) {
        val fact = FinancialFact("ENTRANCE_FEE", MonetaryAmount(BigDecimal("500"), currency))
        withRequestContext {
            val rule =
                rules.createRule(
                    CreatePostingRuleCommand(
                        organisationId = organisation,
                        actorId = maker,
                        code = "ENTRANCE-FEE",
                        name = "Entrance fee",
                        selector = PostingRuleSelector("MEMBER_ENTRANCE_FEE", null, null),
                    ),
                )
            val version =
                rules.createVersion(
                    CreatePostingRuleVersionCommand(
                        organisationId = organisation,
                        actorId = maker,
                        ruleId = rule.id,
                        effectiveFrom = EFFECTIVE,
                        legs =
                            listOf(
                                leg(1, PostingSide.DEBIT, AccountRole.SETTLEMENT),
                                leg(2, PostingSide.CREDIT, AccountRole.FEES),
                            ),
                    ),
                )
            rules.submit(
                SubmitPostingRuleVersionCommand(organisation, maker, version.id, listOf(fact)),
            )
            rules.approve(
                PostingRuleVersionTransitionCommand(organisation, checker, version.id, null),
            )
        }
    }

    private fun mappingSet(
        organisation: UUID,
        maker: UUID,
        checker: UUID,
        cash: UUID,
        income: UUID,
    ): UUID =
        withRequestContext {
            val draft =
                mappingSets.create(
                    CreateAccountMappingSetCommand(
                        organisationId = organisation,
                        actorId = maker,
                        code = "MEMBER-FEES",
                        name = "Member fees",
                        description = null,
                        mappings =
                            listOf(
                                AccountMapping(AccountRole.SETTLEMENT, cash),
                                AccountMapping(AccountRole.FEES, income),
                            ),
                    ),
                )
            mappingSets.submit(AccountMappingSetDecisionCommand(organisation, maker, draft.id))
            mappingSets.approve(AccountMappingSetDecisionCommand(organisation, checker, draft.id))
            draft.id
        }

    protected fun chooseMappingSet(
        society: Society,
        set: UUID,
    ) {
        transactions.executeWithoutResult {
            settings.updateSettings(
                society.tenant.id,
                mapOf("member_fee_mapping_set_id" to set.toString()),
                uuidV7(),
            )
        }
    }

    private fun leg(
        number: Int,
        side: PostingSide,
        role: AccountRole,
    ) = PostingRuleLeg(
        number,
        side,
        LegAccount.Role(role),
        "ENTRANCE_FEE",
        BigDecimal("100"),
        isResidual = false,
        narrative = null,
    )

    private fun openYear(organisation: UUID) {
        val now = OffsetDateTime.now()
        val year =
            checkNotNull(
                dsl
                    .insertInto(ACCOUNTING_FISCAL_YEAR)
                    .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, organisation)
                    .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY2045")
                    .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Financial year 2045")
                    .set(ACCOUNTING_FISCAL_YEAR.START_DATE, EFFECTIVE)
                    .set(ACCOUNTING_FISCAL_YEAR.END_DATE, LocalDate.of(2045, 12, 31))
                    .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
                    .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
                    .returning(ACCOUNTING_FISCAL_YEAR.ID)
                    .fetchOne()
                    ?.id,
            )
        dsl
            .insertInto(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, organisation)
            .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, year)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, 1)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "January")
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, EFFECTIVE)
            .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, LocalDate.of(2045, 1, 31))
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "OPEN")
            .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
            .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
            .execute()
    }

    protected fun period(
        society: Society,
        status: String,
    ) {
        database.ownerDsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, status)
            .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(society.tenant.id))
            .execute()
    }

    protected fun currency(
        society: Society,
        code: String,
    ) {
        database.ownerDsl
            .update(ORGANISATION)
            .set(ORGANISATION.BASE_CURRENCY_CODE, code)
            .where(ORGANISATION.ID.eq(society.tenant.id))
            .execute()
    }

    /** Sets the proof's reference as no route does for an approved member; answers the old one. */
    protected fun proofReference(
        member: UUID,
        reference: String?,
    ): String? {
        val proof =
            MEMBER_DOCUMENT.MEMBER_ID
                .eq(member)
                .and(MEMBER_DOCUMENT.DOCUMENT_TYPE.eq("PROOF_OF_PAYMENT"))
        val before = dsl.fetchValue(MEMBER_DOCUMENT.PAYMENT_REFERENCE, proof)
        database.ownerDsl
            .update(MEMBER_DOCUMENT)
            .set(MEMBER_DOCUMENT.PAYMENT_REFERENCE, reference)
            .where(proof)
            .execute()
        return before
    }
}
