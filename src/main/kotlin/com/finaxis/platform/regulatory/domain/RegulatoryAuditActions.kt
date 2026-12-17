package com.finaxis.platform.regulatory.domain

/**
 * The audit actions the regulatory module names (#503; ADR 0060 W1).
 *
 * These constants name only the actions of the `PROPOSE` and `APPROVE` transitions of
 * `REGULATORY_PACK_VERSION`, the two HIGH codes `V59` seeds. The remaining transitions' actions
 * (`regulatory_pack_version.<transition>`, derived by the shared FSM audit mapping) are wired in
 * #509, together with mapping the permissions to transitions. Until #509 wires them, the
 * audit-coverage registry (`HighRiskOperationAuditCoverageTests`) records both codes as pending
 * enforcement, and its ceiling is the honest count of that exception.
 */
object RegulatoryAuditActions {
    /** The action of the `PROPOSE` transition: a pack version was proposed by its maker. */
    const val PACK_VERSION_PROPOSE = "regulatory_pack_version.propose"

    /** The action of the `APPROVE` transition: a pack version was approved by a checker. */
    const val PACK_VERSION_APPROVE = "regulatory_pack_version.approve"
}
