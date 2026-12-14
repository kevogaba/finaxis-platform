package com.finaxis.platform.accounting.subledger

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

// Abstract on purpose: a concrete class would be run by JUnit on its own.

/**
 * The statement conformance suite wired to a provider that keeps a **checkpoint**, so its
 * `settle()` hook is exercised rather than inherited as a no-op (BAL-09).
 *
 * Every other run of [SubledgerStatementContract] is against the general ledger's own provider,
 * which sums from inception: for it `settle()` does nothing and *"a movement backdated behind a
 * checkpoint still appears"* is vacuous. This class is the run where the obligation can fail.
 */
@Suppress("AbstractClassCanBeConcreteClass")
abstract class CheckpointingStatementContract(
    defect: CheckpointingStatementProvider.Defect,
) : SubledgerStatementContract() {
    /** The provider under test, public so a test can read how many checkpoints it took. */
    val checkpointing = CheckpointingStatementProvider(defect)

    override fun provider(): SubledgerStatementProvider = checkpointing

    override fun newPosition() =
        SubledgerPosition(
            organisationId = UUID.randomUUID(),
            ownerModule = "savings",
            kind = ControlSubledgerKind.SAVINGS_DEPOSITS,
            reference = "POS-${UUID.randomUUID()}",
        )

    override fun record(
        position: SubledgerPosition,
        movements: List<SeededMovement>,
    ) = movements.forEach {
        checkpointing.record(
            position.reference,
            it.postingDate,
            it.signedAmount,
        )
    }

    override fun settle(position: SubledgerPosition) = checkpointing.settle(position.reference)
}

/** The suite, run in full against a correct checkpointing provider. */
class CheckpointingStatementContractTests :
    CheckpointingStatementContract(CheckpointingStatementProvider.Defect.NONE) {
    @Test
    fun `the suite takes a checkpoint, so settle is exercised and not inherited as a no-op`() {
        checkBackdatedBehindCheckpoint()
        checkCheckpointChangesNoAnswer()

        assertTrue(
            checkpointing.checkpointsTaken >= 2,
            "a scenario that arranges a checkpoint must reach the provider's settle()",
        )
    }
}

/**
 * The suite fails a provider that takes its checkpoint where a late arrival escapes it (BAL-09).
 *
 * A conformance suite that cannot fail proves nothing, and until `settle()` was exercised this one
 * could not fail a checkpointing provider at all: the naive provider below passed it.
 */
class SubledgerStatementContractDetectsDefectsTests {
    private fun suiteWith(
        defect: CheckpointingStatementProvider.Defect,
    ): CheckpointingStatementContract = object : CheckpointingStatementContract(defect) {}

    @Test
    fun `a provider whose checkpoint ignores a late arrival fails the backdated obligation`() {
        val suite = suiteWith(CheckpointingStatementProvider.Defect.NAIVE_CHECKPOINT)

        val failure = assertFailsWith<AssertionError> { suite.checkBackdatedBehindCheckpoint() }

        assertTrue(
            "backdated movement belongs to the day it is dated at" in failure.message.orEmpty(),
            "failed for the wrong reason: ${failure.message}",
        )
    }

    @Test
    fun `it fails the no-change obligation too, for the same late arrival`() {
        val suite = suiteWith(CheckpointingStatementProvider.Defect.NAIVE_CHECKPOINT)

        val failure = assertFailsWith<AssertionError> { suite.checkCheckpointChangesNoAnswer() }

        assertTrue(
            "counted once" in failure.message.orEmpty(),
            "failed for the wrong reason: ${failure.message}",
        )
    }

    @Test
    fun `a provider that ignores the stale rule fails it, for the stale reason`() {
        val suite = suiteWith(CheckpointingStatementProvider.Defect.IGNORES_STALE)

        val failure = assertFailsWith<AssertionError> { suite.checkStaleCursorRefused() }

        assertTrue(
            "expected the stale cursor to be refused" in failure.message.orEmpty(),
            "failed for the wrong reason: ${failure.message}",
        )
    }

    @Test
    fun `a provider that keeps the walk's first watermark fails the per-page snapshot rule`() {
        val suite = suiteWith(CheckpointingStatementProvider.Defect.FIRST_WATERMARK)

        val failure = assertFailsWith<Exception> { suite.checkServedMovementNotStale() }

        assertTrue(
            "statement_cursor_stale" in (failure as? InvalidOperationException)?.code.orEmpty(),
            "failed for the wrong reason: $failure",
        )
    }

    @Test
    fun `a correct provider passes the cursor rules, so those failures are the defects'`() {
        val suite = suiteWith(CheckpointingStatementProvider.Defect.NONE)

        suite.checkStaleCursorRefused()
        suite.checkServedMovementNotStale()
        suite.checkBalanceIsSealed()
    }

    @Test
    fun `a correct checkpointing provider passes both, so the failures above are the defect's`() {
        val suite = suiteWith(CheckpointingStatementProvider.Defect.NONE)

        suite.checkBackdatedBehindCheckpoint()
        suite.checkCheckpointChangesNoAnswer()

        assertEquals(2, suite.checkpointing.checkpointsTaken)
    }
}
