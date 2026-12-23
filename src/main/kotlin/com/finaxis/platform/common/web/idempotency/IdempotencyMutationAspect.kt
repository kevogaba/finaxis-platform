package com.finaxis.platform.common.web.idempotency

import com.finaxis.platform.common.web.api.ApiJsonCodec
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.Around
import org.aspectj.lang.annotation.Aspect
import org.aspectj.lang.reflect.MethodSignature
import org.springframework.aop.support.AopUtils
import org.springframework.core.Ordered
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.core.annotation.Order
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JavaType
import java.lang.reflect.ParameterizedType
import java.util.UUID

private const val IDEMPOTENCY_ADVISOR_OFFSET = 100

/** Applies atomic durable idempotency around annotated MVC mutation methods. */
@Aspect
@Component
@Order(Ordered.LOWEST_PRECEDENCE - IDEMPOTENCY_ADVISOR_OFFSET)
class IdempotencyMutationAspect(
    private val executor: IdempotencyExecutor,
    private val scopeResolver: MutationScopeResolver,
    private val requestHasher: CanonicalRequestHasher,
    private val apiJsonCodec: ApiJsonCodec,
    replayHandlers: List<IdempotencyReplayHandler>,
    transactionBoundaries: List<IdempotencyTransactionBoundary>,
) {
    private val handlers = replayHandlers.associateBy(IdempotencyReplayHandler::mode)

    private val boundaries = boundariesByMode(transactionBoundaries)

    /** Executes the annotated mutation once and adapts a durable or replayed response. */
    @Around("@within(org.springframework.web.bind.annotation.RestController)")
    fun around(joinPoint: ProceedingJoinPoint): Any? {
        val signature = joinPoint.signature as MethodSignature
        val specificMethod =
            AopUtils.getMostSpecificMethod(
                signature.method,
                joinPoint.target.javaClass,
            )
        val idempotentMutation =
            AnnotatedElementUtils.findMergedAnnotation(
                specificMethod,
                IdempotentMutation::class.java,
            ) ?: return joinPoint.proceed()
        val attributes =
            RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes
        val request = attributes.request
        val idempotencyRequest =
            request.getAttribute(IdempotencyKeyFilter.IDEMPOTENCY_REQUEST_ATTRIBUTE)
                as? HttpServletRequest
                ?: error("Idempotency key filter did not wrap the mutation request")
        val servletResponse = attributes.response
        val key =
            request.getAttribute(IdempotencyKeyFilter.IDEMPOTENCY_KEY_ATTRIBUTE) as? UUID
                ?: error("Idempotency key filter did not prepare the mutation request")
        var originalResult: Any? = null
        val scope = scopeResolver.resolve(idempotencyRequest, idempotentMutation.scope)
        val fingerprint = requestHasher.fingerprint(idempotencyRequest)
        // Re-invoked from the top by a boundary's retry: proceed() clones the invocation each
        // time, and originalResult is overwritten by the attempt that commits.
        val operation = {
            val result = joinPoint.proceed()
            originalResult = result
            toDurableResponse(joinPoint, result)
        }
        val response =
            execute(idempotentMutation.transaction) {
                if (it) {
                    executor.executeInBoundaryTransaction(scope, key, fingerprint, operation)
                } else {
                    executor.execute(scope, key, fingerprint, operation)
                }
            }
        if (response.replayed) {
            servletResponse?.setHeader(
                IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER,
                "true",
            )
        }
        return when (idempotentMutation.replayMode) {
            IdempotencyReplayMode.EXACT_RESPONSE -> {
                restoreExactResponse(joinPoint, response, originalResult, servletResponse)
            }

            IdempotencyReplayMode.REISSUE_CONTEXT_TOKEN -> {
                restoreSensitiveResponse(response, idempotencyRequest, servletResponse)
            }
        }
    }

    private fun toDurableResponse(
        joinPoint: ProceedingJoinPoint,
        result: Any?,
    ): IdempotencyResponse {
        val response =
            when (result) {
                is IdempotencyReplayResponse<*> -> {
                    result
                }

                is ResponseEntity<*> -> {
                    DurableControllerResponse(
                        durableBody = result.body,
                        durableStatus = result.statusCode.value(),
                        durableHeaders = result.headers.toSingleValueMap(),
                    )
                }

                else -> {
                    DurableControllerResponse(
                        durableBody = result.takeUnless { it === Unit },
                        durableStatus = declaredStatus(joinPoint),
                    )
                }
            }
        return IdempotencyResponse(
            status = response.durableStatus,
            headers = response.durableHeaders,
            body = response.durableBody?.let(apiJsonCodec.mapper::writeValueAsString),
        )
    }

    private fun declaredStatus(joinPoint: ProceedingJoinPoint): Int {
        val method = (joinPoint.signature as MethodSignature).method
        return AnnotatedElementUtils
            .findMergedAnnotation(method, ResponseStatus::class.java)
            ?.code
            ?.value()
            ?: HTTP_OK
    }

    private fun restoreExactResponse(
        joinPoint: ProceedingJoinPoint,
        response: IdempotencyResponse,
        originalResult: Any?,
        servletResponse: HttpServletResponse?,
    ): Any? {
        if (!response.replayed) return originalResult
        response.headers.forEach { (name, value) -> servletResponse?.setHeader(name, value) }
        servletResponse?.status = response.status
        val method = (joinPoint.signature as MethodSignature).method
        return when {
            ResponseEntity::class.java.isAssignableFrom(method.returnType) -> {
                val builder = ResponseEntity.status(response.status)
                response.headers.forEach(builder::header)
                response.body?.let {
                    val genericType = method.genericReturnType as? ParameterizedType
                    val bodyType = genericType?.actualTypeArguments?.singleOrNull()
                    val body =
                        bodyType?.let(apiJsonCodec.mapper.typeFactory::constructType)?.let { type ->
                            readStored(it, type)
                        } ?: it
                    builder.contentType(MediaType.APPLICATION_JSON).body(body)
                } ?: builder.build<Any>()
            }

            response.body == null -> {
                null
            }

            else -> {
                val returnType =
                    apiJsonCodec.mapper.typeFactory.constructType(method.genericReturnType)
                readStored(response.body, returnType)
            }
        }
    }

    /**
     * A stored body may have been written by another release, so a property this one does not
     * know is skipped. Request bodies stay strict.
     */
    private fun readStored(
        body: String,
        type: JavaType,
    ): Any =
        apiJsonCodec.mapper
            .readerFor(type)
            .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .readValue<Any>(body)

    private fun restoreSensitiveResponse(
        response: IdempotencyResponse,
        request: HttpServletRequest,
        servletResponse: HttpServletResponse?,
    ): IdempotencyReplayResponse<*> {
        val durableJson =
            requireNotNull(response.body) {
                "Context-token replay requires a durable JSON body"
            }
        servletResponse?.status = response.status
        response.headers.forEach { (name, value) -> servletResponse?.setHeader(name, value) }
        val handler =
            requireNotNull(handlers[IdempotencyReplayMode.REISSUE_CONTEXT_TOKEN]) {
                "No context-token replay handler is configured"
            }
        return handler.restore(durableJson, request)
    }

    /**
     * Runs [attempt] in the transaction [mode] names: the executor's own for
     * [IdempotencyTransactionMode.DEFAULT] (`attempt(false)`), otherwise inside the registered
     * boundary, which the executor joins (`attempt(true)`) and which may re-run it from the top.
     *
     * The boundary names the operation in its refusals, whose detail reaches the client, so it is
     * [BOUNDARY_OPERATION] and never the controller's class or method (#388).
     */
    private fun execute(
        mode: IdempotencyTransactionMode,
        attempt: (joinBoundary: Boolean) -> IdempotencyResponse,
    ): IdempotencyResponse {
        if (mode == IdempotencyTransactionMode.DEFAULT) return attempt(false)
        val boundary =
            checkNotNull(boundaries[mode]) {
                "No IdempotencyTransactionBoundary is registered for $mode"
            }
        return boundary.execute(BOUNDARY_OPERATION) { attempt(true) }
    }

    private companion object {
        const val HTTP_OK = 200

        /** What a boundary calls the request in its refusals: generic, by design (#388). */
        const val BOUNDARY_OPERATION = "The request"

        fun boundariesByMode(
            boundaries: List<IdempotencyTransactionBoundary>,
        ): Map<IdempotencyTransactionMode, IdempotencyTransactionBoundary> {
            require(boundaries.none { it.mode == IdempotencyTransactionMode.DEFAULT }) {
                "The DEFAULT idempotency transaction is the executor's own; " +
                    "no boundary may claim it"
            }
            val duplicates = boundaries.groupBy { it.mode }.filterValues { it.size > 1 }.keys
            require(duplicates.isEmpty()) {
                "At most one IdempotencyTransactionBoundary per mode, but these repeat: $duplicates"
            }
            return boundaries.associateBy { it.mode }
        }
    }

    private data class DurableControllerResponse(
        override val durableBody: Any?,
        override val durableStatus: Int = HTTP_OK,
        override val durableHeaders: Map<String, String> = emptyMap(),
    ) : IdempotencyReplayResponse<Any>
}
