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
        if (FreeText.trim(reason).isEmpty() || '\u0000' in reason) {
            throw InvalidOperationException(
                code = MemberErrors.REASON_REQUIRED,
                safeDetail = "State a reason.",
            )
        }
    }

    override fun toString(): String = "MemberReasonCommand(memberId=$memberId, [redacted])"
}
