// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.temporal;

import java.time.Instant;

/** External view of a bi-temporal ABox fact; null validUntil/recordedUntil/supersededBy denote open-ended validity or active knowledge. */
public record FactView(
    String subject,
    String predicate,
    String objectKind,
    String objectValue,
    String objectDatatype,
    String objectLang,
    Instant validFrom,
    Instant validUntil,
    Instant recordedAt,
    Instant recordedUntil,
    String revision,
    String sourceChangeset,
    String supersededBy
) {}
