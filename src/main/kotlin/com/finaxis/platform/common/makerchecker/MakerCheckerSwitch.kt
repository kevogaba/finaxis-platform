package com.finaxis.platform.common.makerchecker

/**
 * One flow's own maker-checker switch (ADR 0066): the tenant setting [key], on unless the tenant
 * stores the literal `false`, and turned off only by a request a second person approves.
 *
 * A flow declares its switch as a bean, `@Component class XSwitch : MakerCheckerSwitch(...)`,
 * which adds it to the tenant settings catalogue, and passes that bean to
 * [MakerCheckerSwitches.requiresSecondPerson]. One switch governs one decision; never share one.
 */
open class MakerCheckerSwitch(
    /** The setting key, `require_maker_checker_for_<decision>`. */
    val key: String,
    /** The short name a settings screen shows. */
    val label: String,
    /** What the second person guards, as a settings screen shows it. */
    val description: String,
) {
    init {
        require(KEY_PATTERN.matches(key)) {
            "A maker-checker switch key is require_maker_checker_for_<decision>: $key"
        }
    }

    private companion object {
        val KEY_PATTERN = Regex("require_maker_checker_for_[a-z0-9_]{1,60}")
    }
}
