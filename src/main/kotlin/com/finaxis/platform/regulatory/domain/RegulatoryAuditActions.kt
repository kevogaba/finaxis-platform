package com.finaxis.platform.regulatory.domain

/**
 * The audit actions the regulatory module emits (#503, ADR 0060 W1; #509).
 *
 * Each act of a pack version is audited through the shared FSM mapping, which derives
 * `regulatory_pack_version.<transition>` from [RegulatoryPackVersionTransition]. These constants
 * name those derived actions, so a reader and a test can refer to them without the string; the
 * audit-coverage registry (`HighRiskOperationAuditCoverageTests`) reaches them through the enum.
 */
object RegulatoryAuditActions {
    /** The action of the `PROPOSE` transition: a pack version was proposed by its maker. */
    const val PACK_VERSION_PROPOSE = "regulatory_pack_version.propose"

    /** The action of the `AMEND` transition: a draft's parameters were replaced. */
    const val PACK_VERSION_AMEND = "regulatory_pack_version.amend"

    /** The action of the `SUBMIT` transition: a draft was submitted for a checker. */
    const val PACK_VERSION_SUBMIT = "regulatory_pack_version.submit"

    /** The action of the `WITHDRAW` transition: a draft was withdrawn by its author. */
    const val PACK_VERSION_WITHDRAW = "regulatory_pack_version.withdraw"

    /** The action of the `RETURN` transition: a checker returned a submitted version. */
    const val PACK_VERSION_RETURN = "regulatory_pack_version.return"

    /** The action of the `REJECT` transition: a checker rejected a submitted version. */
    const val PACK_VERSION_REJECT = "regulatory_pack_version.reject"

    /** The action of the `APPROVE` transition: a pack version was approved by a checker. */
    const val PACK_VERSION_APPROVE = "regulatory_pack_version.approve"

    /** The action of the `SUPERSEDE` transition: an approved version was superseded. */
    const val PACK_VERSION_SUPERSEDE = "regulatory_pack_version.supersede"
}
