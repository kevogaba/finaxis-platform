package com.finaxis.platform.member.adapter.outbound.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.jooq.tables.records.BylawPolicyVersionRecord
import com.finaxis.platform.jooq.tables.references.BYLAW_PARAMETER
import com.finaxis.platform.jooq.tables.references.BYLAW_POLICY_VERSION
import com.finaxis.platform.member.application.bylaw.BylawParameterKey
import com.finaxis.platform.member.application.bylaw.BylawPolicyFilter
import com.finaxis.platform.member.application.bylaw.BylawPolicyPage
import com.finaxis.platform.member.application.bylaw.BylawPolicyStore
import com.finaxis.platform.member.application.bylaw.BylawPolicyVersion
import com.finaxis.platform.member.application.bylaw.NewBylawPolicyVersion
import com.finaxis.platform.member.domain.BylawStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** `bylaw_policy_version` and `bylaw_parameter` (`V77`); every statement names the tenant. */
@Component
class JooqBylawPolicyStore(
    private val dsl: DSLContext,
    private val objectMapper: ObjectMapper,
) : BylawPolicyStore {
    override fun insert(version: NewBylawPolicyVersion): BylawPolicyVersion {
        val now = DSL.currentOffsetDateTime()
        val row =
            dsl
                .insertInto(BYLAW_POLICY_VERSION)
                .set(BYLAW_POLICY_VERSION.ORGANISATION_ID, version.organisationId)
                .set(BYLAW_POLICY_VERSION.VERSION_NUMBER, version.versionNumber)
                .set(BYLAW_POLICY_VERSION.STATUS, BylawStatus.PENDING.name)
                .set(BYLAW_POLICY_VERSION.EFFECTIVE_FROM, version.effectiveFrom)
                .set(BYLAW_POLICY_VERSION.PROPOSED_BY, version.proposedBy)
                .set(BYLAW_POLICY_VERSION.PROPOSED_AT, now)
                .set(BYLAW_POLICY_VERSION.CREATED_AT, now)
                .set(BYLAW_POLICY_VERSION.CREATED_BY, version.proposedBy)
                .set(BYLAW_POLICY_VERSION.UPDATED_AT, now)
                .set(BYLAW_POLICY_VERSION.UPDATED_BY, version.proposedBy)
                .returning()
                .fetchSingle()
        val versionId = checkNotNull(row.id)
        version.parameters.forEach { (key, value) ->
            dsl
                .insertInto(BYLAW_PARAMETER)
                .set(BYLAW_PARAMETER.ORGANISATION_ID, version.organisationId)
                .set(BYLAW_PARAMETER.POLICY_VERSION_ID, versionId)
                .set(BYLAW_PARAMETER.PARAMETER_KEY, key.key)
                .set(BYLAW_PARAMETER.VALUE, JSONB.valueOf(objectMapper.writeValueAsString(value)))
                .set(BYLAW_PARAMETER.CREATED_AT, now)
                .set(BYLAW_PARAMETER.CREATED_BY, version.proposedBy)
                .execute()
        }
        return toVersion(row, version.parameters)
    }

    override fun nextVersionNumber(organisationId: UUID): Int =
        checkNotNull(
            dsl
                .select(DSL.coalesce(DSL.max(BYLAW_POLICY_VERSION.VERSION_NUMBER), 0).plus(1))
                .from(BYLAW_POLICY_VERSION)
                .where(BYLAW_POLICY_VERSION.ORGANISATION_ID.eq(organisationId))
                .fetchSingle()
                .value1(),
        )

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): BylawPolicyVersion? = fetchOne(organisationId, BYLAW_POLICY_VERSION.ID.eq(id), forUpdate)

    override fun latestApproved(
        organisationId: UUID,
        forUpdate: Boolean,
    ): BylawPolicyVersion? =
        fetchOne(
            organisationId,
            BYLAW_POLICY_VERSION.STATUS.eq(BylawStatus.APPROVED.name),
            forUpdate,
        )

    override fun inForce(
        organisationId: UUID,
        date: LocalDate,
    ): BylawPolicyVersion? =
        fetchOne(
            organisationId,
            BYLAW_POLICY_VERSION.STATUS
                .`in`(BylawStatus.APPROVED.name, BylawStatus.SUPERSEDED.name)
                .and(BYLAW_POLICY_VERSION.EFFECTIVE_FROM.le(date))
                .and(
                    BYLAW_POLICY_VERSION.EFFECTIVE_TO.isNull
                        .or(BYLAW_POLICY_VERSION.EFFECTIVE_TO.ge(date)),
                ),
            false,
        )

    override fun appliedUntil(
        organisationId: UUID,
        until: LocalDate,
    ): List<BylawPolicyVersion> {
        val rows =
            dsl
                .selectFrom(BYLAW_POLICY_VERSION)
                .where(BYLAW_POLICY_VERSION.ORGANISATION_ID.eq(organisationId))
                .and(
                    BYLAW_POLICY_VERSION.STATUS
                        .`in`(BylawStatus.APPROVED.name, BylawStatus.SUPERSEDED.name),
                ).and(BYLAW_POLICY_VERSION.EFFECTIVE_FROM.le(until))
                .orderBy(BYLAW_POLICY_VERSION.EFFECTIVE_FROM)
                .fetch()
        val parameters = parametersOf(organisationId, rows.mapNotNull { it.id })
        return rows.map { toVersion(it, parameters[it.id].orEmpty()) }
    }

    override fun decide(
        organisationId: UUID,
        id: UUID,
        to: BylawStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean =
        dsl
            .update(BYLAW_POLICY_VERSION)
            .set(BYLAW_POLICY_VERSION.STATUS, to.name)
            .set(BYLAW_POLICY_VERSION.DECIDED_BY, actorId)
            .set(BYLAW_POLICY_VERSION.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(BYLAW_POLICY_VERSION.DECISION_REASON, reason)
            .set(BYLAW_POLICY_VERSION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(BYLAW_POLICY_VERSION.UPDATED_BY, actorId)
            .set(BYLAW_POLICY_VERSION.ROW_VERSION, BYLAW_POLICY_VERSION.ROW_VERSION.plus(1))
            .where(BYLAW_POLICY_VERSION.ORGANISATION_ID.eq(organisationId))
            .and(BYLAW_POLICY_VERSION.ID.eq(id))
            .and(BYLAW_POLICY_VERSION.STATUS.eq(BylawStatus.PENDING.name))
            .execute() == 1

    override fun supersede(
        organisationId: UUID,
        id: UUID,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(BYLAW_POLICY_VERSION)
            .set(BYLAW_POLICY_VERSION.STATUS, BylawStatus.SUPERSEDED.name)
            .set(BYLAW_POLICY_VERSION.EFFECTIVE_TO, effectiveTo)
            .set(BYLAW_POLICY_VERSION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(BYLAW_POLICY_VERSION.UPDATED_BY, actorId)
            .set(BYLAW_POLICY_VERSION.ROW_VERSION, BYLAW_POLICY_VERSION.ROW_VERSION.plus(1))
            .where(BYLAW_POLICY_VERSION.ORGANISATION_ID.eq(organisationId))
            .and(BYLAW_POLICY_VERSION.ID.eq(id))
            .and(BYLAW_POLICY_VERSION.STATUS.eq(BylawStatus.APPROVED.name))
            .execute() == 1

    override fun search(
        organisationId: UUID,
        filter: BylawPolicyFilter,
    ): BylawPolicyPage {
        val condition =
            BYLAW_POLICY_VERSION.ORGANISATION_ID
                .eq(organisationId)
                .and(
                    filter.status?.let { BYLAW_POLICY_VERSION.STATUS.eq(it.name) }
                        ?: DSL.noCondition(),
                )
        val rows =
            dsl
                .selectFrom(BYLAW_POLICY_VERSION)
                .where(condition)
                .orderBy(BYLAW_POLICY_VERSION.VERSION_NUMBER.desc())
                .limit(filter.size)
                .offset(filter.page.toLong() * filter.size)
                .fetch()
        val parameters = parametersOf(organisationId, rows.mapNotNull { it.id })
        return BylawPolicyPage(
            items = rows.map { toVersion(it, parameters[it.id].orEmpty()) },
            totalItems = dsl.fetchCount(BYLAW_POLICY_VERSION, condition).toLong(),
        )
    }

    private fun fetchOne(
        organisationId: UUID,
        condition: Condition,
        forUpdate: Boolean,
    ): BylawPolicyVersion? {
        val select =
            dsl
                .selectFrom(BYLAW_POLICY_VERSION)
                .where(BYLAW_POLICY_VERSION.ORGANISATION_ID.eq(organisationId))
                .and(condition)
        val row =
            (if (forUpdate) select.forUpdate().fetchOne() else select.fetchOne())
                ?: return null
        val versionId = checkNotNull(row.id)
        return toVersion(row, parametersOf(organisationId, listOf(versionId))[versionId].orEmpty())
    }

    private fun parametersOf(
        organisationId: UUID,
        versionIds: List<UUID>,
    ): Map<UUID, Map<BylawParameterKey, Any>> =
        dsl
            .selectFrom(BYLAW_PARAMETER)
            .where(BYLAW_PARAMETER.ORGANISATION_ID.eq(organisationId))
            .and(BYLAW_PARAMETER.POLICY_VERSION_ID.`in`(versionIds))
            .fetch()
            .groupBy { checkNotNull(it.policyVersionId) }
            .mapValues { (_, rows) ->
                val values =
                    rows.associate { row ->
                        BylawParameterKey.entries.first { it.key == row.parameterKey } to
                            objectMapper.readValue(
                                checkNotNull(row.value).data(),
                                Any::class.java,
                            )
                    }
                BylawParameterKey.entries.filter(values::containsKey).associateWith {
                    values.getValue(it)
                }
            }

    private fun toVersion(
        row: BylawPolicyVersionRecord,
        parameters: Map<BylawParameterKey, Any>,
    ) = BylawPolicyVersion(
        id = checkNotNull(row.id),
        organisationId = checkNotNull(row.organisationId),
        versionNumber = checkNotNull(row.versionNumber),
        status = BylawStatus.valueOf(checkNotNull(row.status)),
        effectiveFrom = checkNotNull(row.effectiveFrom),
        effectiveTo = row.effectiveTo,
        proposedBy = checkNotNull(row.proposedBy),
        proposedAt = checkNotNull(row.proposedAt).toInstant(),
        decidedBy = row.decidedBy,
        decidedAt = row.decidedAt?.toInstant(),
        decisionReason = row.decisionReason,
        rowVersion = checkNotNull(row.rowVersion),
        parameters = parameters,
    )
}
