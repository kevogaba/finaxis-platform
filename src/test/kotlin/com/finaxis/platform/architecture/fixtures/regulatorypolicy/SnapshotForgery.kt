package com.finaxis.platform.architecture.fixtures.regulatorypolicy

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import java.time.LocalDate

/**
 * A planted violation of `RegulatoryPolicyBoundaryRuleTests`: it constructs a [PolicySnapshot]
 * itself, which only `PolicySnapshots.of` may do (ADR 0060 decision C). The rule must name this
 * class.
 */
internal object SnapshotForgery {
    /** A snapshot built without the decoder, so its values were never checked. */
    fun forge(): PolicySnapshot =
        PolicySnapshot(uuidV7(), uuidV7(), 1, LocalDate.of(2050, 1, 1), emptyMap())
}
