package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.audit.rootCauseClassNameOrUnavailable
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.jobs.JobFailureException
import org.slf4j.LoggerFactory

/**
 * What a provisioning job throws to JobRunr in place of the failure it has already recorded.
 *
 * JobRunr stores and logs what it is given, and the production Sentry appender ships that log
 * line, while the original message can carry an email address, SQL parameters or identity-provider
 * output. So the handler records or logs the failure first (the closed
 * [InitialAdministratorBootstrapFailureCode], the audit row, the dispatch row, and a message-free
 * log line naming the exception class, the root-cause class and the frames) and then throws this:
 * [safeDetail] is the closed code or an exception class name, never a message. The failure's kind
 * still decides whether and when the job runs again; see [JobFailureException].
 */
class SanitisedJobFailureException(
    safeDetail: String,
    failure: Throwable,
) : JobFailureException(safeDetail, failure) {
    /** Factories for the sanitised failure. */
    companion object {
        private val log = LoggerFactory.getLogger(SanitisedJobFailureException::class.java)

        /**
         * The sanitised failure whose message is the closed code chosen from [failure]'s type, for
         * a handler whose failure has already been recorded (and logged) by the recorder.
         */
        fun forFailure(failure: Throwable): SanitisedJobFailureException {
            val code = InitialAdministratorBootstrapFailureCode.from(failure)
            return SanitisedJobFailureException(code.name, failure)
        }

        /**
         * Logs [failure] at `WARN` without its message, then returns the sanitised failure: for a
         * handler path on which no recorder line is written, so an operator still finds the
         * exception class, the root-cause class and the frames. [context] must name ids only.
         * [detail] is the closed code unless the handler gives the exception class name.
         */
        fun logged(
            failure: Throwable,
            context: String,
            detail: String? = null,
        ): SanitisedJobFailureException {
            logFailure(failure, context)
            val code = InitialAdministratorBootstrapFailureCode.from(failure).name
            return SanitisedJobFailureException(detail ?: code, failure)
        }

        /** Logs [failure] at `WARN` without its message; the throwable is never passed on. */
        fun logFailure(
            failure: Throwable,
            context: String,
        ) {
            log.warn(
                "{} failed: exceptionClass={} rootCauseClass={}\n{}",
                context,
                failure.javaClass.name,
                failure.rootCauseClassNameOrUnavailable(),
                failure.toMessageFreeStackTraceOrUnavailable(),
            )
        }
    }
}
