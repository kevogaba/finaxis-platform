package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountAct
import com.finaxis.platform.deposits.application.account.DepositAccountRequest
import com.finaxis.platform.deposits.application.account.DepositAccountRequestStore
import com.finaxis.platform.deposits.application.account.LegalOrder
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositRequestKind
import com.finaxis.platform.deposits.domain.DepositRequestStatus
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT_REQUEST
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `deposit_account_request` (`V127`), read with its account; tenant- and family-scoped. */
@Component
class JooqDepositAccountRequestStore(
    private val dsl: DSLContext,
) : DepositAccountRequestStore {
    override fun insert(
        account: DepositAccount,
        act: DepositAccountAct,
        requestedBy: UUID,
        reason: String,
    ): DepositAccountRequest? {
        val now = DSL.currentOffsetDateTime()
        val id =
            dsl
                .insertInto(DEPOSIT_ACCOUNT_REQUEST)
                .set(DEPOSIT_ACCOUNT_REQUEST.ORGANISATION_ID, account.organisationId)
                .set(DEPOSIT_ACCOUNT_REQUEST.DEPOSIT_ACCOUNT_ID, account.id)
                .set(DEPOSIT_ACCOUNT_REQUEST.KIND, act.kind.name)
                .set(DEPOSIT_ACCOUNT_REQUEST.HOLD_AMOUNT, act.order?.amount)
                .set(DEPOSIT_ACCOUNT_REQUEST.HOLD_REFERENCE, act.order?.reference)
                .set(DEPOSIT_ACCOUNT_REQUEST.DEPOSIT_HOLD_ID, act.holdId)
                .set(DEPOSIT_ACCOUNT_REQUEST.STATUS, DepositRequestStatus.PENDING.name)
                .set(DEPOSIT_ACCOUNT_REQUEST.REQUEST_REASON, reason)
                .set(DEPOSIT_ACCOUNT_REQUEST.REQUESTED_BY, requestedBy)
                .set(DEPOSIT_ACCOUNT_REQUEST.REQUESTED_AT, now)
                .set(DEPOSIT_ACCOUNT_REQUEST.CREATED_AT, now)
                .set(DEPOSIT_ACCOUNT_REQUEST.CREATED_BY, requestedBy)
                .set(DEPOSIT_ACCOUNT_REQUEST.UPDATED_AT, now)
                .set(DEPOSIT_ACCOUNT_REQUEST.UPDATED_BY, requestedBy)
                .onConflictDoNothing()
                .returning(DEPOSIT_ACCOUNT_REQUEST.ID)
                .fetchOne()
                ?.id ?: return null
        return find(FamilyScope(account.organisationId, account.family), id)
    }

    override fun find(
        scope: FamilyScope,
        id: UUID,
        forUpdate: Boolean,
    ): DepositAccountRequest? {
        val select = dsl.selectAccountRequests(scope.organisationId, matching(scope, id))
        return if (forUpdate) {
            select.forUpdate().of(DEPOSIT_ACCOUNT_REQUEST).fetchOne { it.toAccountRequest() }
        } else {
            select.fetchOne { it.toAccountRequest() }
        }
    }

    override fun decide(
        request: DepositAccountRequest,
        to: DepositRequestStatus,
        actorId: UUID,
        reason: String?,
        holdId: UUID?,
    ): Boolean {
        val self = to == DepositRequestStatus.APPROVED && request.requestedBy == actorId
        val now = DSL.currentOffsetDateTime()
        return dsl
            .update(DEPOSIT_ACCOUNT_REQUEST)
            .set(DEPOSIT_ACCOUNT_REQUEST.STATUS, to.name)
            .set(DEPOSIT_ACCOUNT_REQUEST.DECIDED_BY, actorId)
            .set(DEPOSIT_ACCOUNT_REQUEST.DECIDED_AT, now)
            .set(DEPOSIT_ACCOUNT_REQUEST.DECISION_REASON, reason)
            .set(DEPOSIT_ACCOUNT_REQUEST.SELF_APPROVED, self)
            .set(DEPOSIT_ACCOUNT_REQUEST.DEPOSIT_HOLD_ID, holdId ?: request.holdId)
            .set(DEPOSIT_ACCOUNT_REQUEST.UPDATED_AT, now)
            .set(DEPOSIT_ACCOUNT_REQUEST.UPDATED_BY, actorId)
            .set(DEPOSIT_ACCOUNT_REQUEST.ROW_VERSION, DEPOSIT_ACCOUNT_REQUEST.ROW_VERSION.plus(1))
            .where(DEPOSIT_ACCOUNT_REQUEST.ORGANISATION_ID.eq(request.organisationId))
            .and(DEPOSIT_ACCOUNT_REQUEST.ID.eq(request.id))
            .and(DEPOSIT_ACCOUNT_REQUEST.STATUS.eq(DepositRequestStatus.PENDING.name))
            .execute() == 1
    }

    override fun page(
        scope: FamilyScope,
        status: DepositRequestStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<DepositAccountRequest> {
        val matches =
            scope
                .ofFamily()
                .and(visibleDepositAccounts(visibleBranchIds))
                .and(
                    status?.let { DEPOSIT_ACCOUNT_REQUEST.STATUS.eq(it.name) }
                        ?: DSL.noCondition(),
                )
        val select = dsl.selectAccountRequests(scope.organisationId, matches)
        return DepositPage(
            totalItems = dsl.fetchCount(select).toLong(),
            items =
                select
                    .orderBy(
                        DEPOSIT_ACCOUNT_REQUEST.REQUESTED_AT.desc(),
                        DEPOSIT_ACCOUNT_REQUEST.ID.desc(),
                    ).limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toAccountRequest() },
        )
    }

    private fun matching(
        scope: FamilyScope,
        id: UUID,
    ): Condition = DEPOSIT_ACCOUNT_REQUEST.ID.eq(id).and(scope.ofFamily())
}

/** Requests with the account they concern, scoped to one tenant. */
internal fun DSLContext.selectAccountRequests(
    organisationId: UUID,
    condition: Condition,
): SelectConditionStep<out Record> =
    select(
        DEPOSIT_ACCOUNT_REQUEST.asterisk(),
        DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
        DEPOSIT_ACCOUNT.MEMBER_ID,
        DEPOSIT_ACCOUNT.BRANCH_ID,
        DEPOSIT_PRODUCT.CURRENCY_CODE,
    ).from(DEPOSIT_ACCOUNT_REQUEST)
        .join(DEPOSIT_ACCOUNT)
        .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT_REQUEST.ORGANISATION_ID))
        .and(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_ACCOUNT_REQUEST.DEPOSIT_ACCOUNT_ID))
        .join(DEPOSIT_PRODUCT)
        .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
        .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
        .where(DEPOSIT_ACCOUNT_REQUEST.ORGANISATION_ID.eq(organisationId))
        .and(condition)

/** The request a row of [selectAccountRequests] holds. */
internal fun Record.toAccountRequest() =
    DepositAccountRequest(
        id = checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.ID)),
        organisationId = checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.ORGANISATION_ID)),
        depositAccountId = checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.DEPOSIT_ACCOUNT_ID)),
        accountNumber = checkNotNull(get(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER)),
        memberId = checkNotNull(get(DEPOSIT_ACCOUNT.MEMBER_ID)),
        branchId = checkNotNull(get(DEPOSIT_ACCOUNT.BRANCH_ID)),
        currencyCode = checkNotNull(get(DEPOSIT_PRODUCT.CURRENCY_CODE)),
        act = toAccountAct(),
        holdId = get(DEPOSIT_ACCOUNT_REQUEST.DEPOSIT_HOLD_ID),
        status = DepositRequestStatus.valueOf(checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.STATUS))),
        requestReason = checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.REQUEST_REASON)),
        requestedBy = checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.REQUESTED_BY)),
        requestedAt = checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.REQUESTED_AT)).toInstant(),
        decidedBy = get(DEPOSIT_ACCOUNT_REQUEST.DECIDED_BY),
        decidedAt = get(DEPOSIT_ACCOUNT_REQUEST.DECIDED_AT)?.toInstant(),
        decisionReason = get(DEPOSIT_ACCOUNT_REQUEST.DECISION_REASON),
        selfApproved = checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.SELF_APPROVED)),
        rowVersion = checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.ROW_VERSION)),
    )

private fun Record.toAccountAct(): DepositAccountAct {
    val kind = DepositRequestKind.valueOf(checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.KIND)))
    return DepositAccountAct(
        kind = kind,
        order =
            get(DEPOSIT_ACCOUNT_REQUEST.HOLD_AMOUNT)?.let {
                LegalOrder(it, checkNotNull(get(DEPOSIT_ACCOUNT_REQUEST.HOLD_REFERENCE)))
            },
        holdId =
            get(DEPOSIT_ACCOUNT_REQUEST.DEPOSIT_HOLD_ID)
                ?.takeIf { kind == DepositRequestKind.RELEASE_HOLD },
    )
}
