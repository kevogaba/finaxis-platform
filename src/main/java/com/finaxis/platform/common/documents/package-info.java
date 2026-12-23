/**
 * The document store (#535, ADR 0062 P2): tenant documents kept in S3-compatible object storage,
 * encrypted with a key of their own that is sealed by the tenant data key, with their metadata in
 * {@code stored_object}. This named interface is what the rest of the platform depends on; the
 * adapters under {@code adapter} are not part of it.
 */
@org.springframework.modulith.NamedInterface("documents")
package com.finaxis.platform.common.documents;
