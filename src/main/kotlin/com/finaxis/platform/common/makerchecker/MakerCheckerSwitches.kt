package com.finaxis.platform.common.makerchecker

import java.util.UUID

/** Reads a tenant's maker-checker switches (ADR 0066). `lifecycle` implements it. */
interface MakerCheckerSwitches {
    /**
     * Whether [organisationId] requires a second person for [switch]'s decision: true unless the
     * tenant stores the literal `false`, or, for a switch that is off by default, only while it
     * stores the literal `true`.
     *
     * Call it inside the deciding act's own write transaction (it refuses to run without one). It
     * holds the organisation row and the stored setting `FOR SHARE` until commit, so a change of
     * the switch waits for the act, and an act that waited reads the committed switch.
     *
     * With the switch off the proposer may decide their own request if they also hold the
     * decision's permission; the flow audits that act `HIGH` as a self-approval. The steps,
     * permissions and state machine never change.
     */
    fun requiresSecondPerson(
        organisationId: UUID,
        switch: MakerCheckerSwitch,
    ): Boolean
}
