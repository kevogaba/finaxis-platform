package com.finaxis.platform.lending.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads the declared switch of each act (ADR 0066). */
@Component
class TenantLendingApprovalControls(
    private val switches: MakerCheckerSwitches,
    private val declared: List<LendingApprovalSwitch>,
) : LendingApprovalControls {
    override fun requiresSecondPerson(
        organisationId: UUID,
        act: LendingApprovalAct,
    ): Boolean = switches.requiresSecondPerson(organisationId, declared.single { it.act == act })
}
