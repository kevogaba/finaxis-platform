package com.finaxis.platform.segregation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.shares.application.dividend.DividendApprovalService
import com.finaxis.platform.shares.application.query.ShareActor
import org.jooq.DSLContext
import java.util.UUID

/** Seeds what one tenant holds in the shares (#551) and deposits (#585) modules. */
internal class SocietySharesSeeder(
    private val dsl: DSLContext,
    private val dividends: DividendApprovalService,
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
        val holder =
            ShareAccountSeeder.Holder(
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
        attachEvidence(organisation, admin, dividend)
        val depositAccounts = DepositAccountSeeder(dsl).seed(holder, deposits)
        return products + deposits + depositAccounts + shares +
            mapOf(
                ResourceKind.DECEASED_SHARE_ACCOUNT to deceased,
                ResourceKind.DIVIDEND_DECLARATION to dividend,
            )
    }

    /** The evidence of [dividend] is a real file, so that a tenant reads its own. */
    private fun attachEvidence(
        organisation: UUID,
        admin: UUID,
        dividend: UUID,
    ) {
        TenantDataScope.within(organisation) {
            dividends.attachEvidence(
                ShareActor(admin, organisation),
                dividend,
                "%PDF-1.7 segregation".toByteArray(),
                "application/pdf",
            )
        }
    }
}
