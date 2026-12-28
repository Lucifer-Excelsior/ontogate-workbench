// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MaterializationDatatypeTest {
    private static final String XSD_DATE_TIME = "http://www.w3.org/2001/XMLSchema#dateTime";

    @Test
    void keepsRequiredSecondsWhenCanonicalizingXmlSchemaDateTimes() {
        assertThat(MaterializationService.canonicalLexical("2025-12-18T09:00:00Z", XSD_DATE_TIME))
            .isEqualTo("2025-12-18T09:00:00Z");
        assertThat(MaterializationService.canonicalLexical("2025-12-18T17:00:00+08:00", XSD_DATE_TIME))
            .isEqualTo("2025-12-18T09:00:00Z");
        assertThatThrownBy(() -> MaterializationService.canonicalLexical("not-a-date", XSD_DATE_TIME))
            .isInstanceOf(RuntimeException.class);
    }
}
