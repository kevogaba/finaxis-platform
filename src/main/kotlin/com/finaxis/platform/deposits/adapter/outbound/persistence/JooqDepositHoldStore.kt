package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositHold
import com.finaxis.platform.deposits.application.account.DepositHoldStore
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.domain.DepositHoldKind
import com.finaxis.platform.deposits.domain.DepositHoldStatus
import com.finaxis.platform.jooq.tables.records.DepositHoldRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** `deposit_hold` (`V128`); tenant-scoped throughout. */
@Component
class JooqDepositHoldStore(
    private val dsl: DSLContext,
) : DepositHoldStore {
    override fun ownerOf(
        organisationId: UUID,
        accountId: UUID,
    ): UUID? =
        dsl
            .select(DEPOSIT_ACCOUNT.MEMBER_ID)
            .from(DEPOSIT_ACCOUNT)
            .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_ACCOUNT.ID.eq(accountId))
            .fetchOne()
            ?.value1()

    override fun lockAccount(
        organisationId: UUID,
        accountId: UUID,
    ): DepositAccount? = dsl.lockDepositAccount(organisationId, DEPOSIT_ACCOUNT.ID.eq(accountId))

    override fun place(
        account: DepositAccount,
        kind: DepositHoldKind,
        obligationReference: String,
        amount: BigDecimal,
        actorId: UUID,
    ): DepositHold? {
        val now = DSL.currentOffsetDateTime()
        val placed =
            dsl
                .insertInto(DEPOSIT_HOLD)
                .set(DEPOSIT_HOLD.ORGANISATION_ID, account.organisationId)
                .set(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID, account.id)
                .set(DEPOSIT_HOLD.HOLD_KIND, kind.name)
                .set(DEPOSIT_HOLD.AMOUNT, amount)
                .set(DEPOSIT_HOLD.OBLIGATION_REFERENCE, obligationReference)
                .set(DEPOSIT_HOLD.STATUS, DepositHoldStatus.ACTIVE.name)
                .set(DEPOSIT_HOLD.CREATED_AT, now)
                .set(DEPOSIT_HOLD.CREATED_BY, actorId)
                .set(DEPOSIT_HOLD.UPDATED_AT, now)
                .set(DEPOSIT_HOLD.UPDATED_BY, actorId)
                .onConflictDoNothing()
                .returning()
                .fetchOne()
                ?.toDepositHold() ?: return null
        markChanged(account, actorId)
        return placed
    }

    override fun activePledge(
        organisationId: UUID,
        kind: DepositHoldKind,
        obligationReference: String,
    ): DepositHold? {
        require(kind != DepositHoldKind.LEGAL) { "A legal order is no pledge." }
        return dsl
            .selectFrom(DEPOSIT_HOLD)
            .where(DEPOSIT_HOLD.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_HOLD.HOLD_KIND.eq(kind.name))
            .and(DEPOSIT_HOLD.OBLIGATION_REFERENCE.eq(obligationReference))
            .and(active())
            .fetchOne { it.toDepositHold() }
    }

    override fun pledgesOf(
        organisationId: UUID,
        memberId: UUID,
    ): List<DepositHold> =
        dsl
            .selectFrom(DEPOSIT_HOLD)
            .where(DEPOSIT_HOLD.ORGANISATION_ID.eq(organisationId))
            .and(active())
            .and(DEPOSIT_HOLD.HOLD_KIND.ne(DepositHoldKind.LEGAL.name))
            .and(
                DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID.`in`(
                    dsl
                        .select(DEPOSIT_ACCOUNT.ID)
                        .from(DEPOSIT_ACCOUNT)
                        .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                        .and(DEPOSIT_ACCOUNT.MEMBER_ID.eq(memberId)),
                ),
            ).orderBy(DEPOSIT_HOLD.ID)
            .fetch { it.toDepositHold() }

    override fun find(
        account: DepositAccount,
        holdId: UUID,
    ): DepositHold? =
        dsl
            .selectFrom(DEPOSIT_HOLD)
            .where(ofAccount(account))
            .and(DEPOSIT_HOLD.ID.eq(holdId))
            .fetchOne { it.toDepositHold() }

    override fun lower(
        account: DepositAccount,
        hold: DepositHold,
        remaining: BigDecimal,
        actorId: UUID,
    ) = change(account, hold, actorId, mapOf(DEPOSIT_HOLD.AMOUNT to remaining))

    override fun end(
        account: DepositAccount,
        hold: DepositHold,
        status: DepositHoldStatus,
        actorId: UUID,
    ) = change(
        account,
        hold,
        actorId,
        mapOf(
            DEPOSIT_HOLD.STATUS to status.name,
            DEPOSIT_HOLD.ENDED_AT to DSL.currentOffsetDateTime(),
            DEPOSIT_HOLD.ENDED_BY to actorId,
        ),
    )

    override fun page(
        account: DepositAccount,
        page: Int,
        size: Int,
    ): DepositPage<DepositHold> {
        val matches = ofAccount(account)
        return DepositPage(
            totalItems = dsl.fetchCount(DEPOSIT_HOLD, matches).toLong(),
            items =
                dsl
                    .selectFrom(DEPOSIT_HOLD)
                    .where(matches)
                    .orderBy(DSL.field(active()).desc(), DEPOSIT_HOLD.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toDepositHold() },
        )
    }

    private fun change(
        account: DepositAccount,
        hold: DepositHold,
        actorId: UUID,
        values: Map<out Field<*>, Any>,
    ) {
        val changed =
            dsl
                .update(DEPOSIT_HOLD)
                .set(values)
                .set(DEPOSIT_HOLD.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(DEPOSIT_HOLD.UPDATED_BY, actorId)
                .set(DEPOSIT_HOLD.ROW_VERSION, DEPOSIT_HOLD.ROW_VERSION.plus(1))
                .where(ofAccount(account))
                .and(DEPOSIT_HOLD.ID.eq(hold.id))
                .and(active())
                .execute()
        check(changed == 1) { "The hold of the locked account is not active." }
        markChanged(account, actorId)
    }

    /**
     * Moves the account's version with its holds. A `SERIALIZABLE` payment that began before this
     * commit would else lock the account and read the holds of its older snapshot.
     */
    private fun markChanged(
        account: DepositAccount,
        actorId: UUID,
    ) {
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_ACCOUNT.UPDATED_BY, actorId)
            .set(DEPOSIT_ACCOUNT.ROW_VERSION, DEPOSIT_ACCOUNT.ROW_VERSION.plus(1))
            .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(account.organisationId))
            .and(DEPOSIT_ACCOUNT.ID.eq(account.id))
            .execute()
    }

    private fun ofAccount(account: DepositAccount): Condition =
        DEPOSIT_HOLD.ORGANISATION_ID
            .eq(account.organisationId)
            .and(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID.eq(account.id))

    private fun active(): Condition = DEPOSIT_HOLD.STATUS.eq(DepositHoldStatus.ACTIVE.name)
}

/** The hold a row holds. */
internal fun DepositHoldRecord.toDepositHold() =
    DepositHold(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        depositAccountId = checkNotNull(depositAccountId),
        kind = DepositHoldKind.valueOf(checkNotNull(holdKind)),
        amount = checkNotNull(amount),
        obligationReference = checkNotNull(obligationReference),
        status = DepositHoldStatus.valueOf(checkNotNull(status)),
        createdAt = checkNotNull(createdAt).toInstant(),
        createdBy = createdBy,
        endedAt = endedAt?.toInstant(),
        endedBy = endedBy,
    )
