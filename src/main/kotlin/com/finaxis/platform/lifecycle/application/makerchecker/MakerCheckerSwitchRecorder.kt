package com.finaxis.platform.lifecycle.application.makerchecker

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.lifecycle.application.requireNotPlatformOrganisation
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchAuditActions
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The records of the switch requests (ADR 0065): one `HIGH` audit row per act, holding the setting
 * key and the status and never a reason, and, for the approval, the settings audit row and the
 * configuration change a settings write makes.
 */
@Component
class MakerCheckerSwitchRecorder(
    private val auditService: AuditService,
    private val configurationChanges: ConfigurationChangeRecorder,
) {
    /** Refuses the `PLATFORM` organisation, audited, as the settings writes do. */
    fun refusePlatformOrganisation(
        organisationId: UUID,
        action: String,
        actorId: UUID,
    ) = auditService.requireNotPlatformOrganisation(organisationId, action, actorId)

    /** Records one act in the act's own transaction. */
    fun act(
        action: String,
        actorId: UUID,
        request: MakerCheckerSwitchRequest,
    ) {
        auditService.record(command(action, actorId, request))
    }

    /**
     * Records the approval, the act `maker_checker_switch.disable` guards. It is named here, beside
     * the audit service, so the high-risk audit coverage rule can see that it is written.
     */
    fun approved(
        actorId: UUID,
        request: MakerCheckerSwitchRequest,
    ) = act(MakerCheckerSwitchAuditActions.APPROVE, actorId, request)

    /** Records a refused act as `DENIED`, in its own transaction so the rollback keeps it. */
    fun refused(
        action: String,
        actorId: UUID,
        request: MakerCheckerSwitchRequest,
        code: String,
    ) {
        auditService.recordIndependently(
            command(action, actorId, request)
                .copy(outcome = AuditOutcome.DENIED, reason = code),
        )
    }

    /** Records the setting's change itself: the requester made it and [approvedBy] approved it. */
    fun switchedOff(
        request: MakerCheckerSwitchRequest,
        before: String?,
        approvedBy: UUID,
    ) {
        auditService.recordSettingsChange(
            actorId = approvedBy,
            tenantId = request.organisationId,
            resourceId = request.settingKey,
            before = mapOf(request.settingKey to before),
            after = mapOf(request.settingKey to OFF),
            severity = AuditSeverity.HIGH,
        )
        val column =
            if (before == null) {
                ColumnChange.added(request.settingKey, OFF, false)
            } else {
                ColumnChange.diff(request.settingKey, before, OFF, false)
            } ?: return
        configurationChanges.record(
            ConfigurationChange(
                organisationId = request.organisationId,
                actorId = request.requestedBy,
                module = "lifecycle",
                entityType = "TENANT_SETTING",
                entityId = request.organisationId,
                tableAffected = "organisation_setting",
                columns = listOf(column),
                approvedBy = approvedBy,
            ),
        )
    }

    private companion object {
        const val OFF = "false"
    }

    private fun command(
        action: String,
        actorId: UUID,
        request: MakerCheckerSwitchRequest,
    ) = AuditCommand(
        actorType = "USER",
        actorId = actorId.toString(),
        tenantId = request.organisationId.toString(),
        action = action,
        resourceType = MakerCheckerSwitchAuditActions.RESOURCE,
        resourceId = request.id.toString(),
        outcome = AuditOutcome.SUCCESS,
        severity = AuditSeverity.HIGH,
        metadata = mapOf("settingKey" to request.settingKey, "status" to request.status.name),
    )
}
