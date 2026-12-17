package com.finaxis.platform.common.audit

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.web.api.InvalidPageRequestException
import com.finaxis.platform.common.web.api.requireValidPage
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Read side of the configuration change log (#504, ADR 0060 D9). The caller must hold
 * `config_change.view` in the filter's organisation; the check runs first, so a refusal names the
 * code and reads nothing. The filter is then validated (400, naming the parameter) before the
 * store is queried, and every query is scoped to that organisation.
 */
@Service
class ConfigurationChangeQueryService(
    private val queries: ConfigurationChangeQueries,
    private val permissionGuard: AuditPermissionGuard,
) {
    /** Returns one bounded page of the filter's organisation's change log, newest first. */
    @GatedRead
    fun search(
        filter: ConfigurationChangeFilter,
        actorId: UUID,
    ): ConfigurationChangePage {
        permissionGuard.requireTenantPermission(actorId, filter.organisationId, VIEW_PERMISSION)
        requireValidPage(filter.page, filter.size)
        requireValidWindow(filter)
        filter.entityType?.let(::requireIdentifier)
        return queries.search(filter)
    }

    private fun requireValidWindow(filter: ConfigurationChangeFilter) {
        val from = filter.occurredFrom
        val to = filter.occurredTo
        if (from != null && to != null && to.isBefore(from)) {
            throw InvalidPageRequestException("occurred_to", "Must not be before occurred_from.")
        }
    }

    private fun requireIdentifier(entityType: String) {
        if (!IDENTIFIER.matches(entityType)) {
            throw InvalidPageRequestException("entity_type", "Must be an identifier.")
        }
    }

    /** The permission and the identifier rule of the configuration change log's reads. */
    companion object {
        /** The permission that reads the change log (`config_change.view`, ADR 0060). */
        const val VIEW_PERMISSION = "config_change.view"

        private val IDENTIFIER = Regex("^[A-Za-z][A-Za-z0-9_.]{0,127}$")
    }
}
