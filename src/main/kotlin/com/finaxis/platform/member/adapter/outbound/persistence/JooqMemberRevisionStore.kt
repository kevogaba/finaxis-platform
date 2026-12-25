package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.jooq.tables.records.MemberRevisionRecord
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_REVISION
import com.finaxis.platform.member.adapter.outbound.persistence.MemberRevisionCiphertextSource.Companion.payloadContext
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.change.MemberChangePayload
import com.finaxis.platform.member.application.change.MemberRevision
import com.finaxis.platform.member.application.change.MemberRevisionDecision
import com.finaxis.platform.member.application.change.MemberRevisionPage
import com.finaxis.platform.member.application.change.MemberRevisionStore
import com.finaxis.platform.member.application.change.NewMemberRevision
import com.finaxis.platform.member.application.change.QueuedMemberRevision
import com.finaxis.platform.member.application.change.QueuedRevisionPage
import com.finaxis.platform.member.application.change.RevisionQueueSearch
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.ERASED_TEXT
import com.finaxis.platform.member.domain.MemberRevisionStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Changes to admitted members in PostgreSQL. Every statement is restricted to one tenant. The
 * values are one envelope under the tenant's data key, bound to the row.
 */
@Component
@RegisterReflectionForBinding(MemberChangePayload::class)
class JooqMemberRevisionStore(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : MemberRevisionStore {
    override fun insert(revision: NewMemberRevision): MemberRevision {
        val text = encodedWithinBound(revision.payload)
        val now = OffsetDateTime.now()
        val row =
            try {
                dsl
                    .insertInto(MEMBER_REVISION)
                    .set(MEMBER_REVISION.ID, revision.id)
                    .set(MEMBER_REVISION.ORGANISATION_ID, revision.organisationId)
                    .set(MEMBER_REVISION.MEMBER_ID, revision.memberId)
                    .set(
                        MEMBER_REVISION.SECTIONS,
                        revision.sections.map { it.name }.toTypedArray<String?>(),
                    ).set(
                        MEMBER_REVISION.PAYLOAD_ENC,
                        seal(revision.organisationId, revision.id, text),
                    ).set(MEMBER_REVISION.BASE_ROW_VERSION, revision.baseRowVersion)
                    .set(MEMBER_REVISION.STATUS, MemberRevisionStatus.PENDING.name)
                    .set(MEMBER_REVISION.PROPOSED_BY, revision.proposedBy)
                    .set(MEMBER_REVISION.CREATED_AT, now)
                    .set(MEMBER_REVISION.CREATED_BY, revision.proposedBy)
                    .set(MEMBER_REVISION.UPDATED_AT, now)
                    .set(MEMBER_REVISION.UPDATED_BY, revision.proposedBy)
                    .returning()
                    .fetchOne()
            } catch (ex: DuplicateKeyException) {
                // The member row lock makes this unreachable; the index is the backstop.
                throw ConflictException(
                    code = MemberErrors.CHANGE_PENDING,
                    safeDetail = "The member already has a pending change.",
                    cause = ex,
                )
            }
        return checkNotNull(row).toRevision()
    }

    override fun requireFits(payload: MemberChangePayload) {
        encodedWithinBound(payload)
    }

    override fun find(
        organisationId: UUID,
        memberId: UUID,
        changeId: UUID,
    ): MemberRevision? = read(organisationId, memberId, changeId, forUpdate = false)

    override fun lock(
        organisationId: UUID,
        memberId: UUID,
        changeId: UUID,
    ): MemberRevision? = read(organisationId, memberId, changeId, forUpdate = true)

    override fun payload(
        organisationId: UUID,
        changeId: UUID,
    ): MemberChangePayload? {
        val envelope =
            dsl
                .select(MEMBER_REVISION.PAYLOAD_ENC)
                .from(MEMBER_REVISION)
                .where(MEMBER_REVISION.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_REVISION.ID.eq(changeId))
                .fetchOne(MEMBER_REVISION.PAYLOAD_ENC)
                ?: return null
        return open(organisationId, changeId, envelope)
    }

    private fun open(
        organisationId: UUID,
        changeId: UUID,
        envelope: String,
    ): MemberChangePayload? =
        cipher
            .decryptText(organisationId, payloadContext(changeId), envelope)
            .takeIf { it.isNotEmpty() }
            ?.let(MemberChangePayloadCodec::decode)

    private fun rewrite(
        organisationId: UUID,
        changeId: UUID,
        actorId: UUID,
        text: String,
    ) {
        dsl
            .update(MEMBER_REVISION)
            .set(MEMBER_REVISION.PAYLOAD_ENC, seal(organisationId, changeId, text))
            .set(MEMBER_REVISION.UPDATED_AT, OffsetDateTime.now())
            .set(MEMBER_REVISION.UPDATED_BY, actorId)
            .set(MEMBER_REVISION.ROW_VERSION, MEMBER_REVISION.ROW_VERSION.plus(1))
            .where(MEMBER_REVISION.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_REVISION.ID.eq(changeId))
            .execute()
    }

    override fun pendingId(
        organisationId: UUID,
        memberId: UUID,
    ): UUID? =
        dsl
            .select(MEMBER_REVISION.ID)
            .from(MEMBER_REVISION)
            .where(ofMemberCondition(organisationId, memberId))
            .and(MEMBER_REVISION.STATUS.eq(MemberRevisionStatus.PENDING.name))
            .fetchOne(MEMBER_REVISION.ID)

    override fun approvedSince(
        organisationId: UUID,
        memberId: UUID,
        since: Instant?,
    ): Boolean {
        var condition =
            ofMemberCondition(organisationId, memberId)
                .and(MEMBER_REVISION.STATUS.eq(MemberRevisionStatus.APPROVED.name))
        since?.let {
            condition =
                condition.and(MEMBER_REVISION.DECIDED_AT.gt(it.atOffset(ZoneOffset.UTC)))
        }
        return dsl.fetchExists(MEMBER_REVISION, condition)
    }

    override fun ofMember(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberRevisionPage {
        val condition = ofMemberCondition(organisationId, memberId)
        val items =
            dsl
                .selectFrom(MEMBER_REVISION)
                .where(condition)
                .orderBy(MEMBER_REVISION.ID.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch { it.toRevision() }
        return MemberRevisionPage(items, dsl.fetchCount(MEMBER_REVISION, condition).toLong())
    }

    override fun queue(search: RevisionQueueSearch): QueuedRevisionPage {
        var condition: Condition =
            MEMBER_REVISION.ORGANISATION_ID
                .eq(search.organisationId)
                .and(MEMBER_REVISION.STATUS.eq(search.status.name))
                .and(MEMBER.ERASED_AT.isNull)
        search.visibleBranchIds?.let { condition = condition.and(MEMBER.HOME_BRANCH_ID.`in`(it)) }
        val joined =
            MEMBER_REVISION
                .join(MEMBER)
                .on(MEMBER.ORGANISATION_ID.eq(MEMBER_REVISION.ORGANISATION_ID))
                .and(MEMBER.ID.eq(MEMBER_REVISION.MEMBER_ID))
        val items =
            dsl
                .select(MEMBER_REVISION.asterisk(), MEMBER.MEMBER_NUMBER, MEMBER.DISPLAY_NAME)
                .from(joined)
                .where(condition)
                .orderBy(MEMBER_REVISION.CREATED_AT, MEMBER_REVISION.ID)
                .limit(search.size)
                .offset(search.page.toLong() * search.size)
                .fetch { row ->
                    QueuedMemberRevision(
                        row.into(MEMBER_REVISION).toRevision(),
                        row.get(MEMBER.MEMBER_NUMBER),
                        checkNotNull(row.get(MEMBER.DISPLAY_NAME)),
                    )
                }
        val total =
            dsl
                .selectCount()
                .from(joined)
                .where(condition)
                .fetchOne(0, Long::class.java) ?: 0L
        return QueuedRevisionPage(items, total)
    }

    override fun decide(
        revision: MemberRevision,
        decision: MemberRevisionDecision,
    ): MemberRevision {
        val now = OffsetDateTime.now()
        return checkNotNull(
            dsl
                .update(MEMBER_REVISION)
                .set(MEMBER_REVISION.STATUS, decision.status.name)
                .set(MEMBER_REVISION.DECIDED_BY, decision.actorId)
                .set(MEMBER_REVISION.DECIDED_AT, now)
                .set(MEMBER_REVISION.DECISION_REASON, decision.reason)
                .set(MEMBER_REVISION.UPDATED_AT, now)
                .set(MEMBER_REVISION.UPDATED_BY, decision.actorId)
                .set(MEMBER_REVISION.ROW_VERSION, MEMBER_REVISION.ROW_VERSION.plus(1))
                .where(MEMBER_REVISION.ORGANISATION_ID.eq(revision.organisationId))
                .and(MEMBER_REVISION.ID.eq(revision.id))
                .returning()
                .fetchOne(),
        ).toRevision()
    }

    override fun touch(
        revision: MemberRevision,
        actorId: UUID,
    ): MemberRevision =
        checkNotNull(
            dsl
                .update(MEMBER_REVISION)
                .set(MEMBER_REVISION.UPDATED_AT, OffsetDateTime.now())
                .set(MEMBER_REVISION.UPDATED_BY, actorId)
                .set(MEMBER_REVISION.ROW_VERSION, MEMBER_REVISION.ROW_VERSION.plus(1))
                .where(MEMBER_REVISION.ORGANISATION_ID.eq(revision.organisationId))
                .and(MEMBER_REVISION.ID.eq(revision.id))
                .returning()
                .fetchOne(),
        ).toRevision()

    override fun amend(
        revision: MemberRevision,
        payload: MemberChangePayload,
        actorId: UUID,
    ): MemberRevision {
        rewrite(revision.organisationId, revision.id, actorId, encodedWithinBound(payload))
        return checkNotNull(
            find(revision.organisationId, revision.memberId, revision.id),
        )
    }

    /** One lock over everything it writes, in id order as a re-key locks, so none deadlock. */
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        // The values are sealed, so every change with signatories is opened.
        val signatories =
            MEMBER_REVISION.SECTIONS.contains(arrayOf<String?>(ChangeSection.SIGNATORIES.name))
        dsl
            .select(MEMBER_REVISION.ID, MEMBER_REVISION.MEMBER_ID, MEMBER_REVISION.PAYLOAD_ENC)
            .from(MEMBER_REVISION)
            .where(MEMBER_REVISION.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_REVISION.MEMBER_ID.eq(memberId).or(signatories))
            .orderBy(MEMBER_REVISION.ID)
            .forUpdate()
            .fetch()
            .forEach { row ->
                val id = checkNotNull(row[MEMBER_REVISION.ID])
                if (row[MEMBER_REVISION.MEMBER_ID] == memberId) {
                    empty(organisationId, id, actorId)
                } else {
                    open(organisationId, id, checkNotNull(row[MEMBER_REVISION.PAYLOAD_ENC]))
                        ?.withSignatoryRole(memberId, ERASED_TEXT)
                        ?.let {
                            val text = MemberChangePayloadCodec.encode(it)
                            rewrite(organisationId, id, actorId, text)
                        }
                }
            }
    }

    private fun empty(
        organisationId: UUID,
        changeId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(MEMBER_REVISION)
            .set(MEMBER_REVISION.PAYLOAD_ENC, seal(organisationId, changeId, ""))
            // A rejected change keeps a reason (chk_member_revision_reason).
            .set(
                MEMBER_REVISION.DECISION_REASON,
                DSL.`when`(MEMBER_REVISION.DECISION_REASON.isNotNull, ERASED_TEXT),
            ).set(MEMBER_REVISION.UPDATED_AT, OffsetDateTime.now())
            .set(MEMBER_REVISION.UPDATED_BY, actorId)
            .set(MEMBER_REVISION.ROW_VERSION, MEMBER_REVISION.ROW_VERSION.plus(1))
            .where(MEMBER_REVISION.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_REVISION.ID.eq(changeId))
            .execute()
    }

    private fun seal(
        organisationId: UUID,
        changeId: UUID,
        text: String,
    ): String = cipher.encryptText(organisationId, payloadContext(changeId), text)

    private fun read(
        organisationId: UUID,
        memberId: UUID,
        changeId: UUID,
        forUpdate: Boolean,
    ): MemberRevision? {
        val query =
            dsl
                .selectFrom(MEMBER_REVISION)
                .where(ofMemberCondition(organisationId, memberId))
                .and(MEMBER_REVISION.ID.eq(changeId))
        return (if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne())?.toRevision()
    }

    private fun ofMemberCondition(
        organisationId: UUID,
        memberId: UUID,
    ): Condition =
        MEMBER_REVISION.ORGANISATION_ID
            .eq(organisationId)
            .and(MEMBER_REVISION.MEMBER_ID.eq(memberId))

    private fun MemberRevisionRecord.toRevision() =
        MemberRevision(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            memberId = checkNotNull(memberId),
            sections = checkNotNull(sections).map { ChangeSection.valueOf(checkNotNull(it)) },
            status = MemberRevisionStatus.valueOf(checkNotNull(status)),
            proposedBy = checkNotNull(proposedBy),
            proposedAt = checkNotNull(createdAt).toInstant(),
            rowVersion = checkNotNull(rowVersion),
            decidedBy = decidedBy,
            decidedAt = decidedAt?.toInstant(),
            decisionReason = decisionReason,
        )
}

private const val MAX_PAYLOAD_BYTES = 65_536

private fun encodedWithinBound(payload: MemberChangePayload): String {
    val text = MemberChangePayloadCodec.encode(payload)
    if (text.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
        throw InvalidOperationException(
            code = MemberErrors.CHANGE_TOO_LARGE,
            safeDetail = "The change holds more than one record takes.",
        )
    }
    return text
}
