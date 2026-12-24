package com.finaxis.platform.accounting

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.observability.PostingStage
import com.finaxis.platform.accounting.application.observability.tag
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.config.AccountingObservabilityGuard
import com.finaxis.platform.accounting.support.PostingTenantFixture
import com.finaxis.platform.accounting.support.PostingTenantFixture.Tenant
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.sun.net.httpserver.HttpServer
import io.micrometer.tracing.Span
import io.micrometer.tracing.Tracer
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestConstructor
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The accounting meters as an OTLP collector receives them (ADR 0052, decisions 1, 6 and 7).
 *
 * The registry pushes to a loopback OTLP/HTTP collector ([OtlpCollector]) through Boot's own
 * sender, so what is asserted is the wire format itself: names, units, sum and histogram kinds,
 * temporality, bucket bounds, attribute keys, resource attributes and exemplars. The posting
 * scenarios of [PostingTelemetryIntegrationTests] run inside one sampled span first, and the export
 * is awaited rather than forced, because the registry's publish is protected.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest(
    properties = [
        "management.otlp.metrics.export.enabled=true",
        "management.otlp.metrics.export.step=1s",
        "management.tracing.sampling.probability=1.0",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class OtlpMetricsConformanceIntegrationTests(
    postingTransactions: PostingTransactions,
    engine: PostingEngine,
    dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
    tracer: Tracer,
) {
    private val scenario =
        OtlpExportScenario(
            postingTransactions,
            engine,
            dsl,
            organisationProvisioningService,
            tracer,
            collector,
        )

    /** Every event the guard logs while the scenario runs; it must hold no refusal. */
    private val guardEvents = ListAppender<ILoggingEvent>().apply { start() }

    private val run by lazy {
        guardLogger().addAppender(guardEvents)
        scenario.run(ExportAwait.EXEMPLAR)
    }

    /** Releases the guard appender and this class's collector, which nothing else closes. */
    @AfterAll
    fun releaseGuardAndCollector() {
        guardLogger().detachAppender(guardEvents)
        collector.close()
    }

    @Test
    fun `the stage timer is exported in seconds, one series per stage, and no key is refused`() {
        // The lazy run attaches the guard appender and runs the scenario, so it is evaluated
        // before the appender's list is read; reading first would be empty whenever this test
        // runs first in the class. The appender is then detached, so no later test adds to it.
        assertTrue(
            run.accountingMetrics().isNotEmpty(),
            "the scenario exported no accounting meter",
        )
        guardLogger().detachAppender(guardEvents)
        val refusals =
            guardEvents.list
                .filter { it.formattedMessage.contains("accounting meter refused") }
                .map { event -> event.keyValuePairs.map { "${it.key}=${it.value}" } }
        assertEquals(emptyList(), refusals, "the guard refused an accounting meter")
        val stage = run.accountingMetrics().filter { it.name == STAGE }
        assertTrue(stage.isNotEmpty(), "the stage timer was not exported")
        assertEquals(setOf(ExportedKind.HISTOGRAM), stage.map { it.kind }.toSet())
        assertEquals(setOf(TIME_UNIT_LABEL), stage.map { it.unit }.toSet())

        val points = stage.flatMap { it.points }
        val successfulStages =
            points
                .filter { it.attributes["error"] == "none" }
                .mapNotNull { it.attributes["stage"] }
                .toSet()
        assertEquals(
            PostingStage.entries.map { it.tag() }.toSet(),
            successfulStages,
            "every posting stage must export a series with error=none",
        )
        val errors = points.mapNotNull { it.attributes["error"] }
        assertEquals(
            emptyList(),
            errors.filterNot { EXCEPTION_OR_NONE.matches(it) },
            "an error tag carries a class simple name or none, never a message",
        )
        assertEquals(
            emptyList(),
            points
                .flatMap { it.attributeKeys }
                .filterNot { it in AccountingObservabilityGuard.ALLOWED_TAG_KEYS }
                .distinct(),
        )
    }

    @Test
    fun `every accounting meter has a lower-dotted name without a total suffix, and a unit`() {
        val violations =
            run.accountingMetrics().mapNotNull { metric ->
                when {
                    !NAME_PATTERN.matches(metric.name) -> {
                        "${metric.name}: not lower-dotted"
                    }

                    metric.name.endsWith(".total") || metric.name.contains("_total") -> {
                        "${metric.name}: carries a total suffix"
                    }

                    metric.unit.isBlank() -> {
                        "${metric.name}: no unit"
                    }

                    else -> {
                        null
                    }
                }
            }
        assertEquals(emptyList(), violations)
        assertTrue(run.accountingMetrics().map { it.name }.containsAll(REQUIRED_METRICS))
    }

    @Test
    fun `time metrics export in seconds and the posting duration has the 20 ms bound`() {
        val timeMetrics =
            run.accountingMetrics().filter {
                it.name.contains(".duration") || it.name.startsWith(STAGE)
            }
        assertTrue(timeMetrics.isNotEmpty(), "no time metric was exported")
        // Micrometer's OTLP registry names a time unit by its TimeUnit (`seconds`), not by UCUM
        // (`s`), so this pins the exported label and the values are in seconds. The UCUM form
        // needs a MeterFilter, which is reported as a concern rather than added here.
        assertEquals(
            emptyList(),
            timeMetrics
                .filter { it.unit != TIME_UNIT_LABEL }
                .map { "${it.name}: unit '${it.unit}'" },
        )

        val duration = run.metric(DURATION)
        assertEquals(ExportedKind.HISTOGRAM, duration.kind)
        assertTrue(
            duration.explicitBounds.any { abs(it - TWENTY_MILLISECONDS) < EPSILON },
            "the duration's explicit bounds ${duration.explicitBounds} lack 0.02 s",
        )
    }

    @Test
    fun `counters are monotonic cumulative sums and histograms are explicit-bucket cumulative`() {
        val sums = run.accountingMetrics().filter { it.kind == ExportedKind.SUM }
        assertTrue(sums.isNotEmpty(), "no counter was exported")
        assertEquals(
            emptyList(),
            sums
                .filter { it.monotonic != true || it.temporality != CUMULATIVE }
                .map { "${it.name}: monotonic=${it.monotonic} temporality=${it.temporality}" },
        )

        val histograms = run.accountingMetrics().filter { it.kind == ExportedKind.HISTOGRAM }
        assertTrue(histograms.isNotEmpty(), "no histogram was exported")
        // A LongTaskTimer (`.active`) is exported as a histogram without bounds; it is asserted on
        // its temporality only, and the cumulative-temporality concern is reported separately.
        assertEquals(
            emptyList(),
            histograms.filter { it.temporality != CUMULATIVE }.map { it.name },
        )
        assertTrue(
            run.metric(DURATION).explicitBounds.isNotEmpty(),
            "the posting duration exported no explicit bucket bounds",
        )
        assertEquals(
            emptyList(),
            run
                .accountingMetrics()
                .filter { it.kind == ExportedKind.EXPONENTIAL_HISTOGRAM }
                .map { it.name },
        )
    }

    @Test
    fun `every accounting data point carries only allow-listed attribute keys`() {
        val offending =
            run.accountingMetrics().flatMap { metric ->
                metric.points
                    .flatMap { it.attributeKeys }
                    .filter { it !in AccountingObservabilityGuard.ALLOWED_TAG_KEYS }
                    .map { "${metric.name}:$it" }
            }
        assertEquals(emptyList(), offending)
    }

    @Test
    fun `the resource names a service and a per-replica instance`() {
        val batches =
            run.batches.filter { batch -> batch.metrics.any { it.name.startsWith(PREFIX) } }
        assertTrue(batches.isNotEmpty(), "no accounting metric arrived under a resource")
        batches.forEach { batch ->
            assertTrue(
                !batch.resource["service.name"].isNullOrBlank(),
                "no service.name: ${batch.resource}",
            )
            assertTrue(
                !batch.resource["service.instance.id"].isNullOrBlank(),
                "no service.instance.id: ${batch.resource}",
            )
        }
    }

    @Test
    fun `a posting inside a sampled span exports an exemplar with the span's trace and span ids`() {
        assertTrue(run.sampled, "the span the posting ran in is not sampled")
        val exemplars = run.points(ATTEMPTS).flatMap { it.exemplars }
        assertTrue(exemplars.isNotEmpty(), "the attempts counter exported no exemplar")
        // The exemplar names the span current when the counter was incremented. The posting runs
        // in child spans of the test's root span, so the span id is one of that trace's spans,
        // not necessarily the root's; the trace id is the root's.
        val matching =
            exemplars.filter { exemplar ->
                exemplar.traceId?.size == TRACE_ID_BYTES &&
                    exemplar.spanId?.size == SPAN_ID_BYTES &&
                    exemplar.traceId.hex() == run.traceId &&
                    exemplar.spanId.hex() != ZERO_SPAN_ID
            }
        assertTrue(
            matching.isNotEmpty(),
            "no exemplar carried trace ${run.traceId} with a span id of 16 hex digits",
        )
    }

    @Test
    fun `exemplars carry no filtered attributes and sit only on counters or histograms`() {
        val withFilteredAttributes =
            run.accountingMetrics().flatMap { metric ->
                metric.points.flatMap { point ->
                    point.exemplars
                        .filter { it.filteredAttributeKeys.isNotEmpty() }
                        .map { "${metric.name}:${it.filteredAttributeKeys}" }
                }
            }
        assertEquals(emptyList(), withFilteredAttributes)

        val onOtherKinds =
            run
                .accountingMetrics()
                .filter { it.kind != ExportedKind.SUM && it.kind != ExportedKind.HISTOGRAM }
                .filter { metric -> metric.points.any { it.exemplars.isNotEmpty() } }
                .map { it.name }
        assertEquals(emptyList(), onOtherKinds)
    }

    private fun ExportedBatch.accountingMetricsOf(): List<ExportedMetric> =
        metrics.filter { it.name.startsWith(PREFIX) }

    private fun OtlpExportRun.accountingMetrics(): List<ExportedMetric> =
        batches.flatMap { it.accountingMetricsOf() }

    private fun OtlpExportRun.metric(name: String): ExportedMetric =
        accountingMetrics().first { it.name == name }

    /**
     * Every data point of [name] across all the payloads. Exemplars are drained at each publish,
     * so the first copy of a counter may carry none; the exemplars are in a later one.
     */
    private fun OtlpExportRun.points(name: String): List<ExportedPoint> =
        accountingMetrics().filter { it.name == name }.flatMap { it.points }

    private fun guardLogger(): Logger =
        LoggerFactory.getLogger(AccountingObservabilityGuard::class.java) as Logger

    private companion object {
        /** This class's own collector: the disabled-exemplar class has its own. */
        val collector = OtlpCollector()

        @JvmStatic
        @DynamicPropertySource
        fun otlpCollector(registry: DynamicPropertyRegistry) {
            registry.add("management.otlp.metrics.export.url") { collector.url }
        }

        const val PREFIX = "finaxis.accounting."
        const val ATTEMPTS = "finaxis.accounting.posting.attempts"
        const val DURATION = "finaxis.accounting.posting.duration"
        const val STAGE = "finaxis.accounting.posting.stage"
        const val CUMULATIVE = 2L
        const val TWENTY_MILLISECONDS = 0.02
        const val EPSILON = 1e-9
        const val TRACE_ID_BYTES = 16
        const val SPAN_ID_BYTES = 8
        const val ZERO_SPAN_ID = "0000000000000000"
        const val TIME_UNIT_LABEL = "seconds"
        val EXCEPTION_OR_NONE = Regex("^(none|[A-Z][A-Za-z0-9_]*)$")
        val NAME_PATTERN = Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+")
        val REQUIRED_METRICS = listOf(ATTEMPTS, DURATION, "finaxis.accounting.posting.transactions")
    }
}

/**
 * The same exemplar assertions with the exemplar context switched off. A meter recorded inside a
 * sampled span must export no exemplar when `management.tracing.exemplars.include` is `none`
 * (ADR 0052, decision 7), so the sampled span changes nothing here.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest(
    properties = [
        "management.otlp.metrics.export.enabled=true",
        "management.otlp.metrics.export.step=1s",
        "management.tracing.sampling.probability=1.0",
        "management.tracing.exemplars.include=none",
    ],
)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class OtlpMetricsExemplarsDisabledIntegrationTests(
    postingTransactions: PostingTransactions,
    engine: PostingEngine,
    dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
    tracer: Tracer,
) {
    private val scenario =
        OtlpExportScenario(
            postingTransactions,
            engine,
            dsl,
            organisationProvisioningService,
            tracer,
            collector,
        )

    companion object {
        private val collector = OtlpCollector()

        @JvmStatic
        @DynamicPropertySource
        fun otlpCollector(registry: DynamicPropertyRegistry) {
            registry.add("management.otlp.metrics.export.url") { collector.url }
        }
    }

    /** Closes this class's collector, which nothing else closes. */
    @AfterAll
    fun closeCollector() {
        collector.close()
    }

    @Test
    fun `no exemplar is exported when the exemplar context is disabled`() {
        val run = scenario.run(ExportAwait.TWO_PUBLISHES)
        assertTrue(run.sampled)
        val exemplars =
            run.batches
                .flatMap { it.metrics }
                .filter { it.name.startsWith("finaxis.accounting.") }
                .flatMap { metric -> metric.points.flatMap { it.exemplars } }
        assertEquals(0, exemplars.size, "an exemplar was exported with include=none")
    }
}

/**
 * A loopback OTLP/HTTP collector that keeps the body of every `/v1/metrics` request. The registry
 * sends through Boot's own sender to this URL, so the bytes are the ones a collector receives. A
 * test-side sender type would need `micrometer-registry-otlp` on the test compile classpath, which
 * it is not, and no dependency is added for it. The default body is uncompressed (Boot's
 * `CompressionMode.NONE`), and the decoder reads it as such.
 */
internal class OtlpCollector : AutoCloseable {
    private val bodies = ConcurrentLinkedQueue<ByteArray>()
    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

    init {
        server.createContext(METRICS_PATH) { exchange ->
            bodies.add(exchange.requestBody.use { it.readBytes() })
            exchange.sendResponseHeaders(HTTP_OK, NO_RESPONSE_BODY)
            exchange.close()
        }
        server.start()
    }

    /** The URL the registry is pointed at, path included. */
    val url: String
        get() {
            val host = InetAddress.getLoopbackAddress().hostAddress
            return "http://$host:${server.address.port}$METRICS_PATH"
        }

    /** Every captured request body, oldest first. */
    fun payloads(): List<ByteArray> = bodies.toList()

    override fun close() {
        server.stop(0)
    }

    private companion object {
        const val METRICS_PATH = "/v1/metrics"
        const val HTTP_OK = 200
        const val NO_RESPONSE_BODY = -1L
    }
}

/** What one scenario run exported, and the span it ran in. */
internal class OtlpExportRun(
    val traceId: String,
    val spanId: String,
    val sampled: Boolean,
    val batches: List<ExportedBatch>,
) {
    val metrics: List<ExportedMetric> get() = batches.flatMap { it.metrics }
}

private const val ATTEMPTS = "finaxis.accounting.posting.attempts"
private const val DURATION = "finaxis.accounting.posting.duration"
private const val TRANSACTIONS = "finaxis.accounting.posting.transactions"

/** What the export must carry before a scenario's assertions read it. */
internal enum class ExportAwait {
    /** The three posting meters, and an exemplar on the attempts counter. */
    EXEMPLAR {
        override fun satisfiedBy(batches: List<ExportedBatch>): Boolean {
            val names = batches.flatMap { it.metrics }.map { it.name }.toSet()
            val exemplars =
                batches
                    .flatMap { it.metrics }
                    .filter { it.name == ATTEMPTS }
                    .flatMap { metric -> metric.points.flatMap { it.exemplars } }
            return names.containsAll(setOf(ATTEMPTS, DURATION, TRANSACTIONS)) &&
                exemplars.isNotEmpty()
        }
    },

    /** The attempts counter in two publishes, so an exemplar recorded in the first would show. */
    TWO_PUBLISHES {
        override fun satisfiedBy(batches: List<ExportedBatch>): Boolean =
            batches.count { batch -> batch.metrics.any { it.name == ATTEMPTS } } >= 2
    },
    ;

    abstract fun satisfiedBy(batches: List<ExportedBatch>): Boolean
}

/**
 * Runs the three posting scenarios of [PostingTelemetryIntegrationTests] (a posting, its replay,
 * a refusal) inside one sampled span, then waits for the registry to publish them.
 */
internal class OtlpExportScenario(
    private val postingTransactions: PostingTransactions,
    engine: PostingEngine,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
    private val tracer: Tracer,
    private val collector: OtlpCollector,
) {
    private val posting = PostingTenantFixture(dsl, organisationProvisioningService, engine, ACTOR)

    private val tenantLabel = "otlp-conformance"

    fun run(await: ExportAwait): OtlpExportRun {
        val before = collector.payloads().size
        val tenant: Tenant = posting.provisionTenant(tenantLabel)
        val span: Span = tracer.nextSpan().name("accounting.posting.conformance").start()
        tracer.withSpan(span).use {
            posting.inContext(tenant) {
                postingTransactions.execute("A deposit") {
                    posting.post(tenant, reference = "otlp-once")
                }
            }
            posting.inContext(tenant) {
                postingTransactions.execute("A deposit") {
                    posting.post(tenant, reference = "otlp-once")
                }
            }
            setPeriodStatus(tenant, "CLOSED")
            postRefused(tenant)
        }
        val context = span.context()
        val batches =
            awaitExport(before, await) { tracer.withSpan(span).use { postRefused(tenant) } }
        span.end()
        return OtlpExportRun(
            traceId = context.traceId(),
            spanId = context.spanId(),
            sampled = context.sampled() == true,
            batches = batches,
        )
    }

    private fun postRefused(tenant: Tenant) {
        assertFailsWith<ConflictException> {
            posting.inContext(tenant) {
                postingTransactions.execute("A deposit") {
                    posting.post(tenant, reference = "otlp-refused")
                }
            }
        }
    }

    /**
     * Polls the payloads captured since [from] until [await] is satisfied. Exemplars are handed out
     * one publish after they are recorded (a step's exemplars are polled at the next step), so the
     * exemplar wait and the two-publish wait both outlast the first publish of the counters.
     *
     * A step's exemplars are offered to that one publish only. On a busy machine the publisher can
     * miss it, and they are gone, so [recordAgain] runs every few seconds until the wait is over.
     */
    private fun awaitExport(
        from: Int,
        await: ExportAwait,
        recordAgain: () -> Unit,
    ): List<ExportedBatch> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(EXPORT_TIMEOUT_SECONDS)
        var nextRecording = System.nanoTime() + RECORD_AGAIN_NANOS
        while (true) {
            val batches =
                collector.payloads().drop(from).flatMap { OtlpMetricsWireDecoder.decode(it) }
            if (await.satisfiedBy(batches)) return batches
            check(System.nanoTime() < deadline) {
                "the OTLP export did not satisfy $await within $EXPORT_TIMEOUT_SECONDS s"
            }
            if (System.nanoTime() > nextRecording) {
                recordAgain()
                nextRecording = System.nanoTime() + RECORD_AGAIN_NANOS
            }
            Thread.sleep(POLL_MILLISECONDS)
        }
    }

    private fun setPeriodStatus(
        tenant: Tenant,
        status: String,
    ) {
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, status)
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(tenant.periodId))
            .execute()
    }

    private companion object {
        val ACTOR: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        const val EXPORT_TIMEOUT_SECONDS = 30L
        const val POLL_MILLISECONDS = 100L
        const val RECORD_AGAIN_NANOS = 3_000_000_000L
    }
}

private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
