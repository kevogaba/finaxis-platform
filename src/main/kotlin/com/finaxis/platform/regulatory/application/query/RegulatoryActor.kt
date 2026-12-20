package com.finaxis.platform.regulatory.application.query

import java.util.UUID

/**
 * The person a regulatory read acts for, typed so that a read's caller can only come from the
 * authenticated request (ADR 0060; #513 decision L; the regulatory counterpart of lifecycle's
 * `FoundationCaller`, which regulatory may not depend on).
 *
 * A marked regulatory query takes a `RegulatoryActor` first, not a bare `UUID`: a `UUID` named
 * `actorId` could be read from a path variable or a request body, and the guard would then check
 * someone else's permissions. Only `RegulatoryCaller` (the web adapter) builds one, from the
 * ambient request, and `ReadGateRules` refuses every other constructor call and copy.
 *
 * That guard is a source-level convention, not a sandbox: Jackson or reflection could still
 * construct a `RegulatoryActor`, the same gap as the foundation rule.
 *
 * @property actorId the authenticated person the read is checked for
 */
data class RegulatoryActor(
    val actorId: UUID,
)
