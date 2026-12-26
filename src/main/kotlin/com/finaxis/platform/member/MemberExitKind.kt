package com.finaxis.platform.member

/** Why a member leaves (`chk_member_exit_kind`, ADR 0062 W5). */
enum class MemberExitKind {
    /** The member asks to leave; waits out the by-law notice. */
    VOLUNTARY,

    /** An individual member died; needs a death record to complete. */
    DECEASED,

    /** The society expelled the member; needs a resolution reference to complete. */
    EXPELLED,
}
