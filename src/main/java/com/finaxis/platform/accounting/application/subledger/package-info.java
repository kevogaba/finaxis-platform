/**
 * Public statement API (#439). A product module implements {@code SubledgerStatementProvider} for
 * its own positions and serves a statement of one through {@code SubledgerStatementReader}, which
 * holds the request to its bounds, seals the page token and computes the running balance.
 */
@org.springframework.modulith.NamedInterface("statements")
package com.finaxis.platform.accounting.application.subledger;
