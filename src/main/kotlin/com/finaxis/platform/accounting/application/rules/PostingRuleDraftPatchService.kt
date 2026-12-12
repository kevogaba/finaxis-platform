package com.finaxis.platform.accounting.application.rules

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.orKeep
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.common.application.ResourceNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Amends a draft version the way a `PATCH` names it: only the fields the caller changed, the rest
 * read from the version **under the rule's lock** and carried over, then amended by
 * [PostingRuleService.amendDraft] with every check it makes (author only, `DRAFT`, the stale-view
 * comparison, leg validity).
 *
 * It sits in front of [PostingRuleService.amendDraft], and not in a web adapter, so that a caller
 * without `posting_rule.update` is refused before anything is read, and so that the carried-over
 * legs and dates are the ones the amendment replaces: read under the same lock, they cannot
 * change between the read and the write. It joins the caller's transaction.
 *
 * A description-only patch still re-validates and rewrites the carried-over legs, so it is
 * refused if a leg's account has since become unusable.
 */
@Service
class PostingRuleDraftPatchService(
    private val rules: PostingRuleStore,
    private val amendments: PostingRuleService,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
) {
    /** Amends the draft [PatchPostingRuleVersionCommand.versionId] names. */
    @Transactional
    fun patch(command: PatchPostingRuleVersionCommand): PostingRuleVersion {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.POSTING_RULE_UPDATE,
        )
        rules.lockRule(command.organisationId, version(command).ruleId) ?: throw notFound()
        val current = version(command)
        return amendments.amendDraft(
            AmendPostingRuleVersionCommand(
                organisationId = command.organisationId,
                actorId = command.actorId,
                versionId = command.versionId,
                effectiveFrom = command.effectiveFrom ?: current.effectiveFrom,
                expectedRowVersion = command.expectedRowVersion,
                legs = command.legs ?: rules.findLegs(command.organisationId, current.id),
                description = command.description.orKeep(current.description),
            ),
        )
    }

    private fun version(command: PatchPostingRuleVersionCommand): PostingRuleVersion =
        rules.findVersion(command.organisationId, command.versionId) ?: throw notFound()

    private fun notFound() =
        ResourceNotFoundException(
            code = PostingErrorCodes.POSTING_RULE_VERSION_NOT_FOUND,
            safeDetail = "The posting-rule version does not exist.",
        )
}

/**
 * Amends a draft version, naming only what changes: a null [effectiveFrom] or [legs] and an
 * [Patch.Unchanged] [description] keep the stored value. [expectedRowVersion] is required, as it
 * is for [AmendPostingRuleVersionCommand].
 */
data class PatchPostingRuleVersionCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val versionId: UUID,
    val expectedRowVersion: Long,
    val effectiveFrom: LocalDate? = null,
    val legs: List<PostingRuleLeg>? = null,
    val description: Patch<String?> = Patch.Unchanged,
)
