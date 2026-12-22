package com.finaxis.platform.accounting.schema

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

/**
 * The operator proof queries of issues #360 and #365, read **from their files** under
 * `docs/operations/sql/` and run with their named parameters bound, so the SQL an operator is
 * handed is the SQL these tests execute. No copy of any query lives in test code.
 *
 * Each query returns zero rows for a sound ledger and one row per violation; see
 * `docs/operations/journal-integrity-proofs.md`.
 */
class JournalProofQueries(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** Journals of [organisationId] posted in `[from, to]` whose lines disagree with the header. */
    fun headerVersusLines(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): List<Map<String, Any?>> =
        run(
            "journal-header-vs-lines.sql",
            MapSqlParameterSource()
                .addValue("organisation_id", organisationId)
                .addValue("from_date", from)
                .addValue("to_date", to),
        )

    /** Journals of [organisationId] in `[from, to]` whose realised line disagrees with them. */
    fun realisedFx(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): List<Map<String, Any?>> =
        run(
            "journal-realised-fx.sql",
            MapSqlParameterSource()
                .addValue("organisation_id", organisationId)
                .addValue("from_date", from)
                .addValue("to_date", to),
        )

    /**
     * The `INTER_BRANCH` account's nets in `[from, to]`: a `TENANT` row when the whole account
     * does not net to zero, and a `REQUEST` row per posting request whose branches do not (#519).
     */
    fun interBranch(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): List<Map<String, Any?>> =
        run(
            "inter-branch-net-zero.sql",
            MapSqlParameterSource()
                .addValue("organisation_id", organisationId)
                .addValue("from_date", from)
                .addValue("to_date", to),
        )

    /** A row per branch scope and account whose income or expense survives a closed year. */
    fun yearEndZeroProfitAndLoss(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): List<Map<String, Any?>> =
        run(
            "fiscal-year-close-zero-pnl.sql",
            MapSqlParameterSource()
                .addValue("organisation_id", organisationId)
                .addValue("fiscal_year_id", fiscalYearId),
        )

    /** A row when the tenant's journal count, highest number and counter do not all agree. */
    fun numberingCounter(organisationId: UUID): List<Map<String, Any?>> =
        run(
            "journal-numbering-counter.sql",
            MapSqlParameterSource().addValue("organisation_id", organisationId),
        )

    /** A row at each place the tenant's entry numbers in `[from, to]` stop being consecutive. */
    fun numberingGaps(
        organisationId: UUID,
        from: Long = 1,
        to: Long = Long.MAX_VALUE,
    ): List<Map<String, Any?>> =
        run(
            "journal-numbering-gaps.sql",
            MapSqlParameterSource()
                .addValue("organisation_id", organisationId)
                .addValue("from_entry_number", from)
                .addValue("to_entry_number", to),
        )

    /**
     * A POSTED posting of [organisationId] dated in `[from, to]` whose posting date is outside the
     * window of the rule version it cites, or which cites a version that is not approved (#365).
     */
    fun postingRuleVersionWindow(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): List<Map<String, Any?>> =
        run(
            "posting-rule-version-window.sql",
            MapSqlParameterSource()
                .addValue("organisation_id", organisationId)
                .addValue("from_date", from)
                .addValue("to_date", to),
        )

    /**
     * The tenants whose daily-balance projection is behind by more than [lagDays] (#451): a row
     * per tenant with a journal on a settled business date the build has not projected.
     */
    fun projectionFreshness(lagDays: Int): List<Map<String, Any?>> =
        run("projection-freshness.sql", MapSqlParameterSource().addValue("lag_days", lagDays))

    private fun run(
        file: String,
        parameters: MapSqlParameterSource,
    ): List<Map<String, Any?>> =
        jdbc.queryForList(Files.readString(sqlDirectory().resolve(file)), parameters)

    /** Walks up from the working directory, so a Gradle or an IDE run both find the docs. */
    private fun sqlDirectory(): Path =
        generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .map { it.resolve("docs/operations/sql") }
            .firstOrNull { Files.isDirectory(it) }
            ?: error("docs/operations/sql not found above ${System.getProperty("user.dir")}")
}
