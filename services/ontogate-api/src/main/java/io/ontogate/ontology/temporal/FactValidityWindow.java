// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.temporal;

import java.time.Instant;

/**
 * Validity window declared on a ChangeSet assertion or retraction.
 * The 6-tuple {@code (subject, predicate, objectKind, objectValue, objectDatatype, objectLang)}
 * matches the bi-temporal fact identity; either {@code validFrom} or {@code validUntil} may be null (open-ended).
 */
public record FactValidityWindow(
    String subject, String predicate, String objectKind, String objectValue,
    String objectDatatype, String objectLang, Instant validFrom, Instant validUntil
) {}
