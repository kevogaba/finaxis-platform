package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberIdentifierRules
import com.finaxis.platform.member.application.NewMemberIdentifier
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberAuditActions
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.util.UUID

/** Whether an approver types this identifier's value again: an official number or a phone. */
val IdentifierType.retypedAtApproval: Boolean
    get() = verifiable || this == IdentifierType.PHONE

/**
 * The numbers an approver reads from the document, or from the new phone, and types again
 * (decisions 26 and 34). The approver is shown them masked, so a match shows the paper was read.
 */
@Component
class MemberChangeConfirmations(
    private val rules: MemberIdentifierRules,
    private val auditService: AuditService,
) {
    /**
     * Requires exactly one typed value for each identifier the approval would write that needs
     * one, each matching it. A mismatch is recorded `DENIED` with the type and never the value.
     */
    fun require(
        actorId: UUID,
        hand: ChangeInHand,
        written: List<NewMemberIdentifier>,
        typed: List<ChangeConfirmation>,
    ) {
        val needed = written.filter { it.type.retypedAtApproval }.associateBy { it.type }
        val given = typed.map { it.type }
        if (given.toSet().size != given.size || !needed.keys.containsAll(given)) {
            refuse(
                MemberErrors.CONFIRMATION_NOT_EXPECTED,
                "State one value for each number this change writes, and no other.",
            )
        }
        val missing = needed.keys - given.toSet()
        if (missing.isNotEmpty()) {
            refuse(
                MemberErrors.CONFIRMATION_REQUIRED,
                "Type again: ${missing.sorted().joinToString { it.name }}.",
            )
        }
        typed.forEach { confirmation ->
            val expected = checkNotNull(needed[confirmation.type]).blindIndex
            val index =
                rules.searchIndex(
                    hand.member.organisationId,
                    confirmation.type,
                    confirmation.value,
                )
            if (index == null || !MessageDigest.isEqual(index, expected)) {
                deny(actorId, hand, confirmation.type)
                refuse(
                    MemberErrors.CONFIRMATION_MISMATCH,
                    "The ${confirmation.type} typed is not the one the change holds.",
                )
            }
        }
    }

    private fun deny(
        actorId: UUID,
        hand: ChangeInHand,
        type: IdentifierType,
    ) {
        auditService.recordIndependently(
            MemberAuditCommands.denied(
                MemberAuditActions.CHANGE_APPROVE,
                actorId,
                hand.member,
                MemberErrors.CONFIRMATION_MISMATCH,
                changeAuditFacts(hand.revision) +
                    (MemberAuditCommands.IDENTIFIER_TYPE to type.name),
            ),
        )
    }

    private fun refuse(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)
}
