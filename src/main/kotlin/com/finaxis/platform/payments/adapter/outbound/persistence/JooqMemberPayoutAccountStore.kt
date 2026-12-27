package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.jooq.tables.references.MEMBER_PAYOUT_ACCOUNT
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.payout.MemberPayoutAccount
import com.finaxis.platform.payments.application.payout.MemberPayoutAccountStore
import com.finaxis.platform.payments.application.payout.NewMemberPayoutAccount
import com.finaxis.platform.payments.domain.MemberPayoutAccountStatus
import com.finaxis.platform.payments.domain.PayoutBeneficiary
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `member_payout_account` (`V116`), the details sealed; tenant-scoped throughout. */
@Component
class JooqMemberPayoutAccountStore(
    private val dsl: DSLContext,
    private val cipher: PayoutBeneficiaryCipher,
) : MemberPayoutAccountStore {
    override fun insert(
        organisationId: UUID,
        account: NewMemberPayoutAccount,
        actorId: UUID,
    ): MemberPayoutAccount {
        // The envelope is bound to the row's id, so it is needed first.
        val id = uuidV7()
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(MEMBER_PAYOUT_ACCOUNT)
            .set(MEMBER_PAYOUT_ACCOUNT.ID, id)
            .set(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID, organisationId)
            .set(MEMBER_PAYOUT_ACCOUNT.MEMBER_ID, account.memberId)
            .set(MEMBER_PAYOUT_ACCOUNT.CHANNEL, account.channel.name)
            .set(
                MEMBER_PAYOUT_ACCOUNT.BENEFICIARY_ENC,
                cipher.seal(organisationId, context(id), account.beneficiary),
            ).set(MEMBER_PAYOUT_ACCOUNT.ACCOUNT_MASKED, account.beneficiary.masked())
            .set(MEMBER_PAYOUT_ACCOUNT.PREFERRED, account.preferred)
            .set(MEMBER_PAYOUT_ACCOUNT.STATUS, MemberPayoutAccountStatus.PENDING.name)
            .set(MEMBER_PAYOUT_ACCOUNT.PROPOSED_BY, actorId)
            .set(MEMBER_PAYOUT_ACCOUNT.PROPOSED_AT, now)
            .set(MEMBER_PAYOUT_ACCOUNT.CREATED_AT, now)
            .set(MEMBER_PAYOUT_ACCOUNT.CREATED_BY, actorId)
            .set(MEMBER_PAYOUT_ACCOUNT.UPDATED_AT, now)
            .set(MEMBER_PAYOUT_ACCOUNT.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toPayoutAccount()
    }

    override fun find(
        organisationId: UUID,
        memberId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): MemberPayoutAccount? {
        if (forUpdate) holdOpen(organisationId, memberId)
        return dsl
            .selectFrom(MEMBER_PAYOUT_ACCOUNT)
            .where(ofMember(organisationId, memberId))
            .and(MEMBER_PAYOUT_ACCOUNT.ID.eq(id))
            .fetchOne()
            ?.toPayoutAccount()
    }

    /**
     * Locks the member's open accounts in one order, so two decisions about them wait for each
     * other. The later one then reads what the first left, in a statement of its own.
     */
    private fun holdOpen(
        organisationId: UUID,
        memberId: UUID,
    ) {
        dsl
            .select(MEMBER_PAYOUT_ACCOUNT.ID)
            .from(MEMBER_PAYOUT_ACCOUNT)
            .where(ofMember(organisationId, memberId))
            .and(MEMBER_PAYOUT_ACCOUNT.STATUS.`in`(OPEN))
            .orderBy(MEMBER_PAYOUT_ACCOUNT.ID)
            .forUpdate()
            .fetch()
    }

    override fun beneficiaryOf(account: MemberPayoutAccount): PayoutBeneficiary? =
        dsl
            .select(MEMBER_PAYOUT_ACCOUNT.BENEFICIARY_ENC)
            .from(MEMBER_PAYOUT_ACCOUNT)
            .where(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID.eq(account.organisationId))
            .and(MEMBER_PAYOUT_ACCOUNT.ID.eq(account.id))
            .fetchSingle()
            .value1()
            ?.let { cipher.open(account.organisationId, context(account.id), it) }

    override fun list(
        organisationId: UUID,
        memberId: UUID?,
        status: MemberPayoutAccountStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<MemberPayoutAccount> {
        var condition = MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID.eq(organisationId)
        memberId?.let { condition = condition.and(MEMBER_PAYOUT_ACCOUNT.MEMBER_ID.eq(it)) }
        status?.let { condition = condition.and(MEMBER_PAYOUT_ACCOUNT.STATUS.eq(it.name)) }
        return PaymentPage(
            items =
                dsl
                    .selectFrom(MEMBER_PAYOUT_ACCOUNT)
                    .where(condition)
                    .orderBy(
                        MEMBER_PAYOUT_ACCOUNT.PROPOSED_AT.desc(),
                        MEMBER_PAYOUT_ACCOUNT.ID.desc(),
                    ).limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toPayoutAccount() },
            totalItems = dsl.fetchCount(MEMBER_PAYOUT_ACCOUNT, condition).toLong(),
        )
    }

    override fun preferredChannel(
        organisationId: UUID,
        memberId: UUID,
    ): PayoutChannel? =
        dsl
            .select(MEMBER_PAYOUT_ACCOUNT.CHANNEL)
            .from(MEMBER_PAYOUT_ACCOUNT)
            .where(ofMember(organisationId, memberId))
            .and(MEMBER_PAYOUT_ACCOUNT.STATUS.eq(MemberPayoutAccountStatus.APPROVED.name))
            .and(MEMBER_PAYOUT_ACCOUNT.PREFERRED.isTrue)
            .fetchOne()
            ?.value1()
            ?.let(PayoutChannel::valueOf)

    override fun approve(
        account: MemberPayoutAccount,
        actorId: UUID,
    ): MemberPayoutAccount {
        val inUse =
            ofMember(account.organisationId, account.memberId)
                .and(MEMBER_PAYOUT_ACCOUNT.STATUS.eq(MemberPayoutAccountStatus.APPROVED.name))
        update(
            inUse.and(MEMBER_PAYOUT_ACCOUNT.CHANNEL.eq(account.channel.name)),
            actorId,
            ended(),
        )
        if (account.preferred) {
            update(
                inUse.and(MEMBER_PAYOUT_ACCOUNT.PREFERRED.isTrue),
                actorId,
                mapOf(MEMBER_PAYOUT_ACCOUNT.PREFERRED to false),
            )
        }
        val alone = account.proposedBy == actorId
        return write(
            account,
            actorId,
            decided(MemberPayoutAccountStatus.APPROVED, actorId, null) +
                (MEMBER_PAYOUT_ACCOUNT.SELF_APPROVED to alone),
        )
    }

    override fun close(
        account: MemberPayoutAccount,
        to: MemberPayoutAccountStatus,
        actorId: UUID,
        reason: String?,
    ): MemberPayoutAccount = write(account, actorId, decided(to, actorId, reason))

    override fun end(
        account: MemberPayoutAccount,
        actorId: UUID,
    ): MemberPayoutAccount = write(account, actorId, ended())

    override fun isWaiting(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean =
        dsl.fetchExists(
            MEMBER_PAYOUT_ACCOUNT,
            ofMember(organisationId, memberId)
                .and(MEMBER_PAYOUT_ACCOUNT.STATUS.eq(MemberPayoutAccountStatus.PENDING.name)),
        )

    private fun decided(
        to: MemberPayoutAccountStatus,
        actorId: UUID,
        reason: String?,
    ): Map<Field<*>, Any?> =
        mapOf(
            MEMBER_PAYOUT_ACCOUNT.STATUS to to.name,
            MEMBER_PAYOUT_ACCOUNT.DECIDED_BY to actorId,
            MEMBER_PAYOUT_ACCOUNT.DECIDED_AT to DSL.currentOffsetDateTime(),
            MEMBER_PAYOUT_ACCOUNT.DECISION_REASON to reason,
        )

    private fun ended(): Map<Field<*>, Any?> =
        mapOf(
            MEMBER_PAYOUT_ACCOUNT.STATUS to MemberPayoutAccountStatus.ENDED.name,
            MEMBER_PAYOUT_ACCOUNT.ENDED_AT to DSL.currentOffsetDateTime(),
        )

    /** Writes the locked [account] and reads it back. */
    private fun write(
        account: MemberPayoutAccount,
        actorId: UUID,
        changes: Map<Field<*>, Any?>,
    ): MemberPayoutAccount {
        val organisation = account.organisationId
        val rows =
            update(
                ofMember(organisation, account.memberId)
                    .and(MEMBER_PAYOUT_ACCOUNT.ID.eq(account.id))
                    .and(MEMBER_PAYOUT_ACCOUNT.ROW_VERSION.eq(account.rowVersion)),
                actorId,
                changes,
            )
        check(rows == 1) { "The locked payout account was not written." }
        return checkNotNull(find(organisation, account.memberId, account.id, forUpdate = false))
    }

    private fun update(
        condition: Condition,
        actorId: UUID,
        changes: Map<Field<*>, Any?>,
    ): Int =
        dsl
            .update(MEMBER_PAYOUT_ACCOUNT)
            .set(changes)
            .set(MEMBER_PAYOUT_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(MEMBER_PAYOUT_ACCOUNT.UPDATED_BY, actorId)
            .set(MEMBER_PAYOUT_ACCOUNT.ROW_VERSION, MEMBER_PAYOUT_ACCOUNT.ROW_VERSION.plus(1))
            .where(condition)
            .execute()

    private fun ofMember(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_PAYOUT_ACCOUNT.MEMBER_ID.eq(memberId))

    private fun context(id: UUID) = MemberPayoutAccountCiphertextSource.beneficiaryContext(id)

    private companion object {
        /** What a decision about one account may change on another. */
        val OPEN =
            listOf(MemberPayoutAccountStatus.PENDING, MemberPayoutAccountStatus.APPROVED)
                .map { it.name }
    }
}
