package com.finaxis.platform.member.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** The switch of the identity checks of imported members (ADR 0065). */
@Component
class MemberImportVerificationSwitch :
    MakerCheckerSwitch(
        key = "require_maker_checker_for_member_import_verification",
        label = "Require a second person to verify imported members",
        description =
            "When on, whoever uploaded or approved a legacy member import cannot verify the " +
                "identity numbers of the members it brought in.",
    )

/** Whether a tenant keeps the importers away from the checks of what they imported. */
@Component
class MemberImportVerificationSecondPerson(
    private val switches: MakerCheckerSwitches,
    private val verificationSwitch: MemberImportVerificationSwitch,
) {
    /** Call inside the check's write transaction (see [MakerCheckerSwitches]). */
    fun requiredBy(organisationId: UUID): Boolean =
        switches.requiresSecondPerson(organisationId, verificationSwitch)
}
