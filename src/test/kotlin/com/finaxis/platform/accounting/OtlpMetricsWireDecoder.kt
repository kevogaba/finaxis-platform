package com.finaxis.platform.accounting

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A protobuf message read without generated classes: the raw values of each field, by number.
 * Varints and fixed-width fields are [Long]s (a `double` is its bits), length-delimited fields are
 * [ByteArray]s. The OTLP classes on the test classpath are marshallers only, with no parser, so
 * the conformance test reads the wire format itself, with the field numbers of OpenTelemetry's
 * `metrics/v1` and `resource/v1` protos. No dependency is added for it.
 */
internal class WireMessage private constructor(
    private val fields: Map<Int, List<Any>>,
) {
    fun longs(field: Int): List<Long> = values(field).filterIsInstance<Long>()

    fun long(field: Int): Long? = longs(field).lastOrNull()

    fun bytes(field: Int): ByteArray? = values(field).filterIsInstance<ByteArray>().lastOrNull()

    fun string(field: Int): String? = bytes(field)?.toString(Charsets.UTF_8)

    fun messages(field: Int): List<WireMessage> =
        values(field).filterIsInstance<ByteArray>().map { parse(it) }

    fun message(field: Int): WireMessage? = messages(field).lastOrNull()

    /** A packed `repeated double` field, little-endian eight bytes per element. */
    fun packedDoubles(field: Int): List<Double> {
        val raw = bytes(field) ?: return emptyList()
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        return List(raw.size / DOUBLE_BYTES) { buffer.getDouble() }
    }

    private fun values(field: Int): List<Any> = fields[field].orEmpty()

    companion object {
        private const val DOUBLE_BYTES = 8

        /** Reads every field of [bytes]; an unknown wire type fails rather than being skipped. */
        fun parse(bytes: ByteArray): WireMessage {
            val fields = LinkedHashMap<Int, MutableList<Any>>()
            val cursor = Cursor(bytes)
            while (cursor.hasMore()) {
                val tag = cursor.varint()
                val field = (tag ushr 3).toInt()
                fields
                    .getOrPut(
                        field,
                    ) { mutableListOf() }
                    .add(cursor.value((tag and 7L).toInt(), field))
            }
            return WireMessage(fields)
        }
    }
}

/** A read position over a protobuf payload. */
private class Cursor(
    private val bytes: ByteArray,
) {
    private var position = 0

    fun hasMore(): Boolean = position < bytes.size

    fun varint(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val current = bytes[position++].toInt()
            result = result or ((current and LOW_SEVEN_BITS).toLong() shl shift)
            if (current and CONTINUATION == 0) return result
            shift += VARINT_SHIFT
        }
    }

    fun fixed(width: Int): Long {
        var result = 0L
        for (index in 0 until width) {
            val byte = bytes[position + index].toLong() and BYTE_MASK.toLong()
            result = result or (byte shl (index * BITS_PER_BYTE))
        }
        position += width
        return result
    }

    /** The value of one field of wire type [wire]; a group (types 3 and 4) is not OTLP. */
    fun value(
        wire: Int,
        field: Int,
    ): Any =
        when (wire) {
            WIRE_VARINT -> {
                varint()
            }

            WIRE_FIXED64 -> {
                fixed(DOUBLE_BYTES)
            }

            WIRE_LENGTH_DELIMITED -> {
                val length = varint().toInt()
                bytes.copyOfRange(position, position + length).also { position += length }
            }

            WIRE_FIXED32 -> {
                fixed(FIXED32_BYTES)
            }

            else -> {
                error("unsupported protobuf wire type $wire for field $field")
            }
        }

    private companion object {
        const val DOUBLE_BYTES = 8
        const val FIXED32_BYTES = 4
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LENGTH_DELIMITED = 2
        const val WIRE_FIXED32 = 5
        const val LOW_SEVEN_BITS = 0x7f
        const val CONTINUATION = 0x80
        const val BYTE_MASK = 0xff
        const val BITS_PER_BYTE = 8
        const val VARINT_SHIFT = 7
    }
}

/** One attribute-bearing exemplar: its trace and span ids, and its filtered attribute keys. */
internal data class ExportedExemplar(
    val traceId: ByteArray?,
    val spanId: ByteArray?,
    val filteredAttributeKeys: List<String>,
)

/** One data point: its attribute keys and the exemplars it carries. */
internal data class ExportedPoint(
    val attributes: Map<String, String>,
    val exemplars: List<ExportedExemplar>,
) {
    /** The keys of [attributes]. */
    val attributeKeys: List<String> get() = attributes.keys.toList()
}

/** The OTLP metric kinds the conformance test distinguishes. */
internal enum class ExportedKind { SUM, GAUGE, HISTOGRAM, EXPONENTIAL_HISTOGRAM, SUMMARY, UNKNOWN }

/**
 * One exported metric. [temporality] is the OTLP `AggregationTemporality` number (1 delta,
 * 2 cumulative) for a sum or a histogram; [monotonic] is set on a sum only; [explicitBounds] are
 * the explicit bucket boundaries of a histogram, in the metric's unit.
 */
internal data class ExportedMetric(
    val name: String,
    val unit: String,
    val kind: ExportedKind,
    val monotonic: Boolean?,
    val temporality: Long?,
    val explicitBounds: List<Double>,
    val points: List<ExportedPoint>,
)

/** One `ResourceMetrics`: the resource's attributes and the metrics under it. */
internal data class ExportedBatch(
    val resource: Map<String, String>,
    val metrics: List<ExportedMetric>,
)

/** Decodes an `ExportMetricsServiceRequest` payload (the bytes an OTLP sender receives). */
internal object OtlpMetricsWireDecoder {
    private const val REQUEST_RESOURCE_METRICS = 1
    private const val RESOURCE_METRICS_RESOURCE = 1
    private const val RESOURCE_METRICS_SCOPE_METRICS = 2
    private const val SCOPE_METRICS_METRICS = 2
    private const val METRIC_NAME = 1
    private const val METRIC_UNIT = 3
    private const val METRIC_GAUGE = 5
    private const val METRIC_SUM = 7
    private const val METRIC_HISTOGRAM = 9
    private const val METRIC_EXPONENTIAL_HISTOGRAM = 10
    private const val METRIC_SUMMARY = 11
    private const val AGGREGATE_DATA_POINTS = 1
    private const val AGGREGATE_TEMPORALITY = 2
    private const val SUM_MONOTONIC = 3
    private const val NUMBER_POINT_ATTRIBUTES = 7
    private const val NUMBER_POINT_EXEMPLARS = 5
    private const val HISTOGRAM_POINT_ATTRIBUTES = 9
    private const val HISTOGRAM_POINT_EXEMPLARS = 8
    private const val HISTOGRAM_EXPLICIT_BOUNDS = 7
    private const val EXEMPLAR_FILTERED_ATTRIBUTES = 7
    private const val EXEMPLAR_SPAN_ID = 4
    private const val EXEMPLAR_TRACE_ID = 5
    private const val RESOURCE_ATTRIBUTES = 1
    private const val KEY_VALUE_KEY = 1
    private const val KEY_VALUE_VALUE = 2
    private const val ANY_VALUE_STRING = 1

    fun decode(payload: ByteArray): List<ExportedBatch> =
        WireMessage
            .parse(payload)
            .messages(REQUEST_RESOURCE_METRICS)
            .map { resourceMetrics ->
                val resource =
                    resourceMetrics
                        .message(RESOURCE_METRICS_RESOURCE)
                        ?.messages(RESOURCE_ATTRIBUTES)
                        .orEmpty()
                        .associate { attribute ->
                            val key = attribute.string(KEY_VALUE_KEY).orEmpty()
                            val value = attribute.message(KEY_VALUE_VALUE)?.string(ANY_VALUE_STRING)
                            key to value.orEmpty()
                        }
                val metrics =
                    resourceMetrics
                        .messages(RESOURCE_METRICS_SCOPE_METRICS)
                        .flatMap { it.messages(SCOPE_METRICS_METRICS) }
                        .map(::metric)
                ExportedBatch(resource, metrics)
            }

    private fun metric(message: WireMessage): ExportedMetric {
        val sum = message.message(METRIC_SUM)
        val histogram = message.message(METRIC_HISTOGRAM)
        val gauge = message.message(METRIC_GAUGE)
        val kind = kindOf(message)
        val aggregate = sum ?: histogram ?: gauge
        return ExportedMetric(
            name = message.string(METRIC_NAME).orEmpty(),
            unit = message.string(METRIC_UNIT).orEmpty(),
            kind = kind,
            monotonic = sum?.long(SUM_MONOTONIC)?.let { it != 0L },
            temporality = aggregate?.long(AGGREGATE_TEMPORALITY),
            explicitBounds = histogram?.let { explicitBounds(it) }.orEmpty(),
            points = points(aggregate, kind == ExportedKind.HISTOGRAM),
        )
    }

    private fun kindOf(message: WireMessage): ExportedKind =
        when {
            message.message(METRIC_SUM) != null -> {
                ExportedKind.SUM
            }

            message.message(METRIC_GAUGE) != null -> {
                ExportedKind.GAUGE
            }

            message.message(METRIC_HISTOGRAM) != null -> {
                ExportedKind.HISTOGRAM
            }

            message.message(METRIC_EXPONENTIAL_HISTOGRAM) != null -> {
                ExportedKind.EXPONENTIAL_HISTOGRAM
            }

            message.message(METRIC_SUMMARY) != null -> {
                ExportedKind.SUMMARY
            }

            else -> {
                ExportedKind.UNKNOWN
            }
        }

    /** The data points of a sum, gauge or histogram; a histogram point numbers its fields apart. */
    private fun points(
        aggregate: WireMessage?,
        isHistogram: Boolean,
    ): List<ExportedPoint> =
        aggregate?.messages(AGGREGATE_DATA_POINTS).orEmpty().map { point ->
            if (isHistogram) {
                ExportedPoint(
                    attributes = attributes(point, HISTOGRAM_POINT_ATTRIBUTES),
                    exemplars = point.messages(HISTOGRAM_POINT_EXEMPLARS).map(::exemplar),
                )
            } else {
                ExportedPoint(
                    attributes = attributes(point, NUMBER_POINT_ATTRIBUTES),
                    exemplars = point.messages(NUMBER_POINT_EXEMPLARS).map(::exemplar),
                )
            }
        }

    private fun explicitBounds(histogram: WireMessage): List<Double> =
        histogram
            .messages(AGGREGATE_DATA_POINTS)
            .firstOrNull()
            ?.packedDoubles(HISTOGRAM_EXPLICIT_BOUNDS)
            .orEmpty()

    /** The string-valued attributes of [point] at [field], by key. */
    private fun attributes(
        point: WireMessage,
        field: Int,
    ): Map<String, String> =
        point
            .messages(field)
            .mapNotNull { attribute ->
                val key = attribute.string(KEY_VALUE_KEY) ?: return@mapNotNull null
                key to attribute.message(KEY_VALUE_VALUE)?.string(ANY_VALUE_STRING).orEmpty()
            }.toMap()

    private fun attributeKeys(
        message: WireMessage,
        field: Int,
    ): List<String> = message.messages(field).mapNotNull { it.string(KEY_VALUE_KEY) }

    private fun exemplar(message: WireMessage): ExportedExemplar =
        ExportedExemplar(
            traceId = message.bytes(EXEMPLAR_TRACE_ID),
            spanId = message.bytes(EXEMPLAR_SPAN_ID),
            filteredAttributeKeys = attributeKeys(message, EXEMPLAR_FILTERED_ATTRIBUTES),
        )
}
