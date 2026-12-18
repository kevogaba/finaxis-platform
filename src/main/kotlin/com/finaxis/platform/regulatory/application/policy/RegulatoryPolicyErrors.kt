package com.finaxis.platform.regulatory.application.policy

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionErrors

/**
 * The named refusals of the policy read path (ADR 0060 W3 and Q15, #510). Each code is stable and
 * each detail is fixed text: no value, citation, digest or pack code is ever named, and the one
 * refusal that names anything names a public catalogue key. Each refusal is a property (or, for a
 * key, a function) so every access builds a new exception; a thrown exception carries its own
 * stack trace, so none is held in a shared constant.
 */
object RegulatoryPolicyErrors {
    /** No binding of the organisation is in force on the business date. */
    const val BINDING_MISSING = "regulatory.binding_missing"

    /** The pack has no approved or superseded version whose window holds the date. */
    const val PACK_VERSION_MISSING = "regulatory.pack_version_missing"

    /** The version in force holds no value for the parameter an accessor reads. */
    const val PARAMETER_MISSING = "regulatory.parameter_missing"

    /** The pack code names no pack (the lifecycle's own code, reused). */
    const val PACK_NOT_FOUND = RegulatoryPackVersionErrors.PACK_NOT_FOUND

    /** The version's stored content does not match its approval (the lifecycle's code, reused). */
    const val CONTENT_MISMATCH = RegulatoryPackVersionErrors.CONTENT_MISMATCH

    /** The organisation has no binding in force on the date. */
    val bindingMissing: ConflictException
        get() =
            ConflictException(
                BINDING_MISSING,
                "The organisation has no regulatory pack binding in force on the business date.",
            )

    /** The pack has no version in force on the date. */
    val packVersionMissing: ConflictException
        get() =
            ConflictException(
                PACK_VERSION_MISSING,
                "The regulatory pack has no approved version in force on the date.",
            )

    /** The pack code names no pack. */
    val packNotFound: ResourceNotFoundException
        get() = ResourceNotFoundException(PACK_NOT_FOUND, "The regulatory pack was not found.")

    /** The stored content of the version in force does not match its approval. */
    val contentMismatch: ConflictException
        get() =
            ConflictException(
                CONTENT_MISMATCH,
                "The regulatory pack version's content does not match its approval.",
            )

    /** The version in force holds no value for [key], which names a public catalogue key. */
    fun parameterMissing(key: String): ConflictException =
        ConflictException(
            PARAMETER_MISSING,
            "The regulatory pack version in force has no value for parameter $key.",
        )

    /**
     * A stored value that does not decode to its catalogue type. It is a catalogue or decoder
     * fault, not a refusal the client can act on, so it is an [IllegalStateException] (a 500) that
     * names the key and never the stored value (#510 decision I).
     */
    fun parameterUndecodable(key: String): IllegalStateException =
        IllegalStateException("A stored regulatory parameter does not decode: $key.")
}
