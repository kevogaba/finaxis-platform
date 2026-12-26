package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.finaxis.platform.common.persistence.ActorRefLookup
import com.finaxis.platform.common.web.api.boundedPageOffset
import com.finaxis.platform.jooq.tables.records.MakerCheckerSwitchRequestRecord
import com.finaxis.platform.jooq.tables.references.MAKER_CHECKER_SWITCH_REQUEST
import com.finaxis.platform.lifecycle.application.makerchecker.MakerCheckerSwitchRequest
import com.finaxis.platform.lifecycle.application.makerchecker.MakerCheckerSwitchRequestStore
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchRequestStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** The `maker_checker_switch_request` adapter (`V92`, ADR 0066). */
@Component
class JooqMakerCheckerSwitchRequestStore(
    private val dsl: DSLContext,
) : MakerCheckerSwitchRequestStore {
    private val actors = ActorRefLookup(dsl)

    override fun insert(
        organisationId: UUID,
        settingKey: String,
        reason: String,
        requestedBy: UUID,
    ): MakerCheckerSwitchRequest =
        dsl
            .insertInto(MAKER_CHECKER_SWITCH_REQUEST)
            .set(MAKER_CHECKER_SWITCH_REQUEST.ORGANISATION_ID, organisationId)
            .set(MAKER_CHECKER_SWITCH_REQUEST.SETTING_KEY, settingKey)
            .set(
                MAKER_CHECKER_SWITCH_REQUEST.STATUS,
                MakerCheckerSwitchRequestStatus.PENDING.name,
            ).set(MAKER_CHECKER_SWITCH_REQUEST.REQUEST_REASON, reason)
            .set(MAKER_CHECKER_SWITCH_REQUEST.REQUESTED_BY, requestedBy)
            .set(MAKER_CHECKER_SWITCH_REQUEST.REQUESTED_AT, DSL.currentOffsetDateTime())
            .set(MAKER_CHECKER_SWITCH_REQUEST.CREATED_AT, DSL.currentOffsetDateTime())
            .set(MAKER_CHECKER_SWITCH_REQUEST.CREATED_BY, requestedBy)
            .set(MAKER_CHECKER_SWITCH_REQUEST.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(MAKER_CHECKER_SWITCH_REQUEST.UPDATED_BY, requestedBy)
            .returning()
            .fetchSingle()
            .let(::toRequest)

    override fun lockById(
        organisationId: UUID,
        id: UUID,
    ): MakerCheckerSwitchRequest? =
        dsl
            .selectFrom(MAKER_CHECKER_SWITCH_REQUEST)
            .where(one(organisationId, id))
            .forUpdate()
            .fetchOne()
            ?.let(::toRequest)

    override fun findById(
        organisationId: UUID,
        id: UUID,
    ): MakerCheckerSwitchRequest? =
        dsl
            .selectFrom(MAKER_CHECKER_SWITCH_REQUEST)
            .where(one(organisationId, id))
            .fetchOne()
            ?.let { named(organisationId, listOf(toRequest(it))).single() }

    override fun decide(
        request: MakerCheckerSwitchRequest,
        status: MakerCheckerSwitchRequestStatus,
        decidedBy: UUID,
        reason: String?,
    ): MakerCheckerSwitchRequest =
        dsl
            .update(MAKER_CHECKER_SWITCH_REQUEST)
            .set(MAKER_CHECKER_SWITCH_REQUEST.STATUS, status.name)
            .set(MAKER_CHECKER_SWITCH_REQUEST.DECIDED_BY, decidedBy)
            .set(MAKER_CHECKER_SWITCH_REQUEST.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(MAKER_CHECKER_SWITCH_REQUEST.DECISION_REASON, reason)
            .set(MAKER_CHECKER_SWITCH_REQUEST.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(MAKER_CHECKER_SWITCH_REQUEST.UPDATED_BY, decidedBy)
            .set(
                MAKER_CHECKER_SWITCH_REQUEST.ROW_VERSION,
                MAKER_CHECKER_SWITCH_REQUEST.ROW_VERSION.plus(1),
            ).where(one(request.organisationId, request.id))
            .and(
                MAKER_CHECKER_SWITCH_REQUEST.STATUS.eq(
                    MakerCheckerSwitchRequestStatus.PENDING.name,
                ),
            ).returning()
            .fetchSingle()
            .let(::toRequest)

    override fun search(
        organisationId: UUID,
        status: MakerCheckerSwitchRequestStatus?,
        page: Int,
        size: Int,
    ): List<MakerCheckerSwitchRequest> {
        val offset = boundedPageOffset(page, size, count(organisationId, status))
        return if (offset == null) {
            emptyList()
        } else {
            dsl
                .selectFrom(MAKER_CHECKER_SWITCH_REQUEST)
                .where(matching(organisationId, status))
                .orderBy(
                    MAKER_CHECKER_SWITCH_REQUEST.REQUESTED_AT.desc(),
                    MAKER_CHECKER_SWITCH_REQUEST.ID.desc(),
                ).limit(size)
                .offset(offset)
                .fetch()
                .map(::toRequest)
                .let { named(organisationId, it) }
        }
    }

    override fun count(
        organisationId: UUID,
        status: MakerCheckerSwitchRequestStatus?,
    ): Long =
        dsl
            .selectCount()
            .from(MAKER_CHECKER_SWITCH_REQUEST)
            .where(matching(organisationId, status))
            .fetchSingle()
            .value1()
            .toLong()

    /** [requests] with the names of who asked and who decided, read in one statement. */
    private fun named(
        organisationId: UUID,
        requests: List<MakerCheckerSwitchRequest>,
    ): List<MakerCheckerSwitchRequest> {
        val ids = requests.flatMap { listOf(it.requestedBy, it.decidedBy) }
        val found = actors.find(organisationId, ids).filterValues { it.member }
        return requests.map {
            val own = listOfNotNull(it.requestedBy, it.decidedBy).distinct()
            it.copy(people = own.mapNotNull(found::get))
        }
    }

    private fun one(
        organisationId: UUID,
        id: UUID,
    ): Condition =
        MAKER_CHECKER_SWITCH_REQUEST.ORGANISATION_ID
            .eq(organisationId)
            .and(MAKER_CHECKER_SWITCH_REQUEST.ID.eq(id))

    private fun matching(
        organisationId: UUID,
        status: MakerCheckerSwitchRequestStatus?,
    ): Condition {
        val own = MAKER_CHECKER_SWITCH_REQUEST.ORGANISATION_ID.eq(organisationId)
        return if (status == null) {
            own
        } else {
            own.and(MAKER_CHECKER_SWITCH_REQUEST.STATUS.eq(status.name))
        }
    }

    private fun toRequest(row: MakerCheckerSwitchRequestRecord) =
        MakerCheckerSwitchRequest(
            id = requireNotNull(row.id),
            organisationId = requireNotNull(row.organisationId),
            settingKey = requireNotNull(row.settingKey),
            status = MakerCheckerSwitchRequestStatus.valueOf(requireNotNull(row.status)),
            requestReason = requireNotNull(row.requestReason),
            requestedBy = requireNotNull(row.requestedBy),
            requestedAt = requireNotNull(row.requestedAt),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt,
            decisionReason = row.decisionReason,
        )
}
