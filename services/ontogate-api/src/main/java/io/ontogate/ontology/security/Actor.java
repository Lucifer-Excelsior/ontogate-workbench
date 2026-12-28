// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

/**
 * Authenticated request identity. Organization and tenant are carried at the
 * trust boundary now, while existing single-tenant authorization remains
 * compatible through the two-argument constructor.
 */
public record Actor(String id, String displayName, String organizationId, String tenantId) {
    public Actor(String id, String displayName) {
        this(id, displayName, "urn:organization:local", "urn:tenant:local");
    }
}
