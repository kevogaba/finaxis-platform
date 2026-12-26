package com.finaxis.platform.member

import java.util.UUID

/** What a member may consent to (ADR 0062 D14). */
enum class ConsentPurpose {
    /** Holding and processing their data to serve them. */
    PROCESSING,

    /** Marketing messages, per channel. */
    MARKETING,

    /** Sharing with a credit reference bureau. */
    CREDIT_BUREAU,
}

/** The channel of a marketing consent. */
enum class ConsentChannel {
    /** Text message. */
    SMS,

    /** Email. */
    EMAIL,
}

/**
 * The one question another module asks before an optional use of a member's data. No record means
 * no: a member who was never asked has not consented.
 */
fun interface MemberConsents {
    /**
     * Whether the latest record of [memberId] for [purpose] grants it. A marketing send names its
     * [channel]; a record with no channel covers every channel.
     */
    fun allows(
        organisationId: UUID,
        memberId: UUID,
        purpose: ConsentPurpose,
        channel: ConsentChannel?,
    ): Boolean
}

/** The consent wordings a society uses now, implemented where tenant settings live. */
fun interface ConsentWordingLookup {
    /** The current wording version of each purpose the tenant stated one for. */
    fun currentWordings(organisationId: UUID): Map<ConsentPurpose, String>
}
