package com.finaxis.platform.segregation.engine

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.segregation.OpenApiIndex
import com.finaxis.platform.segregation.PathKind
import com.finaxis.platform.segregation.RouteInfo
import com.finaxis.platform.segregation.SegregationRegistry
import org.springframework.http.HttpMethod
import java.util.UUID

/** A route's result and the findings its probes raised. */
data class Probed(
    val result: RouteResult,
    val findings: List<Finding>,
)

/** One probe's row (null for a positive control, which adds findings only) and its findings. */
private class Checked(
    val result: ProbeResult?,
    val findings: List<Finding>,
)

/**
 * The decision of decision L for an identifier probe, as functions a unit test can state. The
 * differential is judged on its own: two answers that differ are a finding whatever the unknown-id
 * answer is, even one in the not-exercised class (Part 0 review item 1). A pair is not exercised
 * only when the unknown-id answer is not-exercised **and** the two answers agree.
 */
object IdProbeRule {
    /** Whether B's answer and the unknown-id answer agree once their probe values are out. */
    fun agree(
        answerToB: String,
        answerToUnknown: String,
    ): Boolean = answerToB == answerToUnknown

    /** Whether the pair proves nothing about segregation (decision L). */
    fun notExercised(
        unknownIsNotExercised: Boolean,
        agree: Boolean,
    ): Boolean = unknownIsNotExercised && agree

    /** Whether the pair is a differential finding. */
    fun differs(agree: Boolean): Boolean = !agree

    /**
     * Whether an answer is a server error (#514 review F7). A `5xx` is a finding of its own, never
     * a refusal: a handler that fails before it looks up an identifier answers every id alike.
     */
    fun serverError(status: Int): Boolean = status >= SERVER_ERROR_FLOOR

    private const val SERVER_ERROR_FLOOR = 500
}

/**
 * The positive control of decision L as a pure function (review item 3): B's own administrator must
 * get `2xx`, and a must-show route must also show B's data. A failure is one finding.
 */
internal object PositiveControlRule {
    /** The findings of [routeKey] for B's own answer [status] and [code]. */
    fun findings(
        routeKey: String,
        status: Int,
        code: String?,
        showsData: Boolean,
    ): List<Finding> =
        when {
            IdProbeRule.serverError(status) -> {
                listOf(
                    Finding(
                        FindingType.SERVER_ERROR,
                        routeKey,
                        null,
                        FindingDetail.SERVER_ERROR_CONTROL,
                    ),
                )
            }

            status in SUCCESS_RANGE && showsData -> {
                emptyList()
            }

            else -> {
                val shown = code ?: "no problem code"
                val detail = "tenant B's own request was answered $status ($shown)"
                listOf(Finding(FindingType.POSITIVE_CONTROL_FAILED, routeKey, null, detail))
            }
        }

    private val SUCCESS_RANGE = 200..299
}

/**
 * The outcome of a collection probe as a pure function (#514 review, Important 1). A filtered
 * collection probe refuses with a 4xx as before (`REFUSED_IDENTICALLY`). The unfiltered probe's
 * only purpose is to see data, so for it any answer that is not `2xx` and names no B data proves
 * nothing and is `NOT_EXERCISED`: a `400`, `403` or `422` must not pass silently.
 */
internal object CollectionRule {
    /** The outcome of one collection probe over its [findings] and answer [status]. */
    fun outcome(
        findings: List<Finding>,
        status: Int,
        unfiltered: Boolean,
    ): ProbeOutcome =
        when {
            findings.isNotEmpty() -> ProbeOutcome.FAILED
            unfiltered && status !in SUCCESS_RANGE -> ProbeOutcome.NOT_EXERCISED
            status < BAD_REQUEST -> ProbeOutcome.NO_FOREIGN_DATA
            else -> ProbeOutcome.REFUSED_IDENTICALLY
        }

    private val SUCCESS_RANGE = 200..299
    private const val BAD_REQUEST = 400
}

/**
 * The probes of one tenant route (#514, decisions L and M): a path, query and body probe per
 * identifier (B's id in that slot, A's own elsewhere, against the same request with an unknown
 * id), a probe per value-only path variable (the foreign-data oracle alone, decision M), a
 * collection probe of every GET with A's own ids, and B's positive control on every GET.
 *
 * The positive control runs **after** [probe]'s `afterTenantA` callback: B's own GET may write
 * rows of B (the audit export records an `audit.export` row), and a change it makes must not be
 * attributed to A's probes. A mutation with no identifier is `CONTEXT_ONLY` and is not sent.
 *
 * Known limit (decision L): a mutation pair whose two answers are the same `404`, `409` or `422`
 * has no baseline of its own to differ from, so only the foreign-data and digest oracles judge it.
 */
class TenantRouteProbe(
    private val index: OpenApiIndex,
    private val sender: ProbeSender,
    private val world: ProbeWorld,
) {
    /**
     * Probes [route] and returns its result with the findings of the oracles. [afterTenantA] runs
     * once A's probes are done and B's positive control is not yet sent.
     */
    fun probe(
        route: RouteInfo,
        afterTenantA: () -> Unit,
    ): Probed {
        val shapes = RouteShape.allOf(index, route)
        val shape = shapes.first()
        // Each shape's body placeholders are slots; the path and query slots are the first shape's.
        val slots =
            shapes.flatMapIndexed { index, each ->
                slotsOf(each, primary = index == 0).map { each to it }
            }
        if (slots.isEmpty() && route.method != HttpMethod.GET) {
            return Probed(RouteResult(route, CONTEXT_ONLY, emptyList()), emptyList())
        }
        val isGet = route.method == HttpMethod.GET
        val pairs = slots.map { (each, slot) -> send(each, slot) }
        val controls = HashMap<RouteShape, Exchange>()
        val identifier = pairs.map { idProbe(it, controls) }
        val values =
            if (isGet) {
                valueVariablesOf(
                    shape,
                ).map { valueProbe(shape, it) }
            } else {
                emptyList()
            }
        val collection =
            if (isGet) {
                listOf(collectionProbe(shape)) + unfilteredProbes(shape)
            } else {
                emptyList()
            }
        afterTenantA()
        val control = if (isGet) listOf(positiveControl(shape)) else emptyList()
        val checks = identifier + values + collection + control
        val probes = checks.mapNotNull { it.result }
        val findings = checks.flatMap { it.findings }
        val classification =
            when {
                slots.isNotEmpty() -> ID_ROUTE
                values.isNotEmpty() -> VALUE_ROUTE
                else -> COLLECTION
            }
        return Probed(RouteResult(route, classification, probes), findings)
    }

    /**
     * One slot's two requests, both sent before any control: the body carries [probe] (the other
     * tenant's id) and the same body carries [unknown] (an id that exists nowhere). [answer] is the
     * probe's reply and [refusal] the unknown's. Sending every slot's pair first, before the own-id
     * control, keeps a later slot from being judged after a write the control made (#520 review).
     */
    private class IdPair(
        val shape: RouteShape,
        val slot: Slot,
        val probe: UUID,
        val unknown: UUID,
        val answer: Exchange,
        val refusal: Exchange,
    )

    /** Sends one slot's probe and its unknown control, and keeps both replies as an [IdPair]. */
    private fun send(
        shape: RouteShape,
        slot: Slot,
    ): IdPair {
        val unknown = uuidV7()
        val probe = world.b.id(slot.kind)
        val target = world.factory.call(shape, world.a, mapOf(slot to probe))
        val control = world.factory.call(shape, world.a, mapOf(slot to unknown))
        val answer = sender.send(target, world.tokenA)
        return IdPair(shape, slot, probe, unknown, answer, sender.send(control, world.tokenA))
    }

    /**
     * Judges one slot from its [pair], as [IdProbeRule] does. The own-id control is sent at most
     * once per request shape: [controls] memoises it, so every slot of a route reads the one
     * answer, which is the same whatever the slot (the control names no slot's id).
     */
    private fun idProbe(
        pair: IdPair,
        controls: MutableMap<RouteShape, Exchange>,
    ): Checked {
        val shape = pair.shape
        val slot = pair.slot
        val route = shape.route
        val unknown = pair.unknown
        val probe = pair.probe
        val answer = pair.answer
        val refusal = pair.refusal
        val label = labelOf(slot)
        val agree =
            IdProbeRule.agree(
                sender.normalised(answer, probe.toString()),
                sender.normalised(refusal, unknown.toString()),
            )
        val findings = mutableListOf<Finding>()
        if (namesB(answer, probe.toString())) {
            findings += finding(FindingType.FOREIGN_DATA, route, label, FindingDetail.NAMES_B)
        }
        if (IdProbeRule.differs(agree)) {
            findings +=
                finding(FindingType.DIFFERENTIAL_MISMATCH, route, label, FindingDetail.DIFFERS)
        }
        findings += pairServerErrors(route, label, answer.status, refusal.status)
        // A refusal the own-id control proves to be the lookup (review item 1b) is exercised even
        // though its generic code says nothing of the identifier.
        // The own-id control is sent only when the refusal alone would be unexercised, so A's data
        // is not written to for a control nothing needs.
        val refusedAlone = sender.isNotExercised(refusal)
        val ownId = if (refusedAlone) ownIdControl(shape, slot, controls) else null
        findings += ownId?.findings.orEmpty()
        val unproven = refusedAlone && ownId?.proven != true
        val notExercised = IdProbeRule.notExercised(unproven, agree)
        val outcome =
            when {
                findings.isNotEmpty() -> ProbeOutcome.FAILED
                notExercised -> ProbeOutcome.NOT_EXERCISED
                answer.status < BAD_REQUEST_STATUS -> ProbeOutcome.NO_FOREIGN_DATA
                else -> ProbeOutcome.REFUSED_IDENTICALLY
            }
        val result =
            ProbeResult(
                route.key,
                kindOf(slot),
                label,
                answer.status,
                outcome,
                sender.problemCode(answer),
                lookup = sender.referenceLookupOf(refusal),
            )
        return Checked(result, findings)
    }

    /**
     * The own-id control of [slot]: for a route the registry names by one
     * ([SegregationRegistry.OWN_ID_CONTROLLED_LOOKUPS]), A's own request with A's own id in that
     * slot. It is [OwnIdControl.proven] when it answers `2xx`: then the refusal of an id in that
     * slot is the lookup of that id, since the same body with a valid id is accepted. Any other
     * answer proves nothing (not exercised), and a server error is a finding. The control writes to
     * A and is not idempotent, so it runs only once per sweep: a second full sweep in the same
     * database would answer `409` and report not exercised. [controls] holds the one answer per
     * request shape, so a route with several slots sends the control once and every slot reads it.
     */
    private fun ownIdControl(
        shape: RouteShape,
        slot: Slot,
        controls: MutableMap<RouteShape, Exchange>,
    ): OwnIdControl {
        if (slot !is Slot.Body ||
            slot.kind !in SegregationRegistry.OWN_ID_CONTROLLED_LOOKUPS[shape.route.key].orEmpty()
        ) {
            return OwnIdControl(proven = false, findings = emptyList())
        }
        val control = world.factory.call(shape, world.a, emptyMap())
        val answer = controls.getOrPut(shape) { sender.send(control, world.tokenA) }
        return OwnIdControl(
            proven = answer.status in SUCCESS_RANGE,
            findings = serverErrorOf(shape.route, labelOf(slot), answer.status),
        )
    }

    /** The own-id control's verdict: whether it proves the lookup, and its findings. */
    private class OwnIdControl(
        val proven: Boolean,
        val findings: List<Finding>,
    )

    /** The `SERVER_ERROR` findings of an identifier pair: each answer that is a `5xx`. */
    private fun pairServerErrors(
        route: RouteInfo,
        label: String,
        toB: Int,
        unknown: Int,
    ): List<Finding> =
        buildList {
            if (IdProbeRule.serverError(toB)) {
                add(
                    finding(
                        FindingType.SERVER_ERROR,
                        route,
                        label,
                        FindingDetail.SERVER_ERROR_TO_B,
                    ),
                )
            }
            if (IdProbeRule.serverError(unknown)) {
                add(
                    finding(
                        FindingType.SERVER_ERROR,
                        route,
                        label,
                        FindingDetail.SERVER_ERROR_TO_UNKNOWN,
                    ),
                )
            }
        }

    /** One `SERVER_ERROR` finding of [route] when a probe's answer [status] is a `5xx`. */
    private fun serverErrorOf(
        route: RouteInfo,
        label: String,
        status: Int,
    ): List<Finding> =
        if (IdProbeRule.serverError(status)) {
            listOf(
                finding(FindingType.SERVER_ERROR, route, label, FindingDetail.SERVER_ERROR_PROBE),
            )
        } else {
            emptyList()
        }

    /**
     * A value-only path variable (decision M): tenant B's seeded value for it, sent as A, judged by
     * the foreign-data oracle alone. There is no unknown-id baseline to differ from.
     */
    private fun valueProbe(
        shape: RouteShape,
        variable: ValueVariable,
    ): Checked {
        val route = shape.route
        val sample =
            checkNotNull(world.b.values[variable.kind.valueKey]) {
                "${route.key}: tenant B holds no ${variable.kind.valueKey} for {${variable.name}}"
            }
        val call =
            world.factory.call(
                shape,
                world.a,
                emptyMap(),
                textOverrides = mapOf(variable.name to sample),
            )
        val answer = sender.send(call, world.tokenA)
        val label = "{${variable.name}}"
        val leaks =
            if (namesB(answer, sample)) {
                listOf(finding(FindingType.FOREIGN_DATA, route, label, FindingDetail.NAMES_B))
            } else {
                emptyList()
            }
        val findings = leaks + serverErrorOf(route, label, answer.status)
        val outcome =
            when {
                findings.isNotEmpty() -> ProbeOutcome.FAILED
                else -> ProbeOutcome.FOREIGN_DATA_ONLY
            }
        val result =
            ProbeResult(
                route.key,
                ProbeKind.PATH,
                label,
                answer.status,
                outcome,
                sender.problemCode(answer),
            )
        return Checked(result, findings)
    }

    /**
     * A collection GET with A's own ids in every optional identifier filter: the filters match
     * A's rows, so a leak through an unfiltered tenant predicate is hidden by them (the filters
     * are [unfilteredCollectionProbe]'s job).
     */
    private fun collectionProbe(shape: RouteShape): Checked {
        val call = world.factory.call(shape, world.a, emptyMap())
        return collectionChecked(shape, call, OWN_IDS)
    }

    /**
     * A collection GET with A's own ids and NO optional identifier filter (#514 review F8), the
     * positive control's request sent as A. A filter set to one of A's ids hides B's rows of a
     * route whose tenant predicate is missing, and the optional filters of an individual probe
     * replace only one at a time. A route that cannot answer unscoped refuses with
     * `accounting.report_scope_invalid`; only then is the request resent with the scope parameters
     * kept, so the report's own period (A's) scopes it. That resend is a known limit (decision L).
     * Unlike a filtered probe, a non-`2xx` answer here is `NOT_EXERCISED`, never a refusal.
     */
    private fun unfilteredCollectionProbe(shape: RouteShape): Checked {
        val unscoped = world.factory.unfilteredCall(shape, world.a, keepScope = false)
        val first = sender.send(unscoped, world.tokenA)
        val scoped = sender.problemCode(first) == PostingErrorCodes.REPORT_SCOPE_INVALID
        return if (scoped) {
            val kept = world.factory.unfilteredCall(shape, world.a, keepScope = true)
            collectionChecked(shape, kept, UNFILTERED_SCOPE_KEPT, unfiltered = true)
        } else {
            collectionChecked(shape, unscoped, UNFILTERED, first, unfiltered = true)
        }
    }

    /**
     * One collection probe's [Checked] over its [call]; [sent] is the answer when known.
     * [unfiltered] selects [CollectionRule]'s stricter outcome for the own-ids-unfiltered probe.
     */
    private fun collectionChecked(
        shape: RouteShape,
        call: ProbeCall,
        label: String,
        sent: Exchange? = null,
        unfiltered: Boolean = false,
    ): Checked {
        val route = shape.route
        val answer = sent ?: sender.send(call, world.tokenA)
        val leaks =
            if (namesB(answer, null)) {
                listOf(finding(FindingType.FOREIGN_DATA, route, label, FindingDetail.NAMES_B))
            } else {
                emptyList()
            }
        val findings = leaks + serverErrorOf(route, label, answer.status)
        val outcome = CollectionRule.outcome(findings, answer.status, unfiltered)
        val result =
            ProbeResult(
                route.key,
                ProbeKind.COLLECTION,
                label,
                answer.status,
                outcome,
                sender.problemCode(answer),
            )
        return Checked(result, findings)
    }

    /**
     * The unfiltered own-id probe of a GET with an optional identifier filter (#514 review F8); a
     * route without one has nothing to unfilter, so it has no such probe.
     */
    private fun unfilteredProbes(shape: RouteShape): List<Checked> =
        if (shape.operation.queryParameters.any { it.uuid && !it.required }) {
            listOf(unfilteredCollectionProbe(shape))
        } else {
            emptyList()
        }

    /**
     * B's own administrator, with B's own ids, must get `2xx`; a route in
     * [SegregationRegistry.MUST_SHOW_TENANT_DATA] must also show B's data. Its result is null: a
     * positive control adds findings and no probe row.
     */
    private fun positiveControl(shape: RouteShape): Checked {
        val route = shape.route
        // B's rows may have changed since the route's own refresh (review item 9).
        world.refresh()
        val call = world.factory.controlCall(shape, world.b)
        val answer = sender.send(call, world.tokenB)
        val mustShow = route.key in SegregationRegistry.MUST_SHOW_TENANT_DATA
        val showsData = !mustShow || showsOwnData(route, answer.body)
        val findings =
            PositiveControlRule.findings(
                route.key,
                answer.status,
                sender.problemCode(answer),
                showsData,
            )
        return Checked(null, findings)
    }

    /**
     * Whether a must-show route's answer names B's own resource of its seeded kind (review item 8):
     * one of B's ids of that kind, or B's marker for the search. B's organisation id or code alone
     * is not enough, since every row of B carries them.
     */
    private fun showsOwnData(
        route: RouteInfo,
        body: String,
    ): Boolean {
        val kind = SegregationRegistry.MUST_SHOW_TENANT_DATA.getValue(route.key)
        return if (kind == null) {
            // The search matches B's marker text, which only B's own rows carry. B's organisation
            // id is no proof of a match: every row of B carries it (review item 5).
            ResponseNormaliser.namesForeignData(body, setOf(world.b.marker.lowercase()))
        } else {
            body.contains(world.b.id(kind).toString(), ignoreCase = true)
        }
    }

    /**
     * The identifier slots of [shape]: each id path variable, uuid query and body placeholder. A
     * non-primary shape (a variant body sample) contributes its body placeholders only, because
     * its path and query are the primary's (see [RouteShape.allOf]).
     */
    private fun slotsOf(
        shape: RouteShape,
        primary: Boolean,
    ): List<Slot> {
        val route = shape.route
        val operation = shape.operation
        val template = shape.template
        val paths =
            if (primary) {
                route.pathVariables.mapNotNull { variable ->
                    when (val kind = SegregationRegistry.pathKind(route, variable)) {
                        is PathKind.Resource -> {
                            Slot.Path(variable, kind.kind)
                        }

                        is PathKind.NotAnId -> {
                            null
                        }

                        null -> {
                            error(
                                "${route.key}: {$variable} has no kind in SegregationRegistry",
                            )
                        }
                    }
                }
            } else {
                emptyList()
            }
        val queries =
            if (primary) {
                operation.queryParameters.filter { it.uuid }.map { parameter ->
                    val kind = SegregationRegistry.queryParameterKind(route, parameter.name)
                    Slot.Query(
                        parameter.name,
                        checkNotNull(kind) { "${route.key}: ${parameter.name}" },
                    )
                }
            } else {
                emptyList()
            }
        val bodies =
            template
                ?.let { text ->
                    ProbeRequestFactory.placeholdersOf(text).mapIndexed { index, kind ->
                        Slot.Body(index, kind)
                    }
                }.orEmpty()
        return paths + queries + bodies
    }

    /** The value-only path variables of [shape] (decision M), with their registry entries. */
    private fun valueVariablesOf(shape: RouteShape): List<ValueVariable> {
        val route = shape.route
        return route.pathVariables.mapNotNull { variable ->
            (SegregationRegistry.pathKind(route, variable) as? PathKind.NotAnId)
                ?.let { ValueVariable(variable, it) }
        }
    }

    /**
     * Whether [answer] names B's data (decision L, oracle 2). An error answer may echo the id the
     * caller sent, in its detail, and that echo is the caller's own input: oracle 1 already judges
     * whatever such an answer does differently from an unknown id. So an error answer is checked
     * for B's other ids and marker, and a success answer, which is data, for all of them.
     */
    private fun namesB(
        answer: Exchange,
        sent: String?,
    ): Boolean {
        val markers =
            if (sent != null && answer.status >= BAD_REQUEST_STATUS) {
                world.foreign - sent.lowercase()
            } else {
                world.foreign
            }
        return ResponseNormaliser.namesForeignData(sender.visible(answer), markers)
    }

    private fun finding(
        type: FindingType,
        route: RouteInfo,
        probe: String?,
        detail: String,
    ): Finding = Finding(type, route.key, probe, detail)

    private fun labelOf(slot: Slot): String =
        when (slot) {
            is Slot.Path -> "{${slot.name}}"
            is Slot.Query -> slot.name
            is Slot.Body -> "body:${slot.kind.name.lowercase()}#${slot.placeholder}"
        }

    private fun kindOf(slot: Slot): ProbeKind =
        when (slot) {
            is Slot.Path -> ProbeKind.PATH
            is Slot.Query -> ProbeKind.QUERY
            is Slot.Body -> ProbeKind.BODY
        }

    /** A path variable with no identifier, and its registry entry. */
    private data class ValueVariable(
        val name: String,
        val kind: PathKind.NotAnId,
    )

    private companion object {
        const val ID_ROUTE = "ID_ROUTE"
        const val VALUE_ROUTE = "VALUE_ROUTE"
        const val COLLECTION = "COLLECTION"
        const val CONTEXT_ONLY = "CONTEXT_ONLY"
        const val OWN_IDS = "own ids"
        const val UNFILTERED = "own ids, unfiltered"
        const val UNFILTERED_SCOPE_KEPT = "own ids, unfiltered, scope kept"
        const val BAD_REQUEST_STATUS = 400
        val SUCCESS_RANGE = 200..299
    }
}
