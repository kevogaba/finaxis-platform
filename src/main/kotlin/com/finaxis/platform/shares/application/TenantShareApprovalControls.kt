package com.finaxis.platform.shares.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.shares.ShareReversalControls
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Reads the declared switch of each act, and for a reversal the setting that is off until a tenant
 * switches it on ([ShareReversalControls]).
 */
@Component
class TenantShareApprovalControls(
    private val switches: MakerCheckerSwitches,
    private val declared: List<ShareApprovalSwitch>,
    private val reversals: ShareReversalControls,
) : ShareApprovalControls {
    override fun requiresSecondPerson(
        organisationId: UUID,
        act: ShareApprovalAct,
    ): Boolean =
        if (act == ShareApprovalAct.MOVEMENT_REVERSAL) {
            reversals.requiresSecondPerson(organisationId)
        } else {
            switches.requiresSecondPerson(organisationId, declared.single { it.act == act })
        }
}
