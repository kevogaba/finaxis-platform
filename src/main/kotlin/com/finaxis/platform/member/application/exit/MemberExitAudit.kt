package com.finaxis.platform.member.application.exit

import com.finaxis.platform.member.application.MemberAuditCommands

/** Which exit an act was on: its id, kind and state, never free text. */
internal fun exitAuditFacts(exit: MemberExit): Map<String, Any> =
    mapOf(
        MemberAuditCommands.REQUEST_ID to exit.id.toString(),
        MemberAuditCommands.REQUEST_KIND to exit.kind.name,
        MemberAuditCommands.OUTCOME_CODE to exit.status.name,
    )
