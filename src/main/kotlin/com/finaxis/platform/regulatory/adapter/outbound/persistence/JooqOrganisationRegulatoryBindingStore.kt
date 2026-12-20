package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.jooq.tables.records.OrganisationRegulatoryBindingRecord
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.regulatory.application.bindings.OrganisationRegulatoryBindingStore
import com.finaxis.platform.regulatory.application.bindings.RegulatoryBindingErrors
import com.finaxis.platform.regulatory.domain.OrganisationRegulatoryBinding
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The `organisation_regulatory_binding` adapter behind [OrganisationRegulatoryBindingStore]
 * (#512, ADR 0060 W2, Q5; `V65`).
 *
 * Each lifecycle update is conditional on the binding's id, organisation, status and row version
 * as the caller read them, so a row that moved since the read matches nothing and the method
 * returns `false`. The organisation, pack, requester and request time are never written after
 * insert, and no row is deleted.
 *
 * The two constraints a write can break under a concurrent request are translated, by their quoted
 * names in the driver's message, into [RegulatoryBindingErrors.pendingExists] and
 * [RegulatoryBindingErrors.datesOverlap]. Any other driver failure propagates unchanged, and the
 * transaction it aborted is the caller's to roll back.
 */
@Component
class JooqOrganisationRegulatoryBindingStore(
    private val dsl: DSLContext,
) : OrganisationRegulatoryBindingStore {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun insertPending(
        organisationId: UUID,
        packId: UUID,
        requestedBy: UUID,
        effectiveFrom: LocalDate?,
        at: Instant,
    ): OrganisationRegulatoryBinding {
        val now = at.atOffset(ZoneOffset.UTC)
        return translatingConstraints {
            dsl
                .insertInto(ORGANISATION_REGULATORY_BINDING)
                .set(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID, organisationId)
                .set(ORGANISATION_REGULATORY_BINDING.PACK_ID, packId)
                .set(ORGANISATION_REGULATORY_BINDING.EFFECTIVE_FROM, effectiveFrom)
                .set(
                    ORGANISATION_REGULATORY_BINDING.STATUS,
                    RegulatoryBindingStatus.PENDING_APPROVAL.name,
                ).set(ORGANISATION_REGULATORY_BINDING.REQUESTED_BY, requestedBy)
                .set(ORGANISATION_REGULATORY_BINDING.REQUESTED_AT, now)
                .set(ORGANISATION_REGULATORY_BINDING.CREATED_AT, now)
                .set(ORGANISATION_REGULATORY_BINDING.CREATED_BY, requestedBy)
                .set(ORGANISATION_REGULATORY_BINDING.UPDATED_AT, now)
                .set(ORGANISATION_REGULATORY_BINDING.UPDATED_BY, requestedBy)
                .returning()
                .fetchSingle()
                .let(::toBinding)
        }
    }

    override fun lockPending(organisationId: UUID): OrganisationRegulatoryBinding? {
        requireActiveTransaction("Locking a pending regulatory binding")
        return lockingSelect(
            ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID
                .eq(organisationId)
                .and(ORGANISATION_REGULATORY_BINDING.STATUS.eq(PENDING)),
        )
    }

    override fun lockById(
        organisationId: UUID,
        id: UUID,
    ): OrganisationRegulatoryBinding? {
        requireActiveTransaction("Locking a regulatory binding")
        return lockingSelect(
            ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID
                .eq(organisationId)
                .and(ORGANISATION_REGULATORY_BINDING.ID.eq(id)),
        )
    }

    override fun lockOpenActive(organisationId: UUID): OrganisationRegulatoryBinding? {
        requireActiveTransaction("Locking the open regulatory binding")
        return lockingSelect(
            ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID
                .eq(organisationId)
                .and(ORGANISATION_REGULATORY_BINDING.STATUS.eq(ACTIVE))
                .and(ORGANISATION_REGULATORY_BINDING.EFFECTIVE_TO.isNull()),
        )
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun activate(
        binding: OrganisationRegulatoryBinding,
        effectiveFrom: LocalDate,
        approvedBy: UUID,
        at: Instant,
    ): Boolean {
        val now = at.atOffset(ZoneOffset.UTC)
        return translatingConstraints {
            dsl
                .update(ORGANISATION_REGULATORY_BINDING)
                .set(ORGANISATION_REGULATORY_BINDING.STATUS, ACTIVE)
                .set(ORGANISATION_REGULATORY_BINDING.EFFECTIVE_FROM, effectiveFrom)
                .set(ORGANISATION_REGULATORY_BINDING.APPROVED_BY, approvedBy)
                .set(ORGANISATION_REGULATORY_BINDING.DECIDED_AT, now)
                .stamped(approvedBy, now, binding)
                .where(guard(binding, PENDING))
                .execute() == 1
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun end(
        binding: OrganisationRegulatoryBinding,
        effectiveTo: LocalDate,
        actorId: UUID,
        at: Instant,
    ): Boolean {
        val now = at.atOffset(ZoneOffset.UTC)
        return translatingConstraints {
            dsl
                .update(ORGANISATION_REGULATORY_BINDING)
                .set(ORGANISATION_REGULATORY_BINDING.STATUS, ENDED)
                .set(ORGANISATION_REGULATORY_BINDING.EFFECTIVE_TO, effectiveTo)
                .stamped(actorId, now, binding)
                .where(guard(binding, ACTIVE))
                .execute() == 1
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun reject(
        binding: OrganisationRegulatoryBinding,
        rejectedBy: UUID,
        reason: String,
        at: Instant,
    ): Boolean {
        val now = at.atOffset(ZoneOffset.UTC)
        return translatingConstraints {
            dsl
                .update(ORGANISATION_REGULATORY_BINDING)
                .set(ORGANISATION_REGULATORY_BINDING.STATUS, REJECTED)
                .set(ORGANISATION_REGULATORY_BINDING.APPROVED_BY, rejectedBy)
                .set(ORGANISATION_REGULATORY_BINDING.DECIDED_AT, now)
                .set(ORGANISATION_REGULATORY_BINDING.DECISION_REASON, reason)
                .stamped(rejectedBy, now, binding)
                .where(guard(binding, PENDING))
                .execute() == 1
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun withdraw(
        binding: OrganisationRegulatoryBinding,
        actorId: UUID,
        at: Instant,
    ): Boolean {
        val now = at.atOffset(ZoneOffset.UTC)
        return translatingConstraints {
            dsl
                .update(ORGANISATION_REGULATORY_BINDING)
                .set(ORGANISATION_REGULATORY_BINDING.STATUS, WITHDRAWN)
                .set(ORGANISATION_REGULATORY_BINDING.DECIDED_AT, now)
                .stamped(actorId, now, binding)
                .where(guard(binding, PENDING))
                .execute() == 1
        }
    }

    override fun findPending(organisationId: UUID): OrganisationRegulatoryBinding? =
        dsl
            .selectFrom(ORGANISATION_REGULATORY_BINDING)
            .where(
                ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID
                    .eq(organisationId)
                    .and(ORGANISATION_REGULATORY_BINDING.STATUS.eq(PENDING)),
            ).fetchOne()
            ?.let(::toBinding)

    override fun findById(
        organisationId: UUID,
        id: UUID,
    ): OrganisationRegulatoryBinding? =
        dsl
            .selectFrom(ORGANISATION_REGULATORY_BINDING)
            .where(
                ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID
                    .eq(organisationId)
                    .and(ORGANISATION_REGULATORY_BINDING.ID.eq(id)),
            ).fetchOne()
            ?.let(::toBinding)

    /** The one row [condition] selects, locked `FOR UPDATE`; the caller has a transaction. */
    private fun lockingSelect(condition: Condition): OrganisationRegulatoryBinding? =
        dsl
            .selectFrom(ORGANISATION_REGULATORY_BINDING)
            .where(condition)
            .forUpdate()
            .fetchOne()
            ?.let(::toBinding)

    /**
     * The conditional predicate of a lifecycle update: the row is still [binding] (id,
     * organisation, row version) and still in status [from].
     */
    private fun guard(
        binding: OrganisationRegulatoryBinding,
        from: String,
    ): Condition =
        ORGANISATION_REGULATORY_BINDING.ID
            .eq(binding.id)
            .and(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(binding.organisationId))
            .and(ORGANISATION_REGULATORY_BINDING.STATUS.eq(from))
            .and(ORGANISATION_REGULATORY_BINDING.ROW_VERSION.eq(binding.rowVersion))

    /** Adds the update stamps every lifecycle write sets: actor, time and the next row version. */
    private fun UpdateSetMoreStep<OrganisationRegulatoryBindingRecord>.stamped(
        actorId: UUID,
        now: OffsetDateTime,
        binding: OrganisationRegulatoryBinding,
    ): UpdateSetMoreStep<OrganisationRegulatoryBindingRecord> =
        this
            .set(ORGANISATION_REGULATORY_BINDING.UPDATED_AT, now)
            .set(ORGANISATION_REGULATORY_BINDING.UPDATED_BY, actorId)
            .set(ORGANISATION_REGULATORY_BINDING.ROW_VERSION, binding.rowVersion + 1)

    /**
     * Runs [write] and, when the driver reports that one of the two constraints a binding write can
     * break is violated, throws its refusal instead of the driver failure.
     */
    private fun <T> translatingConstraints(write: () -> T): T =
        try {
            write()
        } catch (failure: DataAccessException) {
            val refusal = refusalNamedBy(failure) ?: throw failure
            throw refusal
        }

    /**
     * The refusal for the constraint a driver failure names, matched by its quoted name (PostgreSQL
     * quotes every constraint it reports), or null when it names neither. The driver failure is the
     * refusal's cause.
     */
    private fun refusalNamedBy(failure: DataAccessException): ApplicationException? {
        val messages =
            generateSequence<Throwable>(failure) { it.cause }
                .filterIsInstance<SQLException>()
                .mapNotNull { it.message }
                .toList()

        fun names(constraint: String): Boolean = messages.any { it.contains("\"$constraint\"") }
        return when {
            names(PENDING_INDEX) -> RegulatoryBindingErrors.pendingExistsCausedBy(failure)
            names(IN_FORCE_CONSTRAINT) -> RegulatoryBindingErrors.datesOverlapCausedBy(failure)
            else -> null
        }
    }

    private fun toBinding(row: OrganisationRegulatoryBindingRecord) =
        OrganisationRegulatoryBinding(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            packId = checkNotNull(row.packId),
            effectiveFrom = row.effectiveFrom,
            effectiveTo = row.effectiveTo,
            status = RegulatoryBindingStatus.valueOf(checkNotNull(row.status)),
            requestedBy = checkNotNull(row.requestedBy),
            approvedBy = row.approvedBy,
            decidedAt = row.decidedAt?.toInstant(),
            rowVersion = checkNotNull(row.rowVersion),
        )

    private companion object {
        /** The status a pending request carries, as the table stores it. */
        val PENDING = RegulatoryBindingStatus.PENDING_APPROVAL.name

        /** The status of the binding in force, as the table stores it. */
        val ACTIVE = RegulatoryBindingStatus.ACTIVE.name

        /** The status of an ended binding, as the table stores it. */
        val ENDED = RegulatoryBindingStatus.ENDED.name

        /** The status of a rejected request, as the table stores it. */
        val REJECTED = RegulatoryBindingStatus.REJECTED.name

        /** The status of a withdrawn request, as the table stores it. */
        val WITHDRAWN = RegulatoryBindingStatus.WITHDRAWN.name

        /** The one-pending-request index (`uq_organisation_regulatory_binding_pending`). */
        const val PENDING_INDEX = "uq_organisation_regulatory_binding_pending"

        /** The in-force exclusion constraint (`ex_organisation_regulatory_binding_in_force`). */
        const val IN_FORCE_CONSTRAINT = "ex_organisation_regulatory_binding_in_force"
    }
}
