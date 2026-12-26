package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.member.application.bylaw.BylawPolicyVersion
import com.finaxis.platform.member.application.employer.Employer
import com.finaxis.platform.member.application.imports.MemberImportBatch
import com.finaxis.platform.member.application.privacy.DataSubjectRequest
import com.finaxis.platform.member.domain.EmployerProposal
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberAuditActions
import java.util.UUID

/**
 * The one place the member module builds an audit command, so no member audit row holds personal
 * data (ADR 0062 P11, ADR 0007). There is no `reason`, `before` or `after`, and a metadata key
 * outside [ALLOWED_FACT_KEYS] is refused: ids, codes and counts only.
 * `MemberAuditFreeTextRuleTests` makes this the only way in.
 */
object MemberAuditCommands {
    /** The kind of member (an enumeration name). */
    const val MEMBER_TYPE = "memberType"

    /** The member's state (an enumeration name). */
    const val STATUS = "status"

    /** The home branch (a UUID). */
    const val HOME_BRANCH_ID = "homeBranchId"

    /** The home branch before a move (a UUID). */
    const val PREVIOUS_HOME_BRANCH_ID = "previousHomeBranchId"

    /** The member's version after the act (a count). */
    const val ROW_VERSION = "rowVersion"

    /** How many identifiers the member now holds (a count). */
    const val IDENTIFIER_COUNT = "identifierCount"

    /** The identifier that was checked (a UUID). */
    const val IDENTIFIER_ID = "identifierId"

    /** The kind of identifier (an enumeration name). */
    const val IDENTIFIER_TYPE = "identifierType"

    /** Who was asked to verify it (an enumeration name). */
    const val VERIFICATION_SOURCE = "verificationSource"

    /** What the check found (an enumeration name). */
    const val VERIFICATION_OUTCOME = "verificationOutcome"

    /** The length of a reason, never the reason (a count). */
    const val REASON_LENGTH = "reasonLength"

    /** The document acted on or opened (a UUID). */
    const val DOCUMENT_ID = "documentId"

    /** The kind of document (an enumeration name). */
    const val DOCUMENT_TYPE = "documentType"

    /** How many members a search matched (a count). */
    const val HIT_COUNT = "hitCount"

    /** How many related parties the member now has (a count). */
    const val RELATED_PARTY_COUNT = "relatedPartyCount"

    /** How many employments the member now holds (a count). */
    const val EMPLOYMENT_COUNT = "employmentCount"

    /** What waits for a second person on an employer (an enumeration name). */
    const val PROPOSAL = "proposal"

    /** How many signatories the member now holds (a count). */
    const val SIGNATORY_COUNT = "signatoryCount"

    /** How many files a change applied. */
    const val DOCUMENT_COUNT = "documentCount"

    /** The mandate rule (an enumeration name). */
    const val MANDATE_RULE = "mandateRule"

    /** What a consent was for (an enumeration name). */
    const val PURPOSE = "purpose"

    /** The channel of a marketing consent (an enumeration name). */
    const val CHANNEL = "channel"

    /** Whether a consent was granted. */
    const val GRANTED = "granted"

    /** How a consent was given (an enumeration name). */
    const val METHOD = "method"

    /** The version of the consent wording (a code). */
    const val WORDING_VERSION = "wordingVersion"

    /** The data-subject request (a UUID). */
    const val REQUEST_ID = "requestId"

    /** What a data-subject request asks (an enumeration name). */
    const val REQUEST_KIND = "requestKind"

    /** How a request was answered or a review ended (an enumeration name). */
    const val OUTCOME_CODE = "outcomeCode"

    /** A request's deadline (an ISO date). */
    const val DUE_ON = "dueOn"

    /** A by-law version's number (a count). */
    const val VERSION_NUMBER = "versionNumber"

    /** A by-law version's start (an ISO date). */
    const val EFFECTIVE_FROM = "effectiveFrom"

    /** A by-law version's end (an ISO date). */
    const val EFFECTIVE_TO = "effectiveTo"

    /** The change to an admitted member (a UUID). */
    const val CHANGE_ID = "changeId"

    /** The sections a change replaces (enumeration names, comma-separated). */
    const val CHANGE_SECTIONS = "changeSections"

    /** The change's state (an enumeration name). */
    const val CHANGE_STATUS = "changeStatus"

    /** How many other members' proofs of payment hold the same reference (a count). */
    const val REUSED_PAYMENT_REFERENCE_COUNT = "reusedPaymentReferenceCount"

    /** The KYC review acted on (a UUID). */
    const val REVIEW_ID = "reviewId"

    /** The review's state (an enumeration name). */
    const val REVIEW_STATUS = "reviewStatus"

    /** The acknowledgement acted on (a UUID). */
    const val ACKNOWLEDGEMENT_ID = "acknowledgementId"

    /** The acknowledgement's state (an enumeration name). */
    const val ACKNOWLEDGEMENT_STATUS = "acknowledgementStatus"

    /** What the member is asked to agree to, by the product's id (a UUID). */
    const val SUBJECT_ID = "subjectId"

    /** Set when whoever asked also decided, the tenant's switch being off (ADR 0066). */
    const val SELF_APPROVED = "selfApproved"

    /** The lines of an import file that state something (a count). */
    const val ROW_COUNT = "rowCount"

    /** The members an import file states (a count). */
    const val MEMBER_COUNT = "memberCount"

    /** The stable error code of a refusal. */
    const val REFUSAL_CODE = "refusalCode"

    /** The metadata keys a member audit row may carry. */
    val ALLOWED_FACT_KEYS: Set<String> =
        setOf(
            MEMBER_TYPE,
            STATUS,
            HOME_BRANCH_ID,
            PREVIOUS_HOME_BRANCH_ID,
            ROW_VERSION,
            REFUSAL_CODE,
            REASON_LENGTH,
            IDENTIFIER_COUNT,
            IDENTIFIER_ID,
            IDENTIFIER_TYPE,
            VERIFICATION_SOURCE,
            VERIFICATION_OUTCOME,
            DOCUMENT_ID,
            DOCUMENT_TYPE,
            CHANGE_ID,
            CHANGE_SECTIONS,
            CHANGE_STATUS,
            HIT_COUNT,
            RELATED_PARTY_COUNT,
            EMPLOYMENT_COUNT,
            PROPOSAL,
            SIGNATORY_COUNT,
            DOCUMENT_COUNT,
            MANDATE_RULE,
            PURPOSE,
            CHANNEL,
            GRANTED,
            METHOD,
            WORDING_VERSION,
            REQUEST_ID,
            REQUEST_KIND,
            OUTCOME_CODE,
            DUE_ON,
            VERSION_NUMBER,
            EFFECTIVE_FROM,
            EFFECTIVE_TO,
            REUSED_PAYMENT_REFERENCE_COUNT,
            REVIEW_ID,
            REVIEW_STATUS,
            ACKNOWLEDGEMENT_ID,
            ACKNOWLEDGEMENT_STATUS,
            SUBJECT_ID,
            SELF_APPROVED,
            ROW_COUNT,
            MEMBER_COUNT,
        )

    private const val RESOURCE_TYPE = "MEMBER"
    private const val IMPORT_RESOURCE_TYPE = "MEMBER_IMPORT_BATCH"
    private const val BYLAW_RESOURCE_TYPE = "BYLAW_POLICY_VERSION"
    private const val EMPLOYER_RESOURCE_TYPE = "EMPLOYER"
    private const val ACTOR_TYPE_USER = "USER"
    private const val ACTOR_TYPE_SYSTEM = "SYSTEM"

    /** A successful act on [member]. */
    fun success(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        facts: Map<String, Any> = emptyMap(),
    ): AuditCommand =
        build(
            action,
            actorId,
            member,
            AuditOutcome.SUCCESS,
            facts +
                mapOf(
                    MEMBER_TYPE to member.memberType.name,
                    STATUS to member.status.name,
                    HOME_BRANCH_ID to member.homeBranchId.toString(),
                    ROW_VERSION to member.rowVersion,
                ),
        )

    /** A refused act on [member], naming the refusal's code and nothing typed. */
    fun denied(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        refusalCode: String,
        facts: Map<String, Any> = emptyMap(),
    ): AuditCommand =
        build(
            action,
            actorId,
            member,
            AuditOutcome.DENIED,
            facts + mapOf(REFUSAL_CODE to refusalCode, STATUS to member.status.name),
        )

    /**
     * A search by identifier: who searched, the [identifierType] and how many matched, never the
     * value or its index, and no member.
     */
    fun identifierSearch(
        actorId: UUID,
        organisationId: UUID,
        identifierType: IdentifierType,
        hitCount: Long,
    ): AuditCommand {
        val facts =
            mapOf<String, Any>(
                IDENTIFIER_TYPE to identifierType.name,
                HIT_COUNT to hitCount,
            )
        require(facts.keys.all(ALLOWED_FACT_KEYS::contains)) {
            "A member audit row may carry only the keys $ALLOWED_FACT_KEYS."
        }
        return AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = organisationId.toString(),
            action = MemberAuditActions.IDENTIFIER_SEARCH,
            resourceType = RESOURCE_TYPE,
            resourceId = null,
            outcome = AuditOutcome.SUCCESS,
            metadata = facts,
        )
    }

    /**
     * An act on an [employer], `DENIED` when [refusalCode] is set. Its name, codes and reason are
     * never facts. A decision passes what it [ended], which [employer] no longer holds.
     */
    fun employer(
        action: String,
        actorId: UUID,
        employer: Employer,
        refusalCode: String? = null,
        ended: EndedProposal = EndedProposal(employer.pending),
    ): AuditCommand {
        val facts =
            buildMap<String, Any> {
                put(STATUS, employer.status.name)
                put(ROW_VERSION, employer.rowVersion)
                ended.proposal?.let { put(PROPOSAL, it.name) }
                refusalCode?.let { put(REFUSAL_CODE, it) }
                if (ended.selfApproved) put(SELF_APPROVED, true)
            }
        require(facts.keys.all(ALLOWED_FACT_KEYS::contains)) {
            "A member audit row may carry only the keys $ALLOWED_FACT_KEYS."
        }
        return AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = employer.organisationId.toString(),
            action = action,
            resourceType = EMPLOYER_RESOURCE_TYPE,
            resourceId = employer.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata = facts,
        )
    }

    /**
     * An act on a data-subject [request], `DENIED` when [refusalCode] is set. Its refusal reason
     * is never a fact.
     */
    fun request(
        action: String,
        actorId: UUID,
        request: DataSubjectRequest,
        refusalCode: String? = null,
    ): AuditCommand {
        val facts =
            buildMap<String, Any> {
                put(REQUEST_ID, request.id.toString())
                put(REQUEST_KIND, request.kind.name)
                put(STATUS, request.status.name)
                request.dueOn?.let { put(DUE_ON, it.toString()) }
                request.outcomeCode?.let { put(OUTCOME_CODE, it.name) }
                refusalCode?.let { put(REFUSAL_CODE, it) }
            }
        require(facts.keys.all(ALLOWED_FACT_KEYS::contains)) {
            "A member audit row may carry only the keys $ALLOWED_FACT_KEYS."
        }
        return AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = request.organisationId.toString(),
            action = action,
            resourceType = RESOURCE_TYPE,
            resourceId = request.memberId.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata = facts,
        )
    }

    /**
     * An act on a by-law [version], `DENIED` when [refusalCode] is set. A rejection's reason is
     * never a fact.
     */
    fun bylaw(
        action: String,
        actorId: UUID,
        version: BylawPolicyVersion,
        refusalCode: String? = null,
        selfApproved: Boolean = false,
    ): AuditCommand {
        val facts =
            buildMap<String, Any> {
                put(VERSION_NUMBER, version.versionNumber)
                put(STATUS, version.status.name)
                put(EFFECTIVE_FROM, version.effectiveFrom.toString())
                version.effectiveTo?.let { put(EFFECTIVE_TO, it.toString()) }
                refusalCode?.let { put(REFUSAL_CODE, it) }
                if (selfApproved) put(SELF_APPROVED, true)
            }
        require(facts.keys.all(ALLOWED_FACT_KEYS::contains)) {
            "A member audit row may carry only the keys $ALLOWED_FACT_KEYS."
        }
        return AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = version.organisationId.toString(),
            action = action,
            resourceType = BYLAW_RESOURCE_TYPE,
            resourceId = version.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata = facts,
        )
    }

    /**
     * An act on an import [batch], `DENIED` when [refusalCode] is set. Counts and the state only:
     * never a cell of the file or a rejection's reason.
     */
    fun importBatch(
        action: String,
        actorId: UUID,
        batch: MemberImportBatch,
        extra: Map<String, Any> = emptyMap(),
        refusalCode: String? = null,
    ): AuditCommand {
        val facts =
            buildMap {
                put(STATUS, batch.status.name)
                put(ROW_COUNT, batch.rowCount)
                put(MEMBER_COUNT, batch.memberCount)
                putAll(extra)
                refusalCode?.let { put(REFUSAL_CODE, it) }
            }
        require(facts.keys.all(ALLOWED_FACT_KEYS::contains)) {
            "A member audit row may carry only the keys $ALLOWED_FACT_KEYS."
        }
        return AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = batch.organisationId.toString(),
            action = action,
            resourceType = IMPORT_RESOURCE_TYPE,
            resourceId = batch.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata = facts,
        )
    }

    private fun build(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        outcome: AuditOutcome,
        facts: Map<String, Any>,
    ): AuditCommand {
        require(facts.keys.all(ALLOWED_FACT_KEYS::contains)) {
            "A member audit row may carry only the keys $ALLOWED_FACT_KEYS."
        }
        return AuditCommand(
            actorType =
                if (SystemActor.isSystemActor(actorId)) ACTOR_TYPE_SYSTEM else ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = member.organisationId.toString(),
            action = action,
            resourceType = RESOURCE_TYPE,
            resourceId = member.id.toString(),
            outcome = outcome,
            branchId = member.homeBranchId.toString(),
            severity =
                AuditSeverity.HIGH.takeIf {
                    outcome == AuditOutcome.DENIED || facts[SELF_APPROVED] == true
                },
            metadata = facts,
        )
    }
}

/** The fact of a self-approval, or none. */
fun selfApprovalFacts(selfApproved: Boolean): Map<String, Any> =
    if (selfApproved) mapOf(MemberAuditCommands.SELF_APPROVED to true) else emptyMap()

/**
 * The [proposal] an act on an employer ended, and whether its own maker decided it, allowed by a
 * switched-off tenant setting.
 */
data class EndedProposal(
    val proposal: EmployerProposal?,
    val selfApproved: Boolean = false,
)

/** Which identifier a check was of: its id and type, never its value. */
fun identifierAuditFacts(identifier: StoredIdentifierIndex): Map<String, Any> =
    mapOf(
        MemberAuditCommands.IDENTIFIER_ID to identifier.id.toString(),
        MemberAuditCommands.IDENTIFIER_TYPE to identifier.type.name,
    )
