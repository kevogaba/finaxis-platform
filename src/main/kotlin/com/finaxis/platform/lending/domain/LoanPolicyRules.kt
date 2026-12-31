package com.finaxis.platform.lending.domain

import java.math.BigDecimal

/** Why a list of stages is no policy, and [stage], the place in the list it is about, if any. */
data class StageProblem(
    val detail: String,
    val stage: Int? = null,
)

/**
 * What every approval policy has to be, whoever approves it (ADR 0069 N2). No policy can switch
 * the rule of the different person off, because no stage has a field for it.
 */
object LoanPolicyRules {
    /** The most stages of one policy. */
    const val MAXIMUM_STAGES = 40

    private const val MAXIMUM_SEQUENCE = 20
    private const val MAXIMUM_QUORUM = 15

    /**
     * The first thing wrong with [stages] in amounts of [currencyCode], or null. With
     * [committeeRequired] the credit committee has to decide on every loan.
     */
    fun problemWith(
        stages: List<PolicyStage>,
        currencyCode: String,
        committeeRequired: Boolean,
    ): StageProblem? =
        when {
            stages.isEmpty() -> StageProblem("A policy needs at least one stage.")
            stages.size > MAXIMUM_STAGES -> StageProblem("A policy has at most 40 stages.")
            else -> null
        } ?: stages.firstNotNullOfOrNullIndexed { index, stage ->
            problemOf(stage, currencyCode)?.let { StageProblem(it, index) }
        } ?: problemOfBands(stages) ?: problemOfCover(stages, committeeRequired)

    private fun problemOf(
        stage: PolicyStage,
        currencyCode: String,
    ): String? =
        when {
            stage.sequence !in 1..MAXIMUM_SEQUENCE -> {
                "The sequence is a number from 1 to 20."
            }

            stage.quorum !in 1..MAXIMUM_QUORUM -> {
                "The quorum is a number from 1 to 15."
            }

            stage.mayOverrideAppraisal && !stage.type.decides -> {
                "A recommendation decides nothing, so it cannot override the appraisal."
            }

            else -> {
                problemOfBand(stage.band, currencyCode)
            }
        }

    private fun problemOfBand(
        band: AmountBand,
        currencyCode: String,
    ): String? {
        val (above, upTo) = band
        return when {
            listOfNotNull(above, upTo).any { !LoanAmounts.fits(it, currencyCode) } -> {
                "An amount is not one of the currency."
            }

            upTo != null && upTo <= above -> {
                "The band ends at or below its start."
            }

            else -> {
                null
            }
        }
    }

    /** The stages of one sequence are alternatives by amount: each starts where another ends. */
    private fun problemOfBands(stages: List<PolicyStage>): StageProblem? =
        stages
            .withIndex()
            .groupBy { it.value.sequence }
            .values
            .firstNotNullOfOrNull { alternatives ->
                alternatives
                    .sortedBy { it.value.band.above }
                    .zipWithNext()
                    .firstOrNull { (one, next) ->
                        one.value.band.upTo
                            ?.compareTo(next.value.band.above) != 0
                    }?.let { (_, next) ->
                        StageProblem(
                            "The bands of one sequence have to follow on from each other, " +
                                "without a gap or an overlap.",
                            next.index,
                        )
                    }
            }

    private fun problemOfCover(
        stages: List<PolicyStage>,
        committeeRequired: Boolean,
    ): StageProblem? {
        val always = stages.filter { it.flags.isEmpty() }
        val forInsiders =
            stages.filter {
                it.type == LoanStageType.BOARD &&
                    (it.flags.isEmpty() || LoanFlag.INSIDER in it.flags)
            }
        return when {
            !coversEveryAmount(always.filter { it.type.decides }) -> {
                StageProblem("Some amount has no stage that decides on it.")
            }

            !coversEveryAmount(forInsiders) -> {
                StageProblem("The board has to decide on every loan to an insider.")
            }

            committeeRequired &&
                !coversEveryAmount(always.filter { it.type == LoanStageType.COMMITTEE }) -> {
                StageProblem("The law asks the credit committee to decide on every loan.")
            }

            else -> {
                null
            }
        }
    }

    private fun coversEveryAmount(stages: List<PolicyStage>): Boolean {
        var reached = BigDecimal.ZERO
        for ((above, upTo) in stages.map { it.band }.sortedBy { it.above }) {
            if (above > reached) return false
            if (upTo == null) return true
            reached = reached.max(upTo)
        }
        return false
    }

    private fun <T, R : Any> List<T>.firstNotNullOfOrNullIndexed(transform: (Int, T) -> R?): R? =
        withIndex().firstNotNullOfOrNull { (index, value) -> transform(index, value) }
}
