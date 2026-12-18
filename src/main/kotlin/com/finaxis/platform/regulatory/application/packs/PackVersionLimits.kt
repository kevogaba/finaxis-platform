package com.finaxis.platform.regulatory.application.packs

/**
 * The size bounds of a pack version (#509, ADR 0060 decisions F and the reason and summary rules
 * of E). They are application policy, not properties: a version is a rule set, and its bounds are
 * part of what a checker approves.
 */
object PackVersionLimits {
    /** The most parameters one version may carry (closes #506's open item 4 at this layer). */
    const val MAX_PARAMETERS = 100

    /** The longest reason a return, rejection or withdrawal may carry, in code points. */
    const val MAX_REASON = 500

    /** The longest change summary a version may carry, in code points. */
    const val MAX_SUMMARY = 2000
}
