package com.finaxis.platform.member.application.employer

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.member.domain.EmployerStatus
import com.finaxis.platform.member.domain.FreeText
import com.finaxis.platform.member.domain.IdentifierNormalisation
import org.springframework.stereotype.Component

/** The rules a proposal and its decisions share (#540). */
@Component
class EmployerChecks(
    private val store: EmployerStore,
) {
    /** Locks the employer `FOR UPDATE` (404 when not this tenant's) and requires its version. */
    fun lock(target: EmployerTarget): Employer {
        val employer =
            store.find(target.actor.organisationId, target.employerId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (employer.rowVersion != target.rowVersion) {
            throw ConflictException(
                code = EmployerErrors.STALE,
                safeDetail = "The employer changed since it was read.",
            )
        }
        return employer
    }

    /** Refuses while a registration or change awaits its second person. */
    fun requireNothingPending(employer: Employer) {
        if (employer.pending != null) {
            throw ConflictException(
                code = EmployerErrors.CHANGE_PENDING,
                safeDetail = "A change of this employer already awaits a decision.",
            )
        }
    }

    /** Refuses unless the employer is in one of [statuses]. */
    fun requireStatus(
        employer: Employer,
        vararg statuses: EmployerStatus,
    ) {
        if (employer.status !in statuses) {
            throw ConflictException(
                code = EmployerErrors.NOT_CHANGEABLE,
                safeDetail = "The employer's status does not allow this.",
            )
        }
    }

    /** The canonical code, which is what is stored and compared. */
    fun code(raw: String): String = reference(raw, "code")

    /** The trimmed name, 1 to 200 characters. */
    fun name(raw: String): String {
        val value = FreeText.trim(raw)
        if (value.isEmpty() || length(value) > MAX_NAME || !FreeText.isClean(value)) {
            invalid("The name must be 1 to $MAX_NAME visible characters.")
        }
        return value
    }

    /** The canonical check-off code; blank means none. */
    fun checkOffCode(raw: String?): String? =
        raw?.takeUnless { it.all(FreeText::isBlank) }?.let { reference(it, "check-off code") }

    /** The trimmed text a list is searched by; blank means none. */
    fun query(raw: String?): String? {
        val value = FreeText.trim(raw.orEmpty())
        if (length(value) > MAX_NAME || !FreeText.isClean(value)) {
            invalid("The search text must be at most $MAX_NAME visible characters.")
        }
        return value.ifEmpty { null }
    }

    /** The trimmed reason of a rejection, which is required, 1 to 500 characters. */
    fun reason(raw: String?): String {
        val value = FreeText.trim(raw.orEmpty())
        if (value.isEmpty()) {
            throw InvalidOperationException(
                code = EmployerErrors.REASON_REQUIRED,
                safeDetail = "A reason is required.",
            )
        }
        if (length(value) > MAX_REASON) {
            throw InvalidOperationException(
                code = EmployerErrors.REASON_TOO_LONG,
                safeDetail = "The reason is longer than $MAX_REASON characters.",
            )
        }
        if (!FreeText.isClean(value)) invalid("The reason holds characters that are not allowed.")
        return value
    }

    private fun reference(
        raw: String,
        field: String,
    ): String =
        IdentifierNormalisation.shortReference(raw)
            ?: invalid("The $field must be 1 to 40 of A-Z, 0-9, '/', '.' and '-'.")

    private fun length(value: String): Int = value.codePointCount(0, value.length)

    private fun invalid(detail: String): Nothing =
        throw InvalidOperationException(code = EmployerErrors.VALUE_INVALID, safeDetail = detail)

    private companion object {
        const val MAX_NAME = 200
        const val MAX_REASON = 500
    }
}
