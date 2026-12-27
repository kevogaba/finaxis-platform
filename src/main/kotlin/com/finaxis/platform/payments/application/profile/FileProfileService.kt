package com.finaxis.platform.payments.application.profile

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentChangeRecorder
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentCode
import com.finaxis.platform.payments.application.requirePaymentName
import com.finaxis.platform.payments.domain.FileKind
import com.finaxis.platform.payments.domain.FileLayoutRules
import com.finaxis.platform.payments.domain.FileProfileStatus
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The layouts of the files a tenant reads and writes (#568, ADR 0067 M9). A profile needs no
 * second person: it moves no money, and what a file says is checked again where it is used. It is
 * never edited, so an imported file always names the layout that read it. Every method checks its
 * permission first, tenant-wide.
 */
@Service
class FileProfileService(
    private val guard: PaymentPermissionGuard,
    private val profiles: FileProfileStore,
    private val changes: PaymentChangeRecorder,
) {
    /** Creates a profile, whose layout must be able to read or write its kind of file. */
    @Transactional
    fun create(
        actor: PaymentActor,
        profile: NewFileProfile,
    ): FileProfile {
        require(actor, PaymentPermissions.PROFILE_MANAGE)
        requirePaymentCode(profile.code)
        requirePaymentName(profile.name)
        FileLayoutRules.problem(profile.kind, profile.format, profile.layout)?.let {
            invalid(PaymentErrors.PROFILE_LAYOUT_INVALID, it)
        }
        val created =
            try {
                profiles.insert(actor.organisationId, profile, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = PaymentErrors.PROFILE_CODE_TAKEN,
                    safeDetail = "A file profile with this code already exists.",
                    cause = ex,
                )
            }
        changes.profileCreated(actor.actorId, created)
        return created
    }

    /** Retires an active profile that no pending or approved settlement account uses. */
    @Transactional
    fun retire(
        actor: PaymentActor,
        profileId: UUID,
    ): FileProfile {
        require(actor, PaymentPermissions.PROFILE_MANAGE)
        val profile =
            profiles.find(actor.organisationId, profileId, ProfileLock.UPDATE)
                ?: throw ResourceNotFoundException()
        if (profile.status == FileProfileStatus.RETIRED) {
            conflict(PaymentErrors.PROFILE_RETIRED, "The file profile is already retired.")
        }
        if (profiles.isInUse(actor.organisationId, profileId)) {
            conflict(PaymentErrors.PROFILE_IN_USE, "A settlement account uses this file profile.")
        }
        val retired = profiles.retire(profile, actor.actorId)
        changes.profileRetired(actor.actorId, retired)
        return retired
    }

    /** One profile of any status; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: PaymentActor,
        profileId: UUID,
    ): FileProfile {
        require(actor, PaymentPermissions.SETTLEMENT_VIEW)
        return profiles.find(actor.organisationId, profileId) ?: throw ResourceNotFoundException()
    }

    /** A page of the tenant's profiles by code. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: PaymentActor,
        kind: FileKind?,
        status: FileProfileStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<FileProfile> {
        require(actor, PaymentPermissions.SETTLEMENT_VIEW)
        requireValidPage(page, size)
        return profiles.list(actor.organisationId, kind, status, page, size)
    }

    private fun require(
        actor: PaymentActor,
        permission: String,
    ) {
        guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
    }
}
