package com.finaxis.platform.shares

import com.finaxis.platform.shares.domain.ShareMovementType

/** Why shares are set off (ADR 0064 S5, D9); `V105`'s `chk_share_offset_kind`. */
enum class ShareOffsetKind(
    /** The movement that takes the shares. */
    val movement: ShareMovementType,
) {
    /** The member defaulted on a loan. */
    DEFAULT_SEIZURE(ShareMovementType.SEIZURE),

    /** The member is leaving and still owes. */
    EXIT_NETTING(ShareMovementType.OFFSET),
}
