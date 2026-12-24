package com.finaxis.platform.notifications.application.template

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import java.time.LocalDate
import java.util.UUID

/** The language of a tenant with no pack binding, and the last resort of every resolution. */
internal const val LAST_RESORT_LANGUAGE = "en"

/**
 * The tenant's policy on [date], or null when it has no pack binding in force. Every other refusal
 * is rethrown.
 */
internal fun RegulatoryPolicy.boundSnapshot(
    organisationId: UUID,
    date: LocalDate,
): PolicySnapshot? =
    try {
        forTenant(organisationId, date)
    } catch (refusal: ConflictException) {
        if (refusal.code != RegulatoryPolicyErrors.BINDING_MISSING) throw refusal
        null
    }
