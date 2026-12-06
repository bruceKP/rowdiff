package io.github.brucekp.rowdiff.core;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

class ValueNormalizerTest {

    private final ValueNormalizer normalizer = new ValueNormalizer();

    private static ColumnSpec col(String name, int type) {
        return new ColumnSpec(name, type, "x", 0);
    }

    @Test
    void nullStaysLiteral() {
        assertEquals("null", normalizer.normalize(null, col("a", Types.VARCHAR), NormalizeOptions.DEFAULT));
    }

    @Test
    void emptyStringNotEqualToNull() {
        String nullVal = normalizer.normalize(null, col("a", Types.VARCHAR), NormalizeOptions.DEFAULT);
        String emptyVal = normalizer.normalize("", col("a", Types.VARCHAR), NormalizeOptions.DEFAULT);
        assertNotEquals(nullVal, emptyVal);
    }

    @Test
    void decimalStripsTrailingZeros() {
        assertEquals("100.5",
                normalizer.normalize(new BigDecimal("100.500"), col("a", Types.DECIMAL), NormalizeOptions.DEFAULT));
    }

    @Test
    void timestampTruncatedToMillisByDefault() {
        var ts = Timestamp.valueOf(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_789));
        String out = normalizer.normalize(ts, col("a", Types.TIMESTAMP), NormalizeOptions.DEFAULT);
        assertEquals("2026-01-02 03:04:05.123", out);
    }

    @Test
    void binaryHexEncoded() {
        assertEquals("0102", normalizer.normalize(new byte[]{1, 2}, col("a", Types.VARBINARY), NormalizeOptions.DEFAULT));
    }
}