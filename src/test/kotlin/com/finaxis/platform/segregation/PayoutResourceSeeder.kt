package com.finaxis.platform.segregation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.jooq.tables.references.MEMBER_PAYOUT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.PAYOUT_BATCH
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.payments.application.payout.MemberPayoutAccountService
import com.finaxis.platform.payments.application.payout.NewMemberPayoutAccount
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.PayoutBeneficiary
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants how a tenant pays a member (#572): their approved bank account and a proposed one, a
 * payout that waits for them, a batch that waits for its second person and one whose file was made.
 */
internal class PayoutResourceSeeder(
    private val dsl: DSLContext,
    private val accounts: MemberPayoutAccountService,
    private val files: SeededFiles,
) {
    /** The payouts of [organisation], over what is already [seeded]. */
    fun seed(
        organisation: UUID,
        admin: UUID,
        marker: String,
        seeded: Map<ResourceKind, UUID>,
    ): Map<ResourceKind, UUID> {
        val member = seeded.getValue(ResourceKind.CHANGED_MEMBER)
        approvedAccount(organisation, admin, member)
        return mapOf(
            ResourceKind.MEMBER_PAYOUT_ACCOUNT to proposal(organisation, admin, member, marker),
            ResourceKind.PAYOUT to payout(organisation, admin, marker, seeded),
            ResourceKind.PAYOUT_BATCH to batch(organisation, admin, seeded),
            ResourceKind.EXPORTED_PAYOUT_BATCH to
                batch(organisation, admin, seeded).also {
                    export(it, admin, files.store(organisation, admin, "Asha,$marker\r\n"))
                },
        )
    }

    /** Through the service, because the details route opens its envelope. */
    private fun proposal(
        organisation: UUID,
        admin: UUID,
        member: UUID,
        marker: String,
    ): UUID =
        TenantDataScope.within(organisation) {
            accounts
                .propose(
                    PaymentActor(admin, organisation),
                    NewMemberPayoutAccount(
                        memberId = member,
                        channel = PayoutChannel.MOBILE_MONEY,
                        beneficiary = PayoutBeneficiary(marker, "+254712345678", null, null),
                        preferred = false,
                    ),
                ).id
        }

    /** The account a batch would pay; nothing opens its envelope. */
    private fun approvedAccount(
        organisation: UUID,
        admin: UUID,
        member: UUID,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_PAYOUT_ACCOUNT)
            .set(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID, organisation)
            .set(MEMBER_PAYOUT_ACCOUNT.MEMBER_ID, member)
            .set(MEMBER_PAYOUT_ACCOUNT.CHANNEL, "BANK")
            .set(MEMBER_PAYOUT_ACCOUNT.BENEFICIARY_ENC, "not-read")
            .set(MEMBER_PAYOUT_ACCOUNT.ACCOUNT_MASKED, "****4567")
            .set(MEMBER_PAYOUT_ACCOUNT.PREFERRED, true)
            .set(MEMBER_PAYOUT_ACCOUNT.STATUS, "APPROVED")
            .set(MEMBER_PAYOUT_ACCOUNT.PROPOSED_BY, admin)
            .set(MEMBER_PAYOUT_ACCOUNT.PROPOSED_AT, now)
            .set(MEMBER_PAYOUT_ACCOUNT.DECIDED_BY, admin)
            .set(MEMBER_PAYOUT_ACCOUNT.DECIDED_AT, now)
            .set(MEMBER_PAYOUT_ACCOUNT.SELF_APPROVED, true)
            .set(MEMBER_PAYOUT_ACCOUNT.CREATED_AT, now)
            .set(MEMBER_PAYOUT_ACCOUNT.UPDATED_AT, now)
            .execute()
    }

    private fun payout(
        organisation: UUID,
        admin: UUID,
        marker: String,
        seeded: Map<ResourceKind, UUID>,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(PAYOUT_INSTRUCTION)
            .set(PAYOUT_INSTRUCTION.ORGANISATION_ID, organisation)
            .set(PAYOUT_INSTRUCTION.PAYOUT_NUMBER, "P00000001")
            .set(PAYOUT_INSTRUCTION.SOURCE_MODULE, "segregation")
            .set(PAYOUT_INSTRUCTION.SOURCE_REFERENCE, marker)
            .set(PAYOUT_INSTRUCTION.MEMBER_ID, seeded.getValue(ResourceKind.CHANGED_MEMBER))
            .set(PAYOUT_INSTRUCTION.BRANCH_ID, seeded.getValue(ResourceKind.BRANCH))
            .set(PAYOUT_INSTRUCTION.AMOUNT, BigDecimal.TEN)
            .set(PAYOUT_INSTRUCTION.CURRENCY_CODE, "KES")
            .set(PAYOUT_INSTRUCTION.CHANNEL, "BANK")
            .set(PAYOUT_INSTRUCTION.SOURCE_JOURNAL_ID, seeded.getValue(ResourceKind.JOURNAL))
            .set(PAYOUT_INSTRUCTION.STATUS, "PENDING")
            .set(PAYOUT_INSTRUCTION.PROPOSED_BY, admin)
            .set(PAYOUT_INSTRUCTION.PROPOSED_AT, now)
            .set(PAYOUT_INSTRUCTION.CREATED_AT, now)
            .set(PAYOUT_INSTRUCTION.UPDATED_AT, now)
            .returning(PAYOUT_INSTRUCTION.ID)
            .fetchSingle()
            .id!!
    }

    private fun export(
        batch: UUID,
        admin: UUID,
        file: UUID,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .update(PAYOUT_BATCH)
            .set(PAYOUT_BATCH.STATUS, "EXPORTED")
            .set(PAYOUT_BATCH.DECIDED_BY, admin)
            .set(PAYOUT_BATCH.DECIDED_AT, now)
            .set(PAYOUT_BATCH.SELF_APPROVED, true)
            .set(PAYOUT_BATCH.STORED_OBJECT_ID, file)
            .set(PAYOUT_BATCH.EXPORTED_AT, now)
            .where(PAYOUT_BATCH.ID.eq(batch))
            .execute()
    }

    private fun batch(
        organisation: UUID,
        admin: UUID,
        seeded: Map<ResourceKind, UUID>,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(PAYOUT_BATCH)
            .set(PAYOUT_BATCH.ORGANISATION_ID, organisation)
            .set(
                PAYOUT_BATCH.SETTLEMENT_ACCOUNT_ID,
                seeded.getValue(ResourceKind.SETTLEMENT_ACCOUNT),
            ).set(
                PAYOUT_BATCH.FILE_PROFILE_ID,
                seeded.getValue(ResourceKind.PAYOUT_FILE_PROFILE),
            ).set(PAYOUT_BATCH.PAYOUT_COUNT, 1)
            .set(PAYOUT_BATCH.TOTAL_AMOUNT, BigDecimal.TEN)
            .set(PAYOUT_BATCH.STATUS, "PENDING")
            .set(PAYOUT_BATCH.PROPOSED_BY, admin)
            .set(PAYOUT_BATCH.PROPOSED_AT, now)
            .set(PAYOUT_BATCH.CREATED_AT, now)
            .set(PAYOUT_BATCH.UPDATED_AT, now)
            .returning(PAYOUT_BATCH.ID)
            .fetchSingle()
            .id!!
    }
}
