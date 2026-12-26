package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.JournalActors
import com.finaxis.platform.accounting.application.RecordActorLookup
import com.finaxis.platform.accounting.application.RecordActors
import com.finaxis.platform.accounting.application.manual.MANUAL_JOURNAL_SOURCE_TYPE
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.FiscalPeriodTransition
import com.finaxis.platform.accounting.domain.GlAccountTransition
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.application.shownTo
import com.finaxis.platform.common.persistence.ActorRefLookup
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import org.jooq.DSLContext
import org.jooq.Table
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Reads the people behind accounting records: the creator from the row, and the latest submitter
 * and approver from its transition log, which is the only place that keeps them once the row has
 * moved on. Every name goes through one [ActorRefLookup] read for the page.
 */
@Component
class JooqRecordActorLookup(
    private val dsl: DSLContext,
) : RecordActorLookup {
    private val people = ActorRefLookup(dsl)

    override fun named(
        organisationId: UUID,
        userIds: Collection<UUID>,
    ): Map<UUID, ActorRef> = people.find(organisationId, userIds).filterValues { it.member }

    override fun closersOf(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, ActorRef> {
        if (ids.isEmpty()) return emptyMap()
        val closes = latestActs(FISCAL_PERIOD_TRANSITION_LOG, organisationId, ids, listOf(CLOSE))
        val names = named(organisationId, closes.values.filterNotNull())
        return closes
            .mapNotNull { (act, userId) -> names[userId]?.let { act.recordId to it } }
            .toMap()
    }

    override fun ofGlAccounts(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, RecordActors> = of(GL_ACCOUNT, GL_ACCOUNT_TRANSITION_LOG, organisationId, ids)

    override fun ofManualJournals(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, RecordActors> =
        of(MANUAL_JOURNAL, MANUAL_JOURNAL_TRANSITION_LOG, organisationId, ids)

    /**
     * The manual journal is reached through the posting request's source, which every journal of
     * one posting shares; `manual_journal.journal_entry_id` names the primary one only. A
     * reversal's request has a source of its own, so a reversal has no preparer.
     */
    override fun ofJournals(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, JournalActors> {
        if (ids.isEmpty()) return emptyMap()
        val journals =
            dsl
                .select(JOURNAL_ENTRY.ID, JOURNAL_ENTRY.CREATED_BY, MANUAL_JOURNAL.ID)
                .from(JOURNAL_ENTRY)
                .leftJoin(POSTING_REQUEST)
                .on(POSTING_REQUEST.ORGANISATION_ID.eq(JOURNAL_ENTRY.ORGANISATION_ID))
                .and(POSTING_REQUEST.ID.eq(JOURNAL_ENTRY.POSTING_REQUEST_ID))
                .and(POSTING_REQUEST.SOURCE_MODULE.eq(AccountingSourceReference.ACCOUNTING_MODULE))
                .and(POSTING_REQUEST.SOURCE_ENTITY_TYPE.eq(MANUAL_JOURNAL_SOURCE_TYPE))
                .leftJoin(MANUAL_JOURNAL)
                .on(MANUAL_JOURNAL.ORGANISATION_ID.eq(POSTING_REQUEST.ORGANISATION_ID))
                .and(MANUAL_JOURNAL.ID.eq(POSTING_REQUEST.SOURCE_ENTITY_ID))
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
                .and(JOURNAL_ENTRY.ID.`in`(ids))
                .fetch()
        val prepared =
            ofManualJournals(organisationId, journals.mapNotNull { it.value3() }.distinct())
        val posters = people.find(organisationId, journals.map { it.value2() })
        return journals.associate { journal ->
            val source = journal.value3()?.let(prepared::get)
            journal.value1().requireValue() to
                JournalActors(
                    postedBy = posters.shown(journal.value2()),
                    preparedBy = source?.createdBy,
                    submittedBy = source?.submittedBy,
                )
        }
    }

    private fun of(
        record: Table<*>,
        log: Table<*>,
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, RecordActors> {
        if (ids.isEmpty()) return emptyMap()
        val recordId = record.column("id", UUID::class.java)
        val creator = record.column("created_by", UUID::class.java)
        val creators =
            dsl
                .select(recordId, creator)
                .from(record)
                .where(record.column("organisation_id", UUID::class.java).eq(organisationId))
                .and(recordId.`in`(ids))
                .fetch()
                .associate { it.value1() to it.value2() }
        val acts = latestActs(log, organisationId, ids, listOf(SUBMIT, APPROVE))
        val names = people.find(organisationId, creators.values + acts.values)
        return creators.mapValues { (id, createdBy) ->
            RecordActors(
                createdBy = names.shown(createdBy),
                submittedBy = names.shown(acts[Act(id, SUBMIT)]),
                approvedBy = names.shown(acts[Act(id, APPROVE)]),
            )
        }
    }

    /** Who last made each of [transitions] on each record of [ids], from its transition log. */
    private fun latestActs(
        log: Table<*>,
        organisationId: UUID,
        ids: Collection<UUID>,
        transitions: List<String>,
    ): Map<Act, UUID?> {
        val entity = log.column("entity_id", UUID::class.java)
        val transition = log.column("transition_name", String::class.java)
        return dsl
            .select(entity, transition, log.column("created_by", UUID::class.java))
            .distinctOn(entity, transition)
            .from(log)
            .where(log.column("organisation_id", UUID::class.java).eq(organisationId))
            .and(entity.`in`(ids))
            .and(transition.`in`(transitions))
            .orderBy(
                entity,
                transition,
                log.column("created_at", OffsetDateTime::class.java).desc(),
                log.column("id", UUID::class.java).desc(),
            ).fetch()
            .associate { Act(it.value1(), it.value2()) to it.value3() }
    }

    /** The person, unless they are outside the tenant: every accounting route is a tenant's. */
    private fun Map<UUID, ActorRef>.shown(userId: UUID?): ActorRef? =
        userId?.let(::get).shownTo(platformCaller = false)

    private data class Act(
        val recordId: UUID,
        val transition: String,
    )

    private companion object {
        // Every maker-checker log spells these two transitions alike.
        val SUBMIT = GlAccountTransition.SUBMIT.name
        val APPROVE = GlAccountTransition.APPROVE.name
        val CLOSE = FiscalPeriodTransition.CLOSE.name
    }
}
