// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.changes;

/**
 * Deterministic preflight conflict signal evaluated against a baseline ontology revision.
 * <ul>
 *   <li>{@code type}: {@code VALUE}, {@code TYPE}, or property-characteristic conflict category</li>
 *   <li>{@code severity}: {@code ERROR} (semantic contradiction) or {@code WARNING} (multi-value confirmation)</li>
 *   <li>{@code resolution}: suggested remediation strategy ({@code REMOVE_PRIOR_VALUE}, {@code CONFIRM_MULTI_VALUE}, {@code CHOOSE_PRIMARY_TYPE})</li>
 * </ul>
 */
public record ChangeSetPreflightConflict(
    String type, String severity, String subject, String predicate,
    String existingValue, String incomingValue, String resolution
) {}
