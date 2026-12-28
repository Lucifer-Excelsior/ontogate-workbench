// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class DatabaseTemporalNormalizationTest {
    @Test
    void normalizesJdbcTimestampVariantsToIsoInstant() {
        Instant expected = Instant.parse("2026-07-28T17:58:25.123Z");

        assertThat(DatabaseConnectorService.safeValue(expected, Types.TIMESTAMP_WITH_TIMEZONE)).isEqualTo("2026-07-28T17:58:25.123Z");
        assertThat(DatabaseConnectorService.safeValue(Timestamp.from(expected), Types.TIMESTAMP_WITH_TIMEZONE)).isEqualTo("2026-07-28T17:58:25.123Z");
        assertThat(DatabaseConnectorService.safeValue(OffsetDateTime.ofInstant(expected, ZoneOffset.ofHours(8)), Types.TIMESTAMP_WITH_TIMEZONE))
            .isEqualTo("2026-07-28T17:58:25.123Z");
    }

    @Test
    void treatsOffsetlessSqlTimestampAsUtcWithoutUsingTheHostTimeZone() {
        LocalDateTime offsetless = LocalDateTime.of(2026, 7, 28, 17, 58, 25, 123_000_000);
        assertThat(DatabaseConnectorService.safeValue(offsetless, Types.TIMESTAMP)).isEqualTo("2026-07-28T17:58:25.123Z");
        assertThat(DatabaseConnectorService.safeValue(Timestamp.valueOf(offsetless), Types.TIMESTAMP)).isEqualTo("2026-07-28T17:58:25.123Z");
    }

    @Test
    void leavesDateValuesDateOnly() {
        assertThat(DatabaseConnectorService.safeValue(LocalDate.of(2026, 7, 28), Types.DATE)).isEqualTo("2026-07-28");
        assertThat(DatabaseConnectorService.safeValue(java.sql.Date.valueOf("2026-07-28"), Types.DATE)).isEqualTo("2026-07-28");
    }
}
