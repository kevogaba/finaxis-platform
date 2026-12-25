package com.finaxis.platform.member.application.privacy

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.ConsentChannel
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.MemberConsents
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberChangeMarker
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.query.unseenMember
import com.finaxis.platform.member.application.requireNotErased
import com.finaxis.platform.member.domain.ConsentMethod
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A consent, a refusal or a withdrawal to record. */
data class RecordConsentCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val purpose: ConsentPurpose,
    val channel: ConsentChannel?,
    val granted: Boolean,
    val method: ConsentMethod,
    val wordingVersion: String,
)

/**
 * The consent register (ADR 0062 D14): appends who recorded, when, how and under which wording.
 * Nothing is ever updated. Withdrawing a consent that was in force stops the optional use at once
 * ([allows] reads the latest entry) and opens a case for the data protection officer; the
 * membership is not touched. `member_consent.record` at the home branch, under the member row
 * lock.
 */
@Service
class MemberConsentService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val consents: MemberConsentStore,
    private val changes: MemberChangeMarker,
    private val cases: DataSubjectRequestRecorder,
    private val auditService: AuditService,
) : MemberConsents {
    /** Appends the entry and returns its id. */
    @Transactional
    fun record(command: RecordConsentCommand): UUID {
        val member = locked(command.actor, command.memberId)
        requireRecordable(member, command)
        val withdrawn = !command.granted && anyInForce(member, command)
        // A refusal changes what `allows` answers, but no member column: without this an admission
        // that waited for the lock would decide on the consent it saw before (#544).
        if (!command.granted) changes.markChanged(member, command.actor.actorId)
        val id =
            consents.insert(
                NewMemberConsent(
                    member.organisationId,
                    member.id,
                    command.purpose,
                    command.channel,
                    command.granted,
                    command.method,
                    command.wordingVersion,
                    command.actor.actorId,
                ),
            )
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.CONSENT_RECORD,
                command.actor.actorId,
                member,
                buildMap {
                    put(MemberAuditCommands.PURPOSE, command.purpose.name)
                    command.channel?.let { put(MemberAuditCommands.CHANNEL, it.name) }
                    put(MemberAuditCommands.GRANTED, command.granted)
                    put(MemberAuditCommands.METHOD, command.method.name)
                    put(MemberAuditCommands.WORDING_VERSION, command.wordingVersion)
                },
            ),
        )
        if (withdrawn) {
            cases.recordWithdrawal(member.organisationId, member.id, command.actor.actorId)
        }
        return id
    }

    @Transactional(readOnly = true)
    override fun allows(
        organisationId: UUID,
        memberId: UUID,
        purpose: ConsentPurpose,
        channel: ConsentChannel?,
    ): Boolean =
        !consents.memberErased(organisationId, memberId) &&
            consents
                .latest(organisationId, memberId)
                .filter { it.purpose == purpose && (it.channel == null || it.channel == channel) }
                // A later entry for every channel overrides an earlier one for this channel.
                .maxWithOrNull(compareBy<MemberConsent> { it.recordedAt }.thenBy { it.id })
                ?.granted == true

    /** True when what [command] withdraws was granted before it, on any channel it covers. */
    private fun anyInForce(
        member: MemberRecord,
        command: RecordConsentCommand,
    ): Boolean {
        val channels =
            command.channel?.let(::listOf)
                ?: (listOf(null) + ConsentChannel.entries.takeIf { command.isMarketing }.orEmpty())
        return channels.any { allows(member.organisationId, member.id, command.purpose, it) }
    }

    private val RecordConsentCommand.isMarketing get() = purpose == ConsentPurpose.MARKETING

    private fun locked(
        actor: MemberActor,
        memberId: UUID,
    ): MemberRecord {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.CONSENT_RECORD,
            )
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        return members.lock(actor.organisationId, memberId, visibility.restriction)
            ?: throw unseenMember(visibility)
    }

    private fun requireRecordable(
        member: MemberRecord,
        command: RecordConsentCommand,
    ) {
        member.requireNotErased()
        if (command.channel != null && !command.isMarketing) {
            throw InvalidOperationException(
                code = MemberErrors.CONSENT_CHANNEL_NOT_ALLOWED,
                safeDetail = "Only a marketing consent names a channel.",
            )
        }
        if (!WORDING.matches(command.wordingVersion)) {
            throw InvalidOperationException(
                code = MemberErrors.CONSENT_WORDING_INVALID,
                safeDetail = "The wording version is 1 to 40 letters, digits, '.', '_' or '-'.",
            )
        }
    }

    private companion object {
        val WORDING = Regex("[A-Za-z0-9._-]{1,40}")
    }
}
