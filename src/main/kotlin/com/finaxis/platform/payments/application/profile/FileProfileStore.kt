package com.finaxis.platform.payments.application.profile

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.domain.FileFormat
import com.finaxis.platform.payments.domain.FileKind
import com.finaxis.platform.payments.domain.FileLayout
import com.finaxis.platform.payments.domain.FileProfileStatus
import java.time.Instant
import java.util.UUID

/** A file profile to create; [layout] exactly for a `CSV` one. */
data class NewFileProfile(
    val code: String,
    val name: String,
    val kind: FileKind,
    val format: FileFormat,
    val layout: FileLayout?,
)

/** A stored file profile (`V113`); it never changes but for its [status]. */
data class FileProfile(
    val id: UUID,
    val organisationId: UUID,
    val code: String,
    val name: String,
    val kind: FileKind,
    val format: FileFormat,
    val layout: FileLayout?,
    val status: FileProfileStatus,
    val createdAt: Instant,
    val rowVersion: Long,
)

/** How long a file profile's row is held when it is read. */
enum class ProfileLock {
    /** Not held. */
    NONE,

    /** `FOR SHARE`: it cannot be retired until the transaction ends. */
    SHARE,

    /** `FOR UPDATE`: nothing can choose it until the transaction ends. */
    UPDATE,
}

/** Stores the file profiles of a tenant. */
interface FileProfileStore {
    /**
     * Inserts an `ACTIVE` profile.
     *
     * @throws org.springframework.dao.DuplicateKeyException when the tenant has one of this code
     */
    fun insert(
        organisationId: UUID,
        profile: NewFileProfile,
        actorId: UUID,
    ): FileProfile

    /** One profile of the tenant, whatever its status. */
    fun find(
        organisationId: UUID,
        id: UUID,
        lock: ProfileLock = ProfileLock.NONE,
    ): FileProfile?

    /** A page of the tenant's profiles by code, of one [kind] and [status] when given. */
    fun list(
        organisationId: UUID,
        kind: FileKind?,
        status: FileProfileStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<FileProfile>

    /** Whether a pending or approved settlement account names the profile. */
    fun isInUse(
        organisationId: UUID,
        id: UUID,
    ): Boolean

    /** Retires the locked, active profile and returns it. */
    fun retire(
        profile: FileProfile,
        actorId: UUID,
    ): FileProfile
}
