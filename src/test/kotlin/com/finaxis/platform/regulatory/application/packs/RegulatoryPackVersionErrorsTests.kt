package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame

/**
 * Pins the twenty named refusals of decision Q (#509): each code string is stable, maps to one
 * exception class, and carries a fixed detail that names no value (no `%` placeholder survives).
 */
class RegulatoryPackVersionErrorsTests {
    private class Row(
        val code: String,
        val type: KClass<out ApplicationException>,
        val error: () -> ApplicationException,
    )

    private val notFound = ResourceNotFoundException::class
    private val conflict = ConflictException::class
    private val invalid = InvalidOperationException::class
    private val forbidden = ForbiddenOperationException::class

    private val rows: List<Row> =
        listOf(
            Row("regulatory.pack_not_found", notFound) { RegulatoryPackVersionErrors.packNotFound },
            Row("regulatory.pack_retired", conflict) { RegulatoryPackVersionErrors.packRetired },
            Row("regulatory.pack_version_not_found", notFound) {
                RegulatoryPackVersionErrors.versionNotFound
            },
            Row("regulatory.pack_version_transition_not_allowed", conflict) {
                RegulatoryPackVersionErrors.transitionNotAllowed
            },
            Row("regulatory.pack_version_stale", conflict) { RegulatoryPackVersionErrors.stale },
            Row("regulatory.pack_version_in_preparation", conflict) {
                RegulatoryPackVersionErrors.inPreparation
            },
            Row("regulatory.pack_version_number_taken", conflict) {
                RegulatoryPackVersionErrors.numberTaken
            },
            Row("regulatory.pack_version_dates_overlap", conflict) {
                RegulatoryPackVersionErrors.datesOverlap
            },
            Row("regulatory.pack_version_not_contiguous", conflict) {
                RegulatoryPackVersionErrors.notContiguous
            },
            Row("regulatory.pack_version_content_mismatch", conflict) {
                RegulatoryPackVersionErrors.contentMismatch
            },
            Row("regulatory.pack_version_starts_before_predecessor", invalid) {
                RegulatoryPackVersionErrors.startsBeforePredecessor
            },
            Row("regulatory.pack_version_effective_from_not_future", invalid) {
                RegulatoryPackVersionErrors.effectiveFromNotFuture
            },
            Row("regulatory.pack_version_too_many_parameters", invalid) {
                RegulatoryPackVersionErrors.tooManyParameters
            },
            Row("regulatory.pack_version_change_summary_invalid", invalid) {
                RegulatoryPackVersionErrors.changeSummaryInvalid
            },
            Row("regulatory.pack_version_reason_required", invalid) {
                RegulatoryPackVersionErrors.reasonRequired
            },
            Row("regulatory.pack_version_reason_too_long", invalid) {
                RegulatoryPackVersionErrors.reasonTooLong
            },
            Row("regulatory.pack_version_system_actor", forbidden) {
                RegulatoryPackVersionErrors.systemActor
            },
            Row("regulatory.pack_version_not_author", forbidden) {
                RegulatoryPackVersionErrors.notAuthor
            },
            Row("regulatory.pack_version_checker_is_author", forbidden) {
                RegulatoryPackVersionErrors.checkerIsAuthor
            },
            Row("regulatory.pack_version_checker_is_submitter", forbidden) {
                RegulatoryPackVersionErrors.checkerIsSubmitter
            },
        )

    @Test
    fun `the table holds the twenty codes of decision Q once each`() {
        assertEquals(20, rows.size)
        assertEquals(20, rows.map { it.code }.toSet().size)
    }

    @Test
    fun `the table names every code constant of the object`() {
        val constants =
            RegulatoryPackVersionErrors::class.java.declaredFields
                .filter { it.type == String::class.java }
                .map { it.get(null) as String }
        assertEquals(constants.toSet(), rows.map { it.code }.toSet())
    }

    @Test
    fun `each code maps to its class, its code and a detail with no placeholder`() {
        rows.forEach { row ->
            val error = row.error()
            assertEquals(row.type, error::class, row.code)
            assertEquals(row.code, error.code)
            assertFalse(error.safeDetail.contains('%'), row.code)
        }
    }

    @Test
    fun `a refusal is a fresh exception on every access`() {
        assertNotSame(RegulatoryPackVersionErrors.notAuthor, RegulatoryPackVersionErrors.notAuthor)
    }

    @Test
    fun `the limit details name the constants`() {
        assertEquals(
            "The change summary must be present and at most 2000 characters.",
            RegulatoryPackVersionErrors.changeSummaryInvalid.safeDetail,
        )
        assertEquals(
            "The reason is longer than 500 characters.",
            RegulatoryPackVersionErrors.reasonTooLong.safeDetail,
        )
    }
}
