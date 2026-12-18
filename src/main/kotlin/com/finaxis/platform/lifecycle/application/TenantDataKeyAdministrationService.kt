package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.datakeys.DataKeyRotation
import com.finaxis.platform.common.datakeys.KekRewrapResult
import com.finaxis.platform.common.datakeys.TenantDataKeyAuditActions
import com.finaxis.platform.common.datakeys.TenantDataKeyPage
import com.finaxis.platform.common.datakeys.TenantDataKeyPermissions
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.PlatformCaller
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The platform's administration of tenant data keys (#505, ADR 0060 W6): lists a tenant's
 * versions, rotates its key, destroys a retired version and re-wraps live keys under the current
 * key-encryption key. It is the only caller of [TenantDataKeyService]'s rotate, destroy and
 * re-wrap (`TenantDataKeyAdministrationRuleTests`).
 *
 * Each method checks its platform permission first, in the platform organisation, through
 * [PermissionGuard]. A tenant route then refuses the reserved `PLATFORM` organisation before any
 * key is read or changed, recorded `DENIED`. The caller is always a person: the platform caller is
 * resolved from the request, and [TenantDataKeyService] refuses a system actor again. A missing
 * tenant or version is a 404 from the key service, after the permission check, so a caller without
 * the permission learns nothing about which tenants exist.
 */
@Service
class TenantDataKeyAdministrationService(
    private val permissionGuard: PermissionGuard,
    private val auditService: AuditService,
    private val dataKeys: TenantDataKeyService,
) {
    /** One bounded page of a tenant's key versions, newest first, with no key material. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        organisationId: UUID,
        caller: PlatformCaller,
        page: Int,
        size: Int,
    ): TenantDataKeyPage {
        permissionGuard.requirePlatformPermission(caller.actorId, TenantDataKeyPermissions.VIEW)
        auditService.requireNotPlatformOrganisation(
            organisationId,
            TenantDataKeyAuditActions.VIEW,
            caller.actorId,
        )
        return dataKeys.list(organisationId, page, size)
    }

    /** Retires the tenant's active key and creates the next version; a re-key is then queued. */
    @Transactional
    fun rotate(
        organisationId: UUID,
        caller: PlatformCaller,
        reason: String,
    ): DataKeyRotation {
        permissionGuard.requirePlatformPermission(caller.actorId, TenantDataKeyPermissions.ROTATE)
        auditService.requireNotPlatformOrganisation(
            organisationId,
            TenantDataKeyAuditActions.ROTATE,
            caller.actorId,
        )
        return dataKeys.rotate(organisationId, caller.actorId, reason)
    }

    /** Destroys a retired version once no ciphertext remains under it (409 otherwise). */
    @Transactional
    fun destroy(
        organisationId: UUID,
        keyVersion: Int,
        caller: PlatformCaller,
        reason: String,
    ) {
        permissionGuard.requirePlatformPermission(caller.actorId, TenantDataKeyPermissions.ROTATE)
        auditService.requireNotPlatformOrganisation(
            organisationId,
            TenantDataKeyAuditActions.DESTROY,
            caller.actorId,
        )
        dataKeys.destroy(organisationId, keyVersion, caller.actorId, reason)
    }

    /** Re-wraps one bounded batch of live keys under the current key-encryption key. */
    @Transactional
    fun rewrap(
        caller: PlatformCaller,
        reason: String,
    ): KekRewrapResult {
        permissionGuard.requirePlatformPermission(caller.actorId, TenantDataKeyPermissions.ROTATE)
        return dataKeys.rewrapUnderCurrentKek(caller.actorId, reason)
    }
}
