// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

/** Claims accepted from a configured, trusted identity verifier. */
public record VerifiedIdentity(String actorId, String displayName, String organizationId, String tenantId) {}
