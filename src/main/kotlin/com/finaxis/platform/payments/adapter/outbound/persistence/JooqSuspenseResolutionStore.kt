package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.jooq.tables.references.SUSPENSE_RESOLUTION
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.suspense.SuspenseClaim
import com.finaxis.platform.payments.application.suspense.SuspenseItem
import com.finaxis.platform.payments.application.suspense.SuspenseResolution
import com.finaxis.platform.payments.application.suspense.SuspenseResolutionStore
import com.finaxis.platform.payments.domain.SuspenseResolutionStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `suspense_resolution` (`V119`); tenant-scoped throughout. */
@Component
class JooqSuspenseResolutionStore(
    private val dsl: DSLContext,
) : SuspenseResolutionStore {
    override fun insert(
        item: SuspenseItem,
        claim: SuspenseClaim,
        actorId: UUID,
    ): SuspenseResolution {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(SUSPENSE_RESOLUTION)
            .set(SUSPENSE_RESOLUTION.ORGANISATION_ID, item.organisationId)
            .set(SUSPENSE_RESOLUTION.SUSPENSE_ITEM_ID, item.id)
            .set(SUSPENSE_RESOLUTION.KIND, claim.kind.name)
            .set(SUSPENSE_RESOLUTION.MEMBER_ID, claim.memberId)
            .set(SUSPENSE_RESOLUTION.EMPLOYER_ID, claim.employerId)
            .set(SUSPENSE_RESOLUTION.SPLIT, claim.split?.toJson())
            .set(SUSPENSE_RESOLUTION.REFUND_REFERENCE, claim.refundReference)
            .set(SUSPENSE_RESOLUTION.REQUEST_REASON, claim.reason)
            .set(SUSPENSE_RESOLUTION.STATUS, SuspenseResolutionStatus.PENDING.name)
            .set(SUSPENSE_RESOLUTION.PROPOSED_BY, actorId)
            .set(SUSPENSE_RESOLUTION.PROPOSED_AT, now)
            .set(SUSPENSE_RESOLUTION.CREATED_AT, now)
            .set(SUSPENSE_RESOLUTION.CREATED_BY, actorId)
            .set(SUSPENSE_RESOLUTION.UPDATED_AT, now)
            .set(SUSPENSE_RESOLUTION.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toResolution()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): SuspenseResolution? {
        val query =
            dsl
                .selectFrom(SUSPENSE_RESOLUTION)
                .where(SUSPENSE_RESOLUTION.ORGANISATION_ID.eq(organisationId))
                .and(SUSPENSE_RESOLUTION.ID.eq(id))
        val row = if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne()
        return row?.toResolution()
    }

    override fun of(item: SuspenseItem): List<SuspenseResolution> =
        dsl
            .selectFrom(SUSPENSE_RESOLUTION)
            .where(SUSPENSE_RESOLUTION.ORGANISATION_ID.eq(item.organisationId))
            .and(SUSPENSE_RESOLUTION.SUSPENSE_ITEM_ID.eq(item.id))
            .orderBy(SUSPENSE_RESOLUTION.PROPOSED_AT.desc(), SUSPENSE_RESOLUTION.ID.desc())
            .fetch { it.toResolution() }

    override fun list(
        organisationId: UUID,
        status: SuspenseResolutionStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<SuspenseResolution> {
        val condition =
            listOfNotNull(
                SUSPENSE_RESOLUTION.ORGANISATION_ID.eq(organisationId),
                status?.let { SUSPENSE_RESOLUTION.STATUS.eq(it.name) },
                visibleBranchIds?.let(::inBranches),
            ).reduce(Condition::and)
        return PaymentPage(
            items =
                dsl
                    .selectFrom(SUSPENSE_RESOLUTION)
                    .where(condition)
                    .orderBy(
                        SUSPENSE_RESOLUTION.PROPOSED_AT.desc(),
                        SUSPENSE_RESOLUTION.ID.desc(),
                    ).limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toResolution() },
            totalItems = dsl.fetchCount(SUSPENSE_RESOLUTION, condition).toLong(),
        )
    }

    override fun decide(
        resolution: SuspenseResolution,
        to: SuspenseResolutionStatus,
        reason: String?,
        actorId: UUID,
    ): SuspenseResolution {
        val self =
            to == SuspenseResolutionStatus.APPROVED && actorId == resolution.requestedBy
        val row =
            dsl
                .update(SUSPENSE_RESOLUTION)
                .set(SUSPENSE_RESOLUTION.STATUS, to.name)
                .set(SUSPENSE_RESOLUTION.DECIDED_BY, actorId)
                .set(SUSPENSE_RESOLUTION.DECIDED_AT, DSL.currentOffsetDateTime())
                .set(SUSPENSE_RESOLUTION.DECISION_REASON, reason)
                .set(SUSPENSE_RESOLUTION.SELF_APPROVED, self)
                .set(SUSPENSE_RESOLUTION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(SUSPENSE_RESOLUTION.UPDATED_BY, actorId)
                .set(SUSPENSE_RESOLUTION.ROW_VERSION, SUSPENSE_RESOLUTION.ROW_VERSION.plus(1))
                .where(SUSPENSE_RESOLUTION.ORGANISATION_ID.eq(resolution.organisationId))
                .and(SUSPENSE_RESOLUTION.ID.eq(resolution.id))
                .and(SUSPENSE_RESOLUTION.STATUS.eq(SuspenseResolutionStatus.PENDING.name))
                .returning()
                .fetchOne()
        return checkNotNull(row) { "The locked resolution was not written." }.toResolution()
    }

    override fun isWaitingFor(item: SuspenseItem): Boolean =
        waits(item.organisationId, SUSPENSE_RESOLUTION.SUSPENSE_ITEM_ID.eq(item.id))

    override fun isWaitingFor(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean = waits(organisationId, SUSPENSE_RESOLUTION.MEMBER_ID.eq(memberId))

    private fun waits(
        organisationId: UUID,
        condition: Condition,
    ): Boolean =
        dsl.fetchExists(
            SUSPENSE_RESOLUTION,
            SUSPENSE_RESOLUTION.ORGANISATION_ID
                .eq(organisationId)
                .and(SUSPENSE_RESOLUTION.STATUS.eq(SuspenseResolutionStatus.PENDING.name))
                .and(condition),
        )

    private fun inBranches(branches: Set<UUID>): Condition =
        DSL.exists(
            DSL
                .selectOne()
                .from(SUSPENSE_ITEM)
                .where(SUSPENSE_ITEM.ORGANISATION_ID.eq(SUSPENSE_RESOLUTION.ORGANISATION_ID))
                .and(SUSPENSE_ITEM.ID.eq(SUSPENSE_RESOLUTION.SUSPENSE_ITEM_ID))
                .and(SUSPENSE_ITEM.BRANCH_ID.`in`(branches)),
        )
}
