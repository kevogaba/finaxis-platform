package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.FreeText
import java.util.UUID

/** An act on an application, naming the version the caller read. */
data class MemberActCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
)

/** An act that needs a reason. Free text: never logged, and the string form holds none of it. */
data class MemberReasonCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val rowVersion: Long,
    val reason: String,
) {
    init {
        requireStatedReason(reason)
    }

    override fun toString(): String = "MemberReasonCommand(memberId=$memberId, [redacted])"
}

/** Refuses a free-text reason that shows nothing, or holds NUL, which no column stores. */
internal fun requireStatedReason(reason: String) {
    if (!FreeText.shows(reason) || '\u0000' in reason) {
        throw InvalidOperationException(
            code = MemberErrors.REASON_REQUIRED,
            safeDetail = "State a reason.",
        )
    }
}
