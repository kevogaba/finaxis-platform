package com.finaxis.platform.shares.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads the declared switch of each act (ADR 0066). */
@Component
class TenantShareApprovalControls(
    private val switches: MakerCheckerSwitches,
    private val declared: List<ShareApprovalSwitch>,
) : ShareApprovalControls {
    override fun requiresSecondPerson(
        organisationId: UUID,
        act: ShareApprovalAct,
    ): Boolean = switches.requiresSecondPerson(organisationId, declared.single { it.act == act })
}
