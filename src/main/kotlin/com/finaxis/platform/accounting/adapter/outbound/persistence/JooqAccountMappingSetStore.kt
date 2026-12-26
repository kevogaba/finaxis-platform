package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.mapping.AccountMappingSetMove
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetStore
import com.finaxis.platform.accounting.application.mapping.NewAccountMappingSet
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingSet
import com.finaxis.platform.accounting.domain.AccountMappingSetStatus
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.jooq.tables.records.GlAccountMappingSetRecord
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `gl_account_mapping_set` adapter behind [AccountMappingSetStore] (`V69`, #518).
 *
 * As [JooqBalanceWatchThresholdStore]: the tenant predicate on every statement, and a status
 * change or an edit conditional on the status and the row version, writing only the columns the
 * application role may update. The mapping rows are deleted and re-inserted on an amendment, which
 * the `DELETE` grant on `gl_account_mapping` allows and the set's `DRAFT` check makes safe.
 */
@Component
@Suppress("TooManyFunctions")
class JooqAccountMappingSetStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : AccountMappingSetStore {
    override fun insert(new: NewAccountMappingSet): AccountMappingSet {
        requireActiveTransaction("Recording an account mapping set")
        val now = OffsetDateTime.now(clock)
        return dsl
            .insertInto(GL_ACCOUNT_MAPPING_SET)
            .set(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID, new.organisationId)
            .set(GL_ACCOUNT_MAPPING_SET.CODE, new.code)
            .set(GL_ACCOUNT_MAPPING_SET.NAME, new.name)
            .set(GL_ACCOUNT_MAPPING_SET.DESCRIPTION, new.description)
            .set(GL_ACCOUNT_MAPPING_SET.STATUS, AccountMappingSetStatus.DRAFT.name)
            .set(GL_ACCOUNT_MAPPING_SET.CREATED_AT, now)
            .set(GL_ACCOUNT_MAPPING_SET.CREATED_BY, new.actorId)
            .set(GL_ACCOUNT_MAPPING_SET.UPDATED_AT, now)
            .set(GL_ACCOUNT_MAPPING_SET.UPDATED_BY, new.actorId)
            .returning()
            .fetchSingle()
            .let(::toSet)
    }

    override fun findById(
        organisationId: UUID,
        setId: UUID,
    ): AccountMappingSet? =
        dsl
            .selectFrom(GL_ACCOUNT_MAPPING_SET)
            .where(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT_MAPPING_SET.ID.eq(setId))
            .fetchOne()
            ?.let(::toSet)

    override fun lockForChange(
        organisationId: UUID,
        setId: UUID,
    ): AccountMappingSet? {
        requireActiveTransaction("Locking an account mapping set for a change")
        return dsl
            .selectFrom(GL_ACCOUNT_MAPPING_SET)
            .where(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT_MAPPING_SET.ID.eq(setId))
            .forUpdate()
            .fetchOne()
            ?.let(::toSet)
    }

    override fun updateDraft(
        set: AccountMappingSet,
        name: String,
        description: String?,
        actorId: UUID,
    ): AccountMappingSet? {
        requireActiveTransaction("Amending an account mapping set")
        val now = OffsetDateTime.now(clock)
        return dsl
            .update(GL_ACCOUNT_MAPPING_SET)
            .set(GL_ACCOUNT_MAPPING_SET.NAME, name)
            .set(GL_ACCOUNT_MAPPING_SET.DESCRIPTION, description)
            .set(GL_ACCOUNT_MAPPING_SET.UPDATED_AT, now)
            .set(GL_ACCOUNT_MAPPING_SET.UPDATED_BY, actorId)
            .set(GL_ACCOUNT_MAPPING_SET.ROW_VERSION, set.rowVersion + 1)
            .where(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(set.organisationId))
            .and(GL_ACCOUNT_MAPPING_SET.ID.eq(set.id))
            .and(GL_ACCOUNT_MAPPING_SET.STATUS.eq(AccountMappingSetStatus.DRAFT.name))
            .and(GL_ACCOUNT_MAPPING_SET.ROW_VERSION.eq(set.rowVersion))
            .returning()
            .fetchOne()
            ?.let(::toSet)
    }

    override fun move(
        set: AccountMappingSet,
        move: AccountMappingSetMove,
    ): AccountMappingSet? {
        requireActiveTransaction("Moving an account mapping set")
        val update =
            dsl
                .update(GL_ACCOUNT_MAPPING_SET)
                .set(GL_ACCOUNT_MAPPING_SET.STATUS, move.to.name)
                .set(GL_ACCOUNT_MAPPING_SET.UPDATED_AT, move.at)
                .set(GL_ACCOUNT_MAPPING_SET.UPDATED_BY, move.actorId)
                .set(GL_ACCOUNT_MAPPING_SET.ROW_VERSION, set.rowVersion + 1)
        return columnsOf(update, move)
            .where(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(set.organisationId))
            .and(GL_ACCOUNT_MAPPING_SET.ID.eq(set.id))
            .and(GL_ACCOUNT_MAPPING_SET.STATUS.eq(set.status.name))
            .and(GL_ACCOUNT_MAPPING_SET.ROW_VERSION.eq(set.rowVersion))
            .returning()
            .fetchOne()
            ?.let(::toSet)
    }

    /** Sets the columns the target status of [move] owns, and clears the ones it releases. */
    private fun columnsOf(
        update: UpdateSetMoreStep<GlAccountMappingSetRecord>,
        move: AccountMappingSetMove,
    ): UpdateSetMoreStep<GlAccountMappingSetRecord> =
        when (move.to) {
            AccountMappingSetStatus.PENDING_APPROVAL -> {
                update
                    .set(GL_ACCOUNT_MAPPING_SET.SUBMITTED_BY, move.actorId)
                    .set(GL_ACCOUNT_MAPPING_SET.SUBMITTED_AT, move.at)
                    .set(GL_ACCOUNT_MAPPING_SET.STATUS_REASON, null as String?)
            }

            AccountMappingSetStatus.DRAFT -> {
                update
                    .set(GL_ACCOUNT_MAPPING_SET.SUBMITTED_BY, null as UUID?)
                    .set(GL_ACCOUNT_MAPPING_SET.SUBMITTED_AT, null as OffsetDateTime?)
                    .set(GL_ACCOUNT_MAPPING_SET.STATUS_REASON, move.reason)
            }

            AccountMappingSetStatus.APPROVED -> {
                update
                    .set(GL_ACCOUNT_MAPPING_SET.DECIDED_BY, move.actorId)
                    .set(GL_ACCOUNT_MAPPING_SET.DECIDED_AT, move.at)
                    .set(GL_ACCOUNT_MAPPING_SET.STATUS_REASON, null as String?)
            }

            AccountMappingSetStatus.CANCELLED -> {
                update.set(GL_ACCOUNT_MAPPING_SET.STATUS_REASON, move.reason)
            }

            AccountMappingSetStatus.RETIRED -> {
                update
                    .set(GL_ACCOUNT_MAPPING_SET.RETIRED_BY, move.actorId)
                    .set(GL_ACCOUNT_MAPPING_SET.RETIRED_AT, move.at)
                    .set(GL_ACCOUNT_MAPPING_SET.STATUS_REASON, move.reason)
            }
        }

    override fun replaceMappings(
        organisationId: UUID,
        setId: UUID,
        mappings: List<AccountMapping>,
        actorId: UUID,
    ) {
        requireActiveTransaction("Replacing the mappings of an account mapping set")
        dsl
            .deleteFrom(GL_ACCOUNT_MAPPING)
            .where(GL_ACCOUNT_MAPPING.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT_MAPPING.MAPPING_SET_ID.eq(setId))
            .execute()
        if (mappings.isEmpty()) {
            return
        }
        val now = OffsetDateTime.now(clock)
        mappings
            .fold(
                dsl.insertInto(
                    GL_ACCOUNT_MAPPING,
                    GL_ACCOUNT_MAPPING.ORGANISATION_ID,
                    GL_ACCOUNT_MAPPING.MAPPING_SET_ID,
                    GL_ACCOUNT_MAPPING.ACCOUNT_ROLE,
                    GL_ACCOUNT_MAPPING.GL_ACCOUNT_ID,
                    GL_ACCOUNT_MAPPING.CREATED_AT,
                    GL_ACCOUNT_MAPPING.CREATED_BY,
                    GL_ACCOUNT_MAPPING.UPDATED_AT,
                    GL_ACCOUNT_MAPPING.UPDATED_BY,
                ),
            ) { step, mapping ->
                step.values(
                    organisationId,
                    setId,
                    mapping.role.name,
                    mapping.glAccountId,
                    now,
                    actorId,
                    now,
                    actorId,
                )
            }.execute()
    }

    override fun findMappings(
        organisationId: UUID,
        setId: UUID,
    ): List<AccountMapping> =
        dsl
            .select(GL_ACCOUNT_MAPPING.ACCOUNT_ROLE, GL_ACCOUNT_MAPPING.GL_ACCOUNT_ID)
            .from(GL_ACCOUNT_MAPPING)
            .where(GL_ACCOUNT_MAPPING.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT_MAPPING.MAPPING_SET_ID.eq(setId))
            .fetch {
                AccountMapping(
                    role = AccountRole.valueOf(it.value1().requireValue()),
                    glAccountId = it.value2().requireValue(),
                )
            }.sortedBy { it.role.ordinal }

    override fun findIdByJournal(
        organisationId: UUID,
        journalEntryId: UUID,
    ): UUID? =
        dsl
            .select(POSTING_REQUEST.GL_ACCOUNT_MAPPING_SET_ID)
            .from(JOURNAL_ENTRY)
            .join(POSTING_REQUEST)
            .on(POSTING_REQUEST.ORGANISATION_ID.eq(JOURNAL_ENTRY.ORGANISATION_ID))
            .and(POSTING_REQUEST.ID.eq(JOURNAL_ENTRY.POSTING_REQUEST_ID))
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.ID.eq(journalEntryId))
            .fetchOne()
            ?.value1()

    override fun findApprovedSets(organisationId: UUID): List<AccountMappingSet> =
        dsl
            .selectFrom(GL_ACCOUNT_MAPPING_SET)
            .where(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT_MAPPING_SET.STATUS.eq(AccountMappingSetStatus.APPROVED.name))
            .orderBy(GL_ACCOUNT_MAPPING_SET.CODE, GL_ACCOUNT_MAPPING_SET.ID)
            .fetch(::toSet)

    override fun exists(
        organisationId: UUID,
        setId: UUID,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(GL_ACCOUNT_MAPPING_SET)
                .where(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(organisationId))
                .and(GL_ACCOUNT_MAPPING_SET.ID.eq(setId)),
        )

    override fun list(
        organisationId: UUID,
        status: AccountMappingSetStatus?,
        offset: Long,
        limit: Int,
    ): List<AccountMappingSet> =
        dsl
            .selectFrom(GL_ACCOUNT_MAPPING_SET)
            .where(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(organisationId))
            .and(
                status?.let { GL_ACCOUNT_MAPPING_SET.STATUS.eq(it.name) }
                    ?: DSL.noCondition(),
            ).orderBy(GL_ACCOUNT_MAPPING_SET.CODE, GL_ACCOUNT_MAPPING_SET.ID)
            .offset(offset)
            .limit(limit)
            .fetch(::toSet)

    override fun count(
        organisationId: UUID,
        status: AccountMappingSetStatus?,
    ): Long =
        dsl
            .selectCount()
            .from(GL_ACCOUNT_MAPPING_SET)
            .where(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(organisationId))
            .and(
                status?.let { GL_ACCOUNT_MAPPING_SET.STATUS.eq(it.name) }
                    ?: DSL.noCondition(),
            ).fetchSingle()
            .value1()
            .toLong()

    private fun toSet(record: GlAccountMappingSetRecord) =
        AccountMappingSet(
            id = record.id.requireValue(),
            organisationId = record.organisationId.requireValue(),
            code = record.code.requireValue(),
            name = record.name.requireValue(),
            description = record.description,
            status = AccountMappingSetStatus.valueOf(record.status.requireValue()),
            statusReason = record.statusReason,
            submittedBy = record.submittedBy,
            submittedAt = record.submittedAt,
            decidedBy = record.decidedBy,
            decidedAt = record.decidedAt,
            retiredBy = record.retiredBy,
            retiredAt = record.retiredAt,
            createdBy = record.createdBy.requireValue(),
            rowVersion = record.rowVersion.requireValue(),
        )

    private fun requireActiveTransaction(operation: String) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "$operation takes a row lock or writes rows that must commit with their transaction."
        }
    }
}
