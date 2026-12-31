package com.finaxis.platform.segregation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.deposits.application.declaration.InterestPaymentService
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.unclaimed.UnclaimedCaseService
import com.finaxis.platform.jooq.tables.references.BYLAW_PARAMETER
import com.finaxis.platform.jooq.tables.references.BYLAW_POLICY_VERSION
import com.finaxis.platform.lending.application.applications.LoanDocumentService
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.shares.application.dividend.DividendApprovalService
import com.finaxis.platform.shares.application.query.ShareActor
import org.jooq.DSLContext
import org.jooq.JSONB
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Seeds what one tenant holds in the shares (#551), deposits (#585) and lending (#603) modules. */
internal class SocietySharesSeeder(
    private val dsl: DSLContext,
    private val dividends: DividendApprovalService,
    private val interest: InterestPaymentService,
    private val unclaimed: UnclaimedCaseService,
    private val loanDocuments: LoanDocumentService,
    private val businessDates: MemberBusinessDateLookup,
) {
    /** A share product of the tenant, and an account of it with a movement and a reversal. */
    fun seed(
        organisation: UUID,
        admin: UUID,
        marker: String,
        seeded: Map<ResourceKind, UUID>,
    ): Map<ResourceKind, UUID> {
        val today = requireNotNull(businessDates.currentBusinessDate(organisation))
        val products =
            ShareResourceSeeder(dsl).seed(
                organisation,
                admin,
                marker,
                seeded.getValue(ResourceKind.APPROVED_ACCOUNT_MAPPING_SET),
                today.plusMonths(1),
            )
        val deposits =
            DepositResourceSeeder(dsl).seed(
                organisation,
                admin,
                marker,
                seeded.getValue(ResourceKind.APPROVED_ACCOUNT_MAPPING_SET),
                today.plusMonths(1),
            )
        val holder = holder(organisation, admin, marker, seeded, today)
        val product = products.getValue(ResourceKind.SHARE_PRODUCT)
        val accounts = ShareAccountSeeder(dsl)
        val shares = accounts.seed(holder, product)
        val deceased =
            accounts.seedEmpty(
                holder.copy(
                    member = seeded.getValue(ResourceKind.DECEASED_MEMBER),
                    marker = "$marker-D",
                ),
                product,
            )
        val dividend =
            DividendSeeder(dsl).seed(
                holder,
                seeded.getValue(ResourceKind.SURPLUS_APPROPRIATION),
                product,
                shares.getValue(ResourceKind.SHARE_ACCOUNT),
            )
        val depositAccounts =
            DepositAccountSeeder(dsl).seed(
                holder,
                deposits +
                    seeded.filterKeys {
                        it == ResourceKind.FISCAL_YEAR || it == ResourceKind.MEMBER_EXIT
                    },
            )
        approveBylaws(organisation, admin)
        attachEvidence(
            DepositActor(admin, organisation),
            dividend,
            depositAccounts.getValue(ResourceKind.BOSA_INTEREST_DECLARATION),
            depositAccounts.getValue(ResourceKind.UNCLAIMED_CASE),
        )
        return products + deposits + depositAccounts + shares +
            LendingResourceSeeder(dsl, loanDocuments).seed(holder) +
            mapOf(
                ResourceKind.DECEASED_SHARE_ACCOUNT to deceased,
                ResourceKind.DIVIDEND_DECLARATION to dividend,
            )
    }

    /**
     * By-laws in force, which what a withdrawal would meet is read against. They state who may
     * join, because a member is captured only of a type that they allow.
     */
    private fun approveBylaws(
        organisation: UUID,
        admin: UUID,
    ) {
        val now = OffsetDateTime.now()
        val version =
            dsl
                .insertInto(BYLAW_POLICY_VERSION)
                .set(BYLAW_POLICY_VERSION.ORGANISATION_ID, organisation)
                .set(BYLAW_POLICY_VERSION.VERSION_NUMBER, BYLAWS_IN_FORCE)
                .set(BYLAW_POLICY_VERSION.STATUS, "APPROVED")
                .set(BYLAW_POLICY_VERSION.EFFECTIVE_FROM, LocalDate.of(2020, 1, 1))
                .set(BYLAW_POLICY_VERSION.PROPOSED_BY, admin)
                .set(BYLAW_POLICY_VERSION.PROPOSED_AT, now)
                .set(BYLAW_POLICY_VERSION.DECIDED_BY, admin)
                .set(BYLAW_POLICY_VERSION.DECIDED_AT, now)
                .set(BYLAW_POLICY_VERSION.CREATED_AT, now)
                .set(BYLAW_POLICY_VERSION.UPDATED_AT, now)
                .returning(BYLAW_POLICY_VERSION.ID)
                .fetchSingle()
                .id!!
        dsl
            .insertInto(BYLAW_PARAMETER)
            .set(BYLAW_PARAMETER.ORGANISATION_ID, organisation)
            .set(BYLAW_PARAMETER.POLICY_VERSION_ID, version)
            .set(BYLAW_PARAMETER.PARAMETER_KEY, "allowed_member_types")
            .set(BYLAW_PARAMETER.VALUE, JSONB.jsonb("""["INDIVIDUAL"]"""))
            .set(BYLAW_PARAMETER.CREATED_AT, now)
            .execute()
    }

    /** Whose shares and deposits are seeded, and what they hang on. */
    private fun holder(
        organisation: UUID,
        admin: UUID,
        marker: String,
        seeded: Map<ResourceKind, UUID>,
        today: LocalDate,
    ) = ShareAccountSeeder.Holder(
        organisation = organisation,
        admin = admin,
        marker = marker,
        member = seeded.getValue(ResourceKind.CHANGED_MEMBER),
        receiver = seeded.getValue(ResourceKind.MEMBER),
        branch = seeded.getValue(ResourceKind.BRANCH),
        journal = seeded.getValue(ResourceKind.JOURNAL),
        openingBatch = seeded.getValue(ResourceKind.OPENING_BATCH),
        today = today,
    )

    /**
     * The evidence of [dividend] and the minutes of [declaration] and [case] are real files,
     * so that a tenant reads its own.
     */
    private fun attachEvidence(
        admin: DepositActor,
        dividend: UUID,
        declaration: UUID,
        case: UUID,
    ) {
        TenantDataScope.within(admin.organisationId) {
            dividends.attachEvidence(
                ShareActor(admin.actorId, admin.organisationId),
                dividend,
                "%PDF-1.7 segregation".toByteArray(),
                "application/pdf",
            )
            interest.attachMinute(
                admin,
                declaration,
                "%PDF-1.7 segregation".toByteArray(),
                "application/pdf",
            )
            unclaimed.attachMinute(
                admin,
                case,
                "%PDF-1.7 segregation".toByteArray(),
                "application/pdf",
            )
        }
    }

    private companion object {
        /** After version 1, which [seedBylaw] proposed and which waits for a decision. */
        const val BYLAWS_IN_FORCE = 2
    }
}
