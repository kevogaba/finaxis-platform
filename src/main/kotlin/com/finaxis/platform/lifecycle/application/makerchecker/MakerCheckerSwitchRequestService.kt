package com.finaxis.platform.lifecycle.application.makerchecker

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.application.LifecycleErrorCodes
import com.finaxis.platform.lifecycle.application.OrganisationLifecycleProvisioningStore
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.application.TenantSettingDefinitions
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchAuditActions
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchPermissions
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchRequestStatus
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Turns a maker-checker switch off (ADR 0066): one holder of `maker_checker_switch.disable` asks,
 * a second approves or rejects, and only the requester withdraws. This control has no switch of
 * its own and is always on. Turning a switch back on is an ordinary, immediate settings write.
 *
 * The organisation is always the caller's active one. Every act takes the organisation row
 * `FOR NO KEY UPDATE` first, as a settings write of a switch does, so it is serialised with that
 * write and with every approval that reads the switch.
 */
@Service
// Constructor injection of collaborators.
@Suppress("LongParameterList")
class MakerCheckerSwitchRequestService(
    private val permissionGuard: PermissionGuard,
    private val definitions: TenantSettingDefinitions,
    private val settings: OrganisationSettingsStore,
    private val organisations: OrganisationLifecycleProvisioningStore,
    private val requests: MakerCheckerSwitchRequestStore,
    private val record: MakerCheckerSwitchRecorder,
) {
    /** Asks for the switch [settingKey] to be turned off. */
    @Transactional
    fun request(
        caller: TenantCaller,
        settingKey: String,
        reason: String,
    ): MakerCheckerSwitchRequest {
        begin(caller, MakerCheckerSwitchAuditActions.REQUEST)
        requireSwitch(settingKey)
        requireReason(reason)
        requireOn(caller.activeOrganisationId, settingKey)
        val created =
            try {
                requests.insert(
                    caller.activeOrganisationId,
                    settingKey,
                    reason,
                    caller.actorId,
                )
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = LifecycleErrorCodes.MAKER_CHECKER_SWITCH_REQUEST_PENDING,
                    safeDetail = "A request to turn this switch off is already pending.",
                    cause = ex,
                )
            }
        record.act(MakerCheckerSwitchAuditActions.REQUEST, caller.actorId, created)
        return created
    }

    /**
     * Approves a pending request made by another person who still holds the permission, and turns
     * the switch off.
     */
    @Transactional
    fun approve(
        caller: TenantCaller,
        requestId: UUID,
    ): MakerCheckerSwitchRequest {
        val action = MakerCheckerSwitchAuditActions.APPROVE
        val pending = pending(caller, requestId, action)
        requireSecondPerson(action, caller.actorId, pending)
        requireSwitch(pending.settingKey)
        requireRequesterStillHolds(pending)
        requireOn(pending.organisationId, pending.settingKey)
        val approved =
            requests.decide(
                pending,
                MakerCheckerSwitchRequestStatus.APPROVED,
                caller.actorId,
                null,
            )
        val before =
            settings.upsertSetting(
                pending.organisationId,
                pending.settingKey,
                "false",
                "BOOLEAN",
                false,
                caller.actorId,
            )
        record.approved(caller.actorId, approved)
        record.switchedOff(approved, before?.value, caller.actorId)
        return approved
    }

    /** Refuses a pending request made by another person. */
    @Transactional
    fun reject(
        caller: TenantCaller,
        requestId: UUID,
        reason: String,
    ): MakerCheckerSwitchRequest {
        val action = MakerCheckerSwitchAuditActions.REJECT
        val pending = pending(caller, requestId, action)
        requireSecondPerson(action, caller.actorId, pending)
        requireReason(reason)
        val rejected =
            requests.decide(
                pending,
                MakerCheckerSwitchRequestStatus.REJECTED,
                caller.actorId,
                reason,
            )
        record.act(action, caller.actorId, rejected)
        return rejected
    }

    /** Takes back one's own pending request. */
    @Transactional
    fun withdraw(
        caller: TenantCaller,
        requestId: UUID,
    ): MakerCheckerSwitchRequest {
        val action = MakerCheckerSwitchAuditActions.WITHDRAW
        val pending = pending(caller, requestId, action)
        if (pending.requestedBy != caller.actorId) {
            refuse(
                action,
                caller.actorId,
                pending,
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NOT_REQUESTER,
                "Only the requester may withdraw this request.",
            )
        }
        val withdrawn =
            requests.decide(
                pending,
                MakerCheckerSwitchRequestStatus.WITHDRAWN,
                caller.actorId,
                null,
            )
        record.act(action, caller.actorId, withdrawn)
        return withdrawn
    }

    /** A page of the tenant's requests, newest first, under `settings.view`. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        caller: TenantCaller,
        status: MakerCheckerSwitchRequestStatus?,
        page: Int,
        size: Int,
    ): MakerCheckerSwitchRequestPage {
        requireView(caller)
        requireValidPage(page, size)
        return MakerCheckerSwitchRequestPage(
            requests.search(caller.activeOrganisationId, status, page, size),
            requests.count(caller.activeOrganisationId, status),
        )
    }

    /** One request of the tenant, under `settings.view`. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        caller: TenantCaller,
        requestId: UUID,
    ): MakerCheckerSwitchRequest {
        requireView(caller)
        return requests.findById(caller.activeOrganisationId, requestId)
            ?: throw ResourceNotFoundException()
    }

    private fun requireView(caller: TenantCaller) =
        permissionGuard.requirePermission(
            caller.actorId,
            caller.activeOrganisationId,
            MakerCheckerSwitchPermissions.VIEW,
        )

    /** The permission first, then the organisation lock and its state. */
    private fun begin(
        caller: TenantCaller,
        action: String,
    ) {
        record.refusePlatformOrganisation(caller.activeOrganisationId, action, caller.actorId)
        permissionGuard.requireTenantPermission(
            caller.actorId,
            caller.activeOrganisationId,
            MakerCheckerSwitchPermissions.DISABLE,
        )
        organisations.lockOrganisation(caller.activeOrganisationId)
        val state = organisations.lifecycleState(caller.activeOrganisationId)
        if (state != OrganisationLifecycleState.ACTIVE) throw ConflictException()
    }

    private fun pending(
        caller: TenantCaller,
        requestId: UUID,
        action: String,
    ): MakerCheckerSwitchRequest {
        begin(caller, action)
        val found =
            requests.lockById(caller.activeOrganisationId, requestId)
                ?: throw ResourceNotFoundException()
        if (found.status != MakerCheckerSwitchRequestStatus.PENDING) {
            throw ConflictException(
                code = LifecycleErrorCodes.MAKER_CHECKER_SWITCH_REQUEST_NOT_PENDING,
                safeDetail = "The request is not pending.",
            )
        }
        return found
    }

    private fun requireSwitch(settingKey: String) {
        if (definitions.definition(settingKey)?.guardedSwitch != true) {
            throw InvalidOperationException(
                code = LifecycleErrorCodes.MAKER_CHECKER_SWITCH_UNKNOWN,
                safeDetail = "The setting is not a maker-checker switch.",
            )
        }
    }

    private fun requireOn(
        organisationId: UUID,
        settingKey: String,
    ) {
        val stored = settings.lockedCurrentSetting(organisationId, settingKey)?.value
        if (!definitions.require(settingKey).isOn(stored)) {
            throw ConflictException(
                code = LifecycleErrorCodes.MAKER_CHECKER_SWITCH_ALREADY_OFF,
                safeDetail = "The switch is already off.",
            )
        }
    }

    private fun requireSecondPerson(
        action: String,
        actorId: UUID,
        pending: MakerCheckerSwitchRequest,
    ) {
        if (pending.requestedBy == actorId) {
            refuse(
                action,
                actorId,
                pending,
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_SELF_DECISION,
                "The requester may not decide this request.",
            )
        }
    }

    /** Both people must hold the permission when the switch goes off, not only when asked. */
    private fun requireRequesterStillHolds(pending: MakerCheckerSwitchRequest) {
        try {
            permissionGuard.requireTenantPermission(
                pending.requestedBy,
                pending.organisationId,
                MakerCheckerSwitchPermissions.DISABLE,
            )
        } catch (ex: ForbiddenOperationException) {
            throw ConflictException(
                code = LifecycleErrorCodes.MAKER_CHECKER_SWITCH_REQUEST_STALE,
                safeDetail =
                    "The requester no longer holds the permission. Reject the request and ask " +
                        "again.",
                cause = ex,
            )
        }
    }

    private fun refuse(
        action: String,
        actorId: UUID,
        pending: MakerCheckerSwitchRequest,
        code: String,
        detail: String,
    ): Nothing {
        record.refused(action, actorId, pending, code)
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private fun requireReason(reason: String) {
        val length = reason.codePointCount(0, reason.length)
        if (reason.isBlank() || length > MAXIMUM_REASON_LENGTH) {
            throw InvalidOperationException(
                safeDetail = "A reason of 1 to 500 characters is required.",
            )
        }
    }

    private companion object {
        const val MAXIMUM_REASON_LENGTH = 500
    }
}
