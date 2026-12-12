package com.finaxis.platform.accounting.application.rules

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The posting-rule catalogue as an operator reads it: the rules of a tenant and the versions of
 * one rule (#52, ADR 0051).
 *
 * Every read is permission-gated (`posting_rule.view`, asked before any port), tenant-scoped and
 * **bounded**: a keyset page whose size is capped by `finaxis.pagination.max-page-size`, as the
 * chart of accounts pages (accounting forbids OFFSET). Rules cursor on their code and versions on
 * their number, both unique in their scope and public, so neither cursor is sealed. The statements
 * ride `idx_posting_rule_event`, the unique code index and the rule's unique version index, so no
 * migration is needed. A page size outside the bounds is a 400 `invalid_parameter`, never a 500.
 *
 * Reads of one version and its legs are a single `REPEATABLE_READ` snapshot, so a concurrent
 * amendment cannot tear them apart.
 */
@Service
class PostingRuleQueryService(
    private val rules: PostingRuleStore,
    private val permissions: AccountingPermissionGuard,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
) {
    /** One keyset page of the tenant's rules in code order, optionally only one event's. */
    @Transactional(readOnly = true)
    @GatedRead
    fun listRules(query: ListPostingRulesQuery): PostingRulePage<PostingRule> {
        requireView(query.actorId, query.organisationId)
        val size = requirePageSize(query.pageSize)
        val items =
            rules.listRules(
                query.organisationId,
                query.eventCode,
                query.afterCode,
                size,
            )
        return PostingRulePage(items, nextCursor(items, size) { it.code }, size)
    }

    /** One rule of the tenant, or a 404. */
    @Transactional(readOnly = true)
    @GatedRead
    fun getRule(
        organisationId: UUID,
        ruleId: UUID,
        actorId: UUID,
    ): PostingRule {
        requireView(actorId, organisationId)
        return rules.findRule(organisationId, ruleId) ?: throw ruleNotFound()
    }

    /**
     * One keyset page of a rule's versions, newest first. A rule that does not exist is a 404 and
     * not an empty page, so a mistyped id is told apart from a rule with no version yet.
     */
    @Transactional(readOnly = true)
    @GatedRead
    fun listVersions(query: ListPostingRuleVersionsQuery): PostingRulePage<PostingRuleVersion> {
        requireView(query.actorId, query.organisationId)
        val size = requirePageSize(query.pageSize)
        rules.findRule(query.organisationId, query.ruleId) ?: throw ruleNotFound()
        val items =
            rules.listVersions(
                query.organisationId,
                query.ruleId,
                query.beforeVersionNumber,
                size,
            )
        return PostingRulePage(items, nextCursor(items, size) { it.versionNumber.toString() }, size)
    }

    /**
     * One version with its legs, read in one `REPEATABLE_READ` snapshot. Every read-back after a
     * mutation uses it too, so the legs always belong to the version row beside them.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun getVersionWithLegs(
        organisationId: UUID,
        versionId: UUID,
        actorId: UUID,
    ): PostingRuleVersionDetail {
        requireView(actorId, organisationId)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading a posting-rule version",
        )
        val version =
            rules.findVersion(organisationId, versionId)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.POSTING_RULE_VERSION_NOT_FOUND,
                    safeDetail = "The posting-rule version does not exist.",
                )
        return PostingRuleVersionDetail(version, rules.findLegs(organisationId, versionId))
    }

    /** The cursor is null on a short page, so a caller looping until null terminates. */
    private fun <T> nextCursor(
        items: List<T>,
        size: Int,
        key: (T) -> String,
    ): String? = if (items.size < size) null else key(items.last())

    private fun requireView(
        actorId: UUID,
        organisationId: UUID,
    ) = permissions.requireTenantPermission(
        actorId,
        organisationId,
        AccountingPermissions.POSTING_RULE_VIEW,
    )

    private fun requirePageSize(pageSize: Int?): Int {
        val size = pageSize ?: pagination.defaultPageSize
        if (size < 1 || size > pagination.maxPageSize) {
            throw InvalidRequestException(
                code = "invalid_parameter",
                safeDetail = "The page size must be between 1 and ${pagination.maxPageSize}.",
            )
        }
        return size
    }

    private fun ruleNotFound() =
        ResourceNotFoundException(
            code = PostingErrorCodes.POSTING_RULE_NOT_FOUND,
            safeDetail = "The posting rule does not exist.",
        )
}

/**
 * A request for one keyset page of rules, optionally of one event: the rules whose code sorts
 * after [afterCode]. [pageSize] null takes the default.
 */
data class ListPostingRulesQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val eventCode: String? = null,
    val afterCode: String? = null,
    val pageSize: Int? = null,
)

/**
 * A request for one keyset page of a rule's versions, newest first: those numbered below
 * [beforeVersionNumber]. [pageSize] null takes the default.
 */
data class ListPostingRuleVersionsQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val ruleId: UUID,
    val beforeVersionNumber: Int? = null,
    val pageSize: Int? = null,
)

/** One bounded keyset page; [nextCursor] is null on the last page. */
data class PostingRulePage<T>(
    val items: List<T>,
    val nextCursor: String?,
    val pageSize: Int,
)

/** A version with its legs, read together. */
data class PostingRuleVersionDetail(
    val version: PostingRuleVersion,
    val legs: List<PostingRuleLeg>,
)
