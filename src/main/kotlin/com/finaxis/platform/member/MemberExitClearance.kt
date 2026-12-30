package com.finaxis.platform.member

import java.time.LocalDate
import java.util.UUID

/** The exit a product is asked about: ids, its kind and its dates, no personal data. */
data class MemberExitFacts(
    val organisationId: UUID,
    val memberId: UUID,
    val exitId: UUID,
    val homeBranchId: UUID,
    val kind: MemberExitKind,
    val effectiveOn: LocalDate,
    /** When the member gave notice, or the society was told. */
    val noticeGivenOn: LocalDate,
)

/**
 * What a product has to say about a member leaving (ADR 0062 D11, W5). Each product that holds
 * something of a member implements it; with none, clearance passes. Codes are lower-case, of
 * letters, digits, `_` and `.`, and never an amount or text.
 */
interface MemberExitClearance {
    /** The product's code; unique among the providers. */
    val product: String

    /**
     * Why this product cannot let the member go yet, as reason codes; empty when it can. It is
     * asked on every read of an open exit and again, under the member's lock, at completion, and it
     * writes nothing.
     */
    fun blockers(exit: MemberExitFacts): Set<String>

    /**
     * The day by which the law wants what the product holds back with the member, or null when it
     * holds nothing or no law says. A late exit still completes; the day is only shown.
     */
    fun dueOn(exit: MemberExitFacts): LocalDate? = null

    /**
     * Settles what the product still holds (a refund, a closure), inside the completion's
     * `SERIALIZABLE` transaction, after every provider reported no blocker and before the member is
     * `EXITED`. Declare it `@Transactional(propagation = MANDATORY)`; a failure rolls the whole
     * completion back. [actorId] is who completes the exit.
     */
    fun settle(
        exit: MemberExitFacts,
        actorId: UUID,
    )
}
