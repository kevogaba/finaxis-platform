/**
 * The ports between payments and the products (#569, ADR 0067 M1). Each product implements {@code
 * ObligationProvider} for what its members owe it, and the {@code payments} module alone calls it.
 * They live here, so that no product depends on {@code payments} and it depends on no product.
 */
@org.springframework.modulith.NamedInterface("payments")
package com.finaxis.platform.common.payments;
