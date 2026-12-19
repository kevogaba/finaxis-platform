package com.finaxis.platform.regulatory.domain

/**
 * The permission codes of the regulatory module, seeded by `V59` (#503; ADR 0060; ERD
 * "Permissions: the `42000000-…` block", ids `…001` to `…003`).
 *
 * All three are `PLATFORM` scope and held by `PLATFORM_SUPER_ADMIN` only: a pack is global
 * platform reference data (ADR 0060 D1). The two mutations require [PACK_VIEW] under the
 * catalogue's view rule (ADR 0030), so a checker never holds a mutation without its view.
 */
object RegulatoryPermissions {
    /** Reads the packs, their versions, parameters and transition history (`LOW`, `VIEW`). */
    const val PACK_VIEW = "regulatory_pack.view"

    /** Proposes, amends, submits and withdraws a pack version (`HIGH`, `MUTATION`). */
    const val PACK_PROPOSE = "regulatory_pack.propose"

    /** Approves, returns or rejects a pack version another platform person submitted (`HIGH`). */
    const val PACK_APPROVE = "regulatory_pack.approve"

    /**
     * Reads a tenant's regulatory profile: its bound pack and the parameters in force (`LOW`,
     * `VIEW`, `TENANT` scope, ADR 0060 W3, W7). The one tenant-scoped code of the module.
     */
    const val POLICY_VIEW = "regulatory_policy.view"

    /** Requests a tenant's binding to a pack, or a future-dated change (`HIGH`, `PLATFORM`). */
    const val BINDING_REQUEST = "regulatory_binding.request"

    /** Approves or rejects a binding request another platform person made (`HIGH`, `PLATFORM`). */
    const val BINDING_APPROVE = "regulatory_binding.approve"

    /**
     * The pack codes `V59` seeds (#503). The binding codes of `V65` (#512) are not in this set:
     * they are reached by their own constants, and a test names them beside it.
     */
    val ALL: Set<String> = setOf(PACK_VIEW, PACK_PROPOSE, PACK_APPROVE)
}
