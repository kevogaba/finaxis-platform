package com.finaxis.platform.member.application.imports

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** The switch of the decision on a legacy member import (ADR 0066). */
@Component
class MemberImportSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_member_import",
        label = "Require a second person to decide on a member import",
        description =
            "When on, whoever uploaded a legacy member file cannot approve or reject it.",
    )

/** Whether a tenant keeps the second person on a member import's decision. */
@Component
class MemberImportSecondPerson(
    private val switches: MakerCheckerSwitches,
    private val importSwitch: MemberImportSwitch,
) {
    /** Call inside the deciding act's write transaction (see [MakerCheckerSwitches]). */
    fun requiredBy(organisationId: UUID): Boolean =
        switches.requiresSecondPerson(organisationId, importSwitch)
}
