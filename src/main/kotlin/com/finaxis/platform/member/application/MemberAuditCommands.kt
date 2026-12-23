package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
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
        )

    private const val RESOURCE_TYPE = "MEMBER"
    private const val ACTOR_TYPE_USER = "USER"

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
    ): AuditCommand =
        build(
            action,
            actorId,
            member,
            AuditOutcome.DENIED,
            mapOf(REFUSAL_CODE to refusalCode, STATUS to member.status.name),
        )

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
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = member.organisationId.toString(),
            action = action,
            resourceType = RESOURCE_TYPE,
            resourceId = member.id.toString(),
            outcome = outcome,
            branchId = member.homeBranchId.toString(),
            severity = AuditSeverity.HIGH.takeIf { outcome == AuditOutcome.DENIED },
            metadata = facts,
        )
    }
}
