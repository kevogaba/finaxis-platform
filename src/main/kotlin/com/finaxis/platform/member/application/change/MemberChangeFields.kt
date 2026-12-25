package com.finaxis.platform.member.application.change

import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.application.MemberPerson

/** `key.field` for each field that differs of an entry on both sides, `key` for one on one side. */
internal fun <T> keyed(
    before: List<T>,
    after: List<T>,
    fields: (T) -> Pair<String, Map<String, Any?>>,
): List<String> {
    val old = before.associate(fields)
    val new = after.associate(fields)
    return (old.keys + new.keys).sorted().flatMap { key ->
        val was = old[key]
        val will = new[key]
        if (was == null || will == null) {
            listOf(key)
        } else {
            differing(was, will).map { "$key.$it" }
        }
    }
}

internal fun differing(
    before: Map<String, Any?>,
    after: Map<String, Any?>,
): List<String> = before.keys.filter { before[it] != after[it] }

internal fun identifierFields(identifier: IdentifierValues): Pair<String, Map<String, Any?>> =
    identifier.type.name.lowercase() to
        mapOf("value" to identifier.value, "expires_on" to identifier.expiresOn)

internal fun addressFields(address: MemberAddress): Pair<String, Map<String, Any?>> =
    address.type.name.lowercase() to
        mapOf(
            "line1" to address.line1,
            "line2" to address.line2,
            "locality" to address.locality,
            "region" to address.region,
            "postal_code" to address.postalCode,
            "country_code" to address.countryCode,
        )

internal fun identityFields(identity: IdentityValues): Map<String, Any?> {
    val person: MemberPerson? = identity.person
    return mapOf(
        "name" to identity.name,
        "first_name" to person?.firstName,
        "middle_name" to person?.middleName,
        "last_name" to person?.lastName,
        "date_of_birth" to person?.dateOfBirth,
        "place_of_birth" to person?.placeOfBirth,
        "occupation" to person?.occupation,
        "gender" to person?.gender,
        "marital_status" to person?.maritalStatus,
        "nationality" to person?.nationality,
    )
}
