package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.change.ChangeMask
import com.finaxis.platform.member.application.change.MemberChangeDiff
import com.finaxis.platform.member.application.change.diff
import com.finaxis.platform.member.application.privacy.DataSubjectRequest
import com.finaxis.platform.member.application.privacy.DataSubjectRequestStore
import com.finaxis.platform.member.application.privacy.HeldChange
import com.finaxis.platform.member.application.privacy.HeldRecords
import com.finaxis.platform.member.application.privacy.MemberConsent
import com.finaxis.platform.member.application.privacy.MemberConsentStore
import com.finaxis.platform.member.application.privacy.MemberExportStore
import com.finaxis.platform.member.application.privacy.ResponseDeadline
import com.finaxis.platform.member.application.privacy.requireOpen
import com.finaxis.platform.member.application.requireNotErased
import com.finaxis.platform.member.domain.DataSubjectRequestKind
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A member's personal data as an access request answers it. */
data class MemberDataExport(
    val member: MemberRecord,
    val held: HeldRecords,
    val consents: List<MemberConsent>,
    val requests: List<DataSubjectRequestView>,
    val changes: List<ExportedChange> = emptyList(),
    /** The accounts other modules keep for the member. */
    val holdings: List<MemberHolding> = emptyList(),
) {
    override fun toString(): String = "MemberDataExport(member=${member.id})"
}

/** A held change with its values as the export shows them. */
data class ExportedChange(
    val held: HeldChange,
    val values: MemberChangeDiff?,
)

/** What is held of a member: this module's rows and the accounts of the others. */
@Component
class MemberHeldData(
    private val store: MemberExportStore,
    private val holdings: List<MemberHoldings>,
) {
    /** Every row this module holds of the member. */
    fun records(
        organisationId: UUID,
        memberId: UUID,
    ): HeldRecords = store.records(organisationId, memberId)

    /** Every account another module keeps for the member. */
    fun holdings(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> = holdings.flatMap { it.of(organisationId, memberId) }
}

/** A tenant's data-subject requests, each with whether it is late today. */
@Component
class DataSubjectRequestReader(
    private val requests: DataSubjectRequestStore,
    private val deadlines: ResponseDeadline,
) {
    /** The request [requestId] of the tenant, or null. */
    fun find(
        organisationId: UUID,
        requestId: UUID,
    ): DataSubjectRequest? = requests.find(organisationId, requestId)

    /** Every request about the member, with its lateness. */
    fun ofMember(
        organisationId: UUID,
        memberId: UUID,
    ): List<DataSubjectRequestView> {
        val today = deadlines.today(organisationId)
        return requests.ofMember(organisationId, memberId).map { it.viewOn(today) }
    }
}

/**
 * The export that answers an access request (`data_subject_request.manage`): everything held of
 * the member, ended records included. Their own identifiers are in full; a next of kin's, a
 * nominee's or a guardian's contacts and identification numbers are masked, being another
 * person's. It is read for one open request, is not stored, and is audited each time.
 */
@Service
class DataSubjectExportService(
    private val guard: MemberPermissionGuard,
    private val requests: DataSubjectRequestReader,
    private val members: MemberStore,
    private val heldData: MemberHeldData,
    private val consents: MemberConsentStore,
    private val auditService: AuditService,
) {
    private companion object {
        /** The member's own values in full; other people's contacts and numbers masked. */
        val RELATIVES_ONLY = ChangeMask(own = false, relatives = true)
    }

    /**
     * The data of the member of the open access request [requestId], read from one snapshot. The
     * audit row has its own transaction, and no export leaves without it.
     */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun export(
        actor: MemberActor,
        requestId: UUID,
    ): MemberDataExport {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            MemberPermissions.REQUEST_MANAGE,
        )
        val request =
            requests.find(actor.organisationId, requestId) ?: throw ResourceNotFoundException()
        if (request.kind != DataSubjectRequestKind.ACCESS) {
            throw ConflictException(
                code = MemberErrors.REQUEST_WRONG_KIND,
                safeDetail = "Only an access request is exported.",
            )
        }
        request.requireOpen()
        val member =
            checkNotNull(members.find(actor.organisationId, request.memberId, null)) {
                "A request names a member of its tenant."
            }
        member.requireNotErased()
        val held = heldData.records(actor.organisationId, member.id)
        val export =
            MemberDataExport(
                member = member,
                held =
                    held.copy(
                        relatedParties =
                            held.relatedParties.map { it.copy(party = it.party.masked()) },
                    ),
                consents = consents.all(actor.organisationId, member.id),
                requests = requests.ofMember(actor.organisationId, member.id),
                changes =
                    held.changes.map {
                        ExportedChange(it, it.values?.diff(RELATIVES_ONLY, RELATIVES_ONLY))
                    },
                holdings = heldData.holdings(actor.organisationId, member.id),
            )
        auditService.recordIndependently(
            MemberAuditCommands.request(MemberAuditActions.DATA_EXPORT, actor.actorId, request),
        )
        return export
    }
}
