package com.finaxis.platform.segregation.engine

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The git state a segregation report records (#514, decision R): the commit and whether the
 * working tree is dirty. Both read `unknown` (or dirty) rather than fail the suite when git is
 * unavailable, so the report says what it could not establish.
 */
object GitState {
    private const val TIMEOUT_SECONDS = 5L
    private const val UNKNOWN = "unknown"

    /** The `HEAD` commit id, or `unknown`. */
    fun commit(): String = git("rev-parse", "HEAD")?.trim()?.ifEmpty { null } ?: UNKNOWN

    /** True when `git status --porcelain` lists a change, or when git cannot be asked. */
    fun dirty(): Boolean = git("status", "--porcelain")?.isNotBlank() ?: true

    private fun git(vararg args: String): String? =
        runCatching {
            val process =
                ProcessBuilder(listOf("git") + args)
                    .directory(File(System.getProperty("user.dir")))
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            // The output is read on a dedicated daemon thread, not the common pool: a read on this
            // thread would block until git exits, and the timeout could never fire; a read on the
            // common pool could starve it, and a git that never exits must not hold a pool worker.
            val output = CompletableFuture<String>()
            Thread({ completeWithOutput(process, output) }, "segregation-git-state").apply {
                isDaemon = true
                start()
            }
            val text = readWithin(process, output)
            if (text != null && process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS) &&
                process.exitValue() == 0
            ) {
                text
            } else {
                null
            }
        }.getOrNull()

    /** Completes [output] with what [process] writes to stdout, or with the read's failure. */
    private fun completeWithOutput(
        process: Process,
        output: CompletableFuture<String>,
    ) {
        runCatching { process.inputStream.bufferedReader().readText() }
            .onSuccess { output.complete(it) }
            .onFailure { output.completeExceptionally(it) }
    }

    /** The output of [process] within the timeout; a process still running is killed (null). */
    private fun readWithin(
        process: Process,
        output: CompletableFuture<String>,
    ): String? =
        runCatching { output.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            .getOrElse {
                process.destroyForcibly()
                null
            }
}
