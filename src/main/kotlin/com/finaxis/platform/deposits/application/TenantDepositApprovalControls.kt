package com.finaxis.platform.deposits.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads the declared switch of each act (ADR 0066). */
@Component
class TenantDepositApprovalControls(
    private val switches: MakerCheckerSwitches,
    private val declared: List<DepositApprovalSwitch>,
) : DepositApprovalControls {
    override fun requiresSecondPerson(
        organisationId: UUID,
        act: DepositApprovalAct,
    ): Boolean = switches.requiresSecondPerson(organisationId, declared.single { it.act == act })
}
