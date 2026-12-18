/**
 * Per-tenant envelope-encrypted data keys (#505, ADR 0060 D11, D13): each tenant's data key is
 * stored only wrapped by a deployment key-encryption key (KEK) behind the {@code KeyEncryptionKeys}
 * port. This named interface is the one the rest of the platform depends on; the adapters under
 * {@code adapter} are not part of it.
 */
@org.springframework.modulith.NamedInterface("data-keys")
package com.finaxis.platform.common.datakeys;
