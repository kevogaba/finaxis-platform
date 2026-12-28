package com.finaxis.platform.member.application.query

import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberSignatoryStore
import com.finaxis.platform.member.application.SignatoryName
import com.finaxis.platform.member.application.change.MemberChangeDiff
import com.finaxis.platform.member.application.change.MemberRevisionStore
import com.finaxis.platform.member.application.employer.Employer
import com.finaxis.platform.member.application.employer.EmployerStore
import org.springframework.stereotype.Component
import java.util.UUID

/** The code and name of a branch a change names. */
data class ChangeBranchName(
    val code: String,
    val name: String,
)

/**
 * What the ids in a change's values stand for, so far as the reader may know it: a branch or a
 * signatory outside the branches they view has no entry. The string form holds no name.
 */
data class MemberChangeNames(
    val branches: Map<UUID, ChangeBranchName> = emptyMap(),
    val employers: Map<UUID, Employer> = emptyMap(),
    val signatories: Map<UUID, SignatoryName> = emptyMap(),
) {
    override fun toString(): String = "MemberChangeNames([redacted])"
}

/** The names behind a change's ids. It authorises nothing: the caller passes what it may see. */
@Component
class MemberChangeNameReader(
    private val branches: MemberBranchLookup,
    private val employers: EmployerStore,
    private val signatories: MemberSignatoryStore,
) {
    /**
     * One query for each kind of id, over both sides. Branches and signatories are named only
     * within [visibleBranchIds] (null means every branch), as the signatories read names them;
     * employers as the employments read does.
     */
    fun namesOf(
        organisationId: UUID,
        changes: MemberChangeDiff,
        visibleBranchIds: Set<UUID>?,
    ): MemberChangeNames {
        val branchIds =
            changes.homeBranch
                ?.let { setOf(it.before, it.after) }
                .orEmpty()
                .filterTo(mutableSetOf()) {
                    visibleBranchIds == null || it in visibleBranchIds
                }
        val employerIds =
            changes.employments
                ?.let { it.before + it.after }
                .orEmpty()
                .mapTo(mutableSetOf()) { it.values.employerId }
        val signatoryIds =
            changes.signatories
                ?.let { it.before.signatories + it.after.signatories }
                .orEmpty()
                .mapTo(mutableSetOf()) { it.values.memberId }
        return MemberChangeNames(
            branches =
                if (branchIds.isEmpty()) {
                    emptyMap()
                } else {
                    branches
                        .describe(organisationId, branchIds)
                        .mapValues { (_, branch) -> ChangeBranchName(branch.code, branch.name) }
                },
            employers = employers.describe(organisationId, employerIds),
            signatories = signatories.names(organisationId, signatoryIds, visibleBranchIds),
        )
    }
}

/** What the change reads are made of. */
@Component
class MemberChangeReads(
    val revisions: MemberRevisionStore,
    val documents: MemberDocumentStore,
    val names: MemberChangeNameReader,
    val readiness: MemberChangeReadiness,
)
