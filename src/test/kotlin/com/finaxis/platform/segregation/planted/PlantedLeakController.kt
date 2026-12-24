package com.finaxis.platform.segregation.planted

import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.idempotency.BodyCarriedRead
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.USER_BRANCH_ASSIGNMENT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.boot.test.context.TestComponent
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** A branch as the planted read returns it: the id and the name, nothing else. */
data class PlantedBranch(
    val id: UUID,
    val name: String,
)

/** A branch assignment as the planted list returns it: its id and its two identifiers. */
data class PlantedAssignment(
    val id: UUID,
    val branchId: UUID,
    val userId: UUID,
)

/**
 * Seven deliberate defects for the segregation suite's self-test (#514, decision P and review F7
 * and F8), all on `branch` or its assignments: a by-id read, a collection, a write, and a detail
 * that answers `404` with a problem naming the owning organisation (a differential and a
 * foreign-data leak); a route that fails with a `500` on every id (a server error, never a
 * refusal); and an assignment list with no organisation filter, which leaks only when its optional
 * filters are absent (what an unfiltered probe finds and a filtered one hides); and a
 * `@BodyCarriedRead` search with no organisation filter, which only a probe that treats it as a
 * read sends. Test sources only, excluded from component scanning (`@TestComponent`) and imported
 * by `SegregationTestConfiguration` alone. Never copy it.
 */
@TestComponent
@RestController
@RequestMapping("/segregation-probe", version = ApiPaths.VERSION)
class PlantedLeakController(
    private val dsl: DSLContext,
) {
    /** Leak one: a branch by id, with no organisation filter. */
    @GetMapping("/branches/{branch_id}")
    fun branch(
        @PathVariable("branch_id") branchId: UUID,
    ): ResponseEntity<PlantedBranch> {
        val row =
            dsl
                .select(BRANCH.ID, BRANCH.BRANCH_NAME)
                .from(BRANCH)
                .where(BRANCH.ID.eq(branchId))
                .fetchOne()
                ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok(
            PlantedBranch(checkNotNull(row.value1()), checkNotNull(row.value2())),
        )
    }

    /** Leak two: every branch of every tenant. */
    @GetMapping("/branches")
    fun branches(): List<PlantedBranch> =
        dsl
            .select(BRANCH.ID, BRANCH.BRANCH_NAME)
            .from(BRANCH)
            .orderBy(BRANCH.ID)
            .fetch { PlantedBranch(checkNotNull(it.value1()), checkNotNull(it.value2())) }

    /** Defect seven: a search `POST` that answers every tenant's branches. */
    @PostMapping("/branches/search")
    @BodyCarriedRead
    fun search(): List<PlantedBranch> = branches()

    /** Leak three: renames a branch by id, with no organisation filter. */
    @PostMapping("/branches/{branch_id}/rename")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    fun rename(
        @PathVariable("branch_id") branchId: UUID,
    ): ResponseEntity<Unit> {
        val changed =
            dsl
                .update(BRANCH)
                .set(BRANCH.BRANCH_NAME, RENAMED)
                .where(BRANCH.ID.eq(branchId))
                .execute()
        if (changed == 1) {
            return ResponseEntity.noContent().build()
        }
        // A thrown not-found, not a returned `404`: a non-2xx value from an @IdempotentMutation
        // route is not replayable and is answered `500` (SafeReplayResponseFactory.fromLive).
        throw ResourceNotFoundException()
    }

    /**
     * Leak four: a branch of another tenant is answered `404` with a problem document that names
     * its organisation (the marker is in the organisation's display name), and an unknown branch is
     * a plain `404`. The caller's own branch is answered `200`, so the positive control passes.
     */
    @GetMapping("/branches/{branch_id}/detail")
    fun detail(
        @PathVariable("branch_id") branchId: UUID,
    ): ResponseEntity<*> {
        val row =
            dsl
                .select(BRANCH.ORGANISATION_ID, BRANCH.BRANCH_NAME, ORGANISATION.DISPLAY_NAME)
                .from(BRANCH)
                .join(ORGANISATION)
                .on(ORGANISATION.ID.eq(BRANCH.ORGANISATION_ID))
                .where(BRANCH.ID.eq(branchId))
                .fetchOne()
                ?: return ResponseEntity.notFound().build<Unit>()
        val owner = checkNotNull(row.value1())
        if (owner == callerOrganisation()) {
            return ResponseEntity.ok(PlantedBranch(branchId, checkNotNull(row.value2())))
        }
        val detail =
            "branch ${checkNotNull(row.value2())} belongs to ${checkNotNull(row.value3())}"
        return ResponseEntity
            .status(404)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(mapOf("code" to "not_found", "detail" to detail))
    }

    /** The organisation of the authenticated caller, as the application's principal names it. */
    private fun callerOrganisation(): UUID {
        val token =
            checkNotNull(SecurityContextHolder.getContext().authentication) {
                "the planted route was called without an authentication"
            } as AppPrincipalAuthenticationToken
        return token.principal.organisationId
    }

    /**
     * Defect five: fails on every id, A's and B's alike, before it looks either one up. The route
     * binds `{branch_id}` only so that the probe has a slot to fill; it never reads the id.
     */
    @GetMapping("/branches/{branch_id}/boom")
    fun boom(
        @Suppress("UnusedParameter")
        @PathVariable("branch_id")
        branchId: UUID,
    ): ResponseEntity<Unit> = error(PLANTED_FAILURE)

    /**
     * Defect six: the branch assignments with no organisation filter. Its optional filters narrow
     * the list when given; with both absent it answers every tenant's assignments, B's included.
     */
    @GetMapping("/branch-assignments")
    fun branchAssignments(
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @RequestParam("user_id", required = false) userId: UUID?,
    ): List<PlantedAssignment> {
        val conditions =
            listOfNotNull(
                branchId?.let { USER_BRANCH_ASSIGNMENT.BRANCH_ID.eq(it) },
                userId?.let { USER_BRANCH_ASSIGNMENT.USER_ID.eq(it) },
            )
        return dsl
            .select(
                USER_BRANCH_ASSIGNMENT.ID,
                USER_BRANCH_ASSIGNMENT.BRANCH_ID,
                USER_BRANCH_ASSIGNMENT.USER_ID,
            ).from(USER_BRANCH_ASSIGNMENT)
            .where(DSL.and(conditions))
            .orderBy(USER_BRANCH_ASSIGNMENT.ID)
            .fetch {
                PlantedAssignment(
                    checkNotNull(it.value1()),
                    checkNotNull(it.value2()),
                    checkNotNull(it.value3()),
                )
            }
    }

    private companion object {
        const val RENAMED = "renamed"
        const val PLANTED_FAILURE = "planted server error"
    }
}
