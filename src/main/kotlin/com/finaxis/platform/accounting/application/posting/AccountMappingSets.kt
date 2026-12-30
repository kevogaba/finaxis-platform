package com.finaxis.platform.accounting.application.posting

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.PostingSide
import java.time.LocalDate
import java.util.UUID

/**
 * The lines on [side] a product would post: of event [eventCode] and [productClass], through
 * [mappingSetId] when it names one.
 */
data class ProductPosting(
    val eventCode: String,
    val productClass: String?,
    val mappingSetId: UUID?,
    val side: PostingSide,
)

/**
 * The account mapping sets a product module may name in its postings (#518, ADR 0061 R6).
 *
 * A product that posts through a set asks this before it posts, so a set that cannot cover the
 * events it will post is refused at the product's own act rather than at its first posting. It
 * answers from the same rule selection a posting makes ([PostingRulePolicy.select]), so the
 * answer cannot disagree with the posting.
 */
interface AccountMappingSets {
    /**
     * Refuses unless the `APPROVED` set [mappingSetId] maps every role that the rule selected for
     * each of [eventCodes] on [date] names. Every missing role of every event is named in one
     * refusal; no rule at all for an event is refused as `accounting.posting_rule_not_found`.
     */
    fun requireCovers(
        organisationId: UUID,
        mappingSetId: UUID,
        eventCodes: Set<String>,
        productClass: String?,
        date: LocalDate,
    )

    /**
     * The account the `APPROVED` set [mappingSetId] maps [role] to, or null when it maps none. A
     * product asks it where a posting has to draw on one account that something else decided.
     */
    fun accountOf(
        organisationId: UUID,
        mappingSetId: UUID,
        role: AccountRole,
    ): UUID?

    /**
     * Whether the `APPROVED` set [mappingSetId] maps [role] to the tenant's one live account
     * designated [designation]. A product asks it where money that passes through two sets has to
     * clear in one account (ADR 0067 M2).
     */
    fun mapsDesignated(
        organisationId: UUID,
        mappingSetId: UUID,
        role: AccountRole,
        designation: GlAccountDesignation,
    ): Boolean

    /**
     * Whether the `APPROVED` set [mappingSetId] maps [role] to a control account of [kind]. A
     * product whose balances a control account proves asks it, so that they are never posted to
     * the control account of another product, whose proof would then always break (ADR 0068 N2).
     */
    fun mapsControl(
        organisationId: UUID,
        mappingSetId: UUID,
        role: AccountRole,
        kind: ControlSubledgerKind,
    ): Boolean

    /**
     * Whether every line of [posting], made on [date], would be on the tenant's one live account
     * designated [designation], whether the rule names it or a role of the set resolves to it.
     * False when no rule or no set would resolve it. Nothing is posted. A product asks it before
     * it takes money from, or leaves it in, an account another module empties or fills (ADR 0067
     * M16).
     */
    fun postsOnly(
        organisationId: UUID,
        posting: ProductPosting,
        date: LocalDate,
        designation: GlAccountDesignation,
    ): Boolean

    /**
     * Whether every line of [posting], made on [date], would be on the account [glAccountId], as
     * for a designated one. A product asks it where a posting that may not be refused has to draw
     * on an account that an earlier one filled.
     */
    fun postsOnly(
        organisationId: UUID,
        posting: ProductPosting,
        date: LocalDate,
        glAccountId: UUID,
    ): Boolean

    /**
     * The account the posting behind [journalEntryId] used for [role], or null when it named no
     * mapping set or its set maps none. A set never changes once approved, so the answer holds
     * after the set was retired. A product asks it where a later posting has to draw on the very
     * account an earlier one filled.
     */
    fun accountPosted(
        organisationId: UUID,
        journalEntryId: UUID,
        role: AccountRole,
    ): UUID?
}
