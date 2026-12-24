package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.ApplicationContext
import com.finaxis.platform.member.application.MemberApplicationRequirements
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberHistoryStore
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberSignatoryStore
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.MemberTransitionPage
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.member.application.requireNotErased
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.countsTowardsMandate
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * What a draft still lacks. [blockedBy] holds the codes of the sources that could not be read
 * (no business date, pack or by-law value), so an empty [requirements] with any of them does not
 * mean ready.
 */
data class MemberReadiness(
    val memberId: UUID,
    val rowVersion: Long,
    val requirements: List<ApplicationProblem>,
    val warnings: List<ReadinessWarning>,
    val blockedBy: List<String>,
)

/** Something that will not refuse submission but the officer should know. */
enum class ReadinessWarning {
    /** No phone number is recorded, so no text message is sent. */
    NO_PHONE,

    /** A signatory is suspended, leaving or gone, so does not count. */
    SIGNATORY_NOT_COUNTING,
}

/** What an officer may capture now; [blockedBy] as in [MemberReadiness]. */
data class MemberCaptureOptions(
    val memberTypes: List<MemberType>,
    val languages: List<String>,
    val defaultLanguage: String,
    val blockedBy: List<String>,
)

private const val DEFAULT_LANGUAGE = "en"

/**
 * Works out what an application lacks and what capture accepts. It asks no permission: only
 * [MemberApplicationQueryService] calls it, after its own check.
 */
@Component
class MemberApplicationAssessment(
    private val requirements: MemberApplicationRequirements,
    private val identifiers: MemberIdentifierStore,
    private val signatories: MemberSignatoryStore,
    private val businessDates: MemberBusinessDateLookup,
    private val bylaws: SocietyPolicy,
    private val policy: RegulatoryPolicy,
) {
    /** The member types and languages capture accepts today. */
    fun captureOptions(organisationId: UUID): MemberCaptureOptions {
        val blocked = mutableListOf<String>()
        val date = businessDates.currentBusinessDate(organisationId)
        if (date == null) {
            return MemberCaptureOptions(
                listOf(MemberType.INDIVIDUAL),
                listOf(DEFAULT_LANGUAGE),
                DEFAULT_LANGUAGE,
                listOf(MemberErrors.BUSINESS_DATE_MISSING),
            )
        }
        val types =
            try {
                bylaws.forTenant(organisationId, date).allowedMemberTypes.sorted()
            } catch (refusal: ConflictException) {
                blocked += refusal.code
                // Capture admits an individual with no by-laws in force, and nothing else.
                if (refusal.code == SocietyPolicyErrors.VERSION_MISSING) {
                    listOf(MemberType.INDIVIDUAL)
                } else {
                    emptyList()
                }
            }
        val supported =
            pack(organisationId, date, blocked)?.let { snapshot ->
                blockable(blocked) { snapshot.supportedLanguages() }
            }
        return MemberCaptureOptions(
            types,
            (listOf(DEFAULT_LANGUAGE) + supported.orEmpty()).distinct(),
            DEFAULT_LANGUAGE,
            blocked,
        )
    }

    /** Every requirement the draft does not meet, by the checks submission runs. */
    fun readiness(member: MemberRecord): MemberReadiness {
        val blocked = mutableListOf<String>()
        val date = businessDates.currentBusinessDate(member.organisationId)
        val found =
            if (date == null) {
                blocked += MemberErrors.BUSINESS_DATE_MISSING
                emptyList()
            } else {
                val context =
                    ApplicationContext(
                        member,
                        date,
                        pack(member.organisationId, date, blocked),
                        societyRules(member.organisationId, date, blocked),
                        lockSignatories = false,
                    )
                requirements.checks(context).flatMap { blockable(blocked) { it() }.orEmpty() }
            }
        return MemberReadiness(
            member.id,
            member.rowVersion,
            found.distinct(),
            warnings(member),
            blocked.distinct(),
        )
    }

    private fun societyRules(
        organisationId: UUID,
        date: LocalDate,
        blocked: MutableList<String>,
    ): SocietyPolicySnapshot? = blockable(blocked) { bylaws.forTenant(organisationId, date) }

    private fun pack(
        organisationId: UUID,
        date: LocalDate,
        blocked: MutableList<String>,
    ): PolicySnapshot? = blockable(blocked) { policy.forTenant(organisationId, date) }

    /** The value, or `null` with the refusal's code noted: a source with no value blocks. */
    private fun <T> blockable(
        blocked: MutableList<String>,
        read: () -> T,
    ): T? =
        try {
            read()
        } catch (refusal: ConflictException) {
            blocked += refusal.code
            null
        }

    private fun warnings(member: MemberRecord): List<ReadinessWarning> {
        val hasPhone =
            identifiers
                .currentIndexes(member.organisationId, member.id)
                .any { it.type == IdentifierType.PHONE }
        val notCounting =
            member.memberType != MemberType.INDIVIDUAL &&
                signatories
                    .current(member.organisationId, member.id)
                    .any { !it.status.countsTowardsMandate }
        return listOfNotNull(
            ReadinessWarning.NO_PHONE.takeIf { !hasPhone },
            ReadinessWarning.SIGNATORY_NOT_COUNTING.takeIf { notCounting },
        )
    }
}

/**
 * The reads of an application (ADR 0030 point 5, target-aware): what may be captured and what a
 * draft lacks under `member.capture`, its history under `member.view`. These service checks are
 * the only gate of the GET routes, and no value of a member is in an answer of the first two.
 */
@Service
class MemberApplicationQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val history: MemberHistoryStore,
    private val assessment: MemberApplicationAssessment,
) {
    /** The member types and languages capture accepts today, and the default language. */
    @GatedRead
    @Transactional(readOnly = true)
    fun captureOptions(actor: MemberActor): MemberCaptureOptions {
        requireCapture(actor)
        return assessment.captureOptions(actor.organisationId)
    }

    /** Every requirement the draft does not meet, by the checks submission runs. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun readiness(
        actor: MemberActor,
        memberId: UUID,
    ): MemberReadiness {
        val visibility = requireCapture(actor)
        val member =
            members.find(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        requireDraft(member)
        return assessment.readiness(member)
    }

    /** A page of the member's transitions, newest first, at `member.view` on the home branch. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun transitions(
        actor: MemberActor,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberTransitionPage {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        requireValidPage(page, size)
        members.findSummary(actor.organisationId, memberId, visibility.restriction)
            ?: throw unseenMember(visibility)
        val result = history.page(actor.organisationId, memberId, page, size)
        val reasoned = history.latestReasonedId(actor.organisationId, memberId)
        if (result.items.none { it.id == reasoned }) return result
        val reason = members.find(actor.organisationId, memberId, null)?.statusReason
        return result.copy(
            items = result.items.map { if (it.id == reasoned) it.copy(reason = reason) else it },
        )
    }

    private fun requireCapture(actor: MemberActor): MemberBranchVisibility {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.CAPTURE,
            )
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.CAPTURE)
        return visibility
    }

    private fun requireDraft(member: MemberRecord) {
        member.requireNotErased()
        if (member.status != MemberStatus.DRAFT) {
            throw ConflictException(
                code = MemberErrors.NOT_DRAFT,
                safeDetail = "Only a draft member has requirements to meet.",
            )
        }
    }
}
