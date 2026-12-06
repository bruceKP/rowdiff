package io.github.brucekp.rowdiff.core;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Set;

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

    @Test
    void timeTruncatedToMillisAtPrecision3() {
        // JDK 21 实测 Time.valueOf(LocalTime) 丢亚秒（nano=0），亚秒截断向量用 LocalTime 承载
        assertEquals("15:42:56.100",
                normalizer.normalize(LocalTime.of(15, 42, 56, 100_000_000), col("a", Types.TIME), NormalizeOptions.DEFAULT));
        assertEquals("15:42:56.120",
                normalizer.normalize(LocalTime.of(15, 42, 56, 120_000_000), col("a", Types.TIME), NormalizeOptions.DEFAULT));
    }

    @Test
    void timeTruncatedToSecondsAtPrecision0() {
        var opts = new NormalizeOptions(0, Set.of(), false);
        assertEquals("15:42:56",
                normalizer.normalize(LocalTime.of(15, 42, 56, 100_000_000), col("a", Types.TIME), opts));
        assertEquals("15:42:56",
                normalizer.normalize(LocalTime.of(15, 42, 56, 120_000_000), col("a", Types.TIME), opts));
    }

    @Test
    void sqlTimeGoesThroughSameTruncationPath() {
        // precision=3 时整数秒也带固定 .000 后缀——证明走截断逻辑而非 toString()
        assertEquals("15:42:56.000",
                normalizer.normalize(Time.valueOf(LocalTime.of(15, 42, 56)), col("a", Types.TIME), NormalizeOptions.DEFAULT));
    }

    @Test
    void localTimeTruncatedSameAsSqlTime() {
        assertEquals("09:08:07.123",
                normalizer.normalize(LocalTime.of(9, 8, 7, 123_456_789), col("a", Types.TIME), NormalizeOptions.DEFAULT));
    }

    @Test
    void lobSkippedWhenIncludeLobFalse() {
        assertEquals("lob:skipped",
                normalizer.normalize(new byte[]{1, 2}, col("a", Types.BLOB), NormalizeOptions.DEFAULT));
        assertEquals("lob:skipped",
                normalizer.normalize("text", col("a", Types.CLOB), NormalizeOptions.DEFAULT));
    }

    @Test
    void blobHexEncodedWhenIncludeLobTrue() {
        var opts = new NormalizeOptions(3, Set.of(), true);
        assertEquals("0102", normalizer.normalize(new byte[]{1, 2}, col("a", Types.BLOB), opts));
    }

    @Test
    void clobStringWhenIncludeLobTrue() {
        var opts = new NormalizeOptions(3, Set.of(), true);
        assertEquals("text", normalizer.normalize("text", col("a", Types.CLOB), opts));
    }

    @Test
    void booleanAndBitMappedToZeroOne() {
        assertEquals("1", normalizer.normalize(Boolean.TRUE, col("a", Types.BOOLEAN), NormalizeOptions.DEFAULT));
        assertEquals("0", normalizer.normalize(Boolean.FALSE, col("a", Types.BOOLEAN), NormalizeOptions.DEFAULT));
        assertEquals("1", normalizer.normalize((byte) 1, col("a", Types.BIT), NormalizeOptions.DEFAULT));
        assertEquals("0", normalizer.normalize((byte) 0, col("a", Types.BIT), NormalizeOptions.DEFAULT));
    }

    @Test
    void dateIsoFormat() {
        assertEquals("2026-01-02",
                normalizer.normalize(Date.valueOf(LocalDate.of(2026, 1, 2)), col("a", Types.DATE), NormalizeOptions.DEFAULT));
    }

    @Test
    void doubleViaDoubleToString() {
        assertEquals("1.5", normalizer.normalize(1.5d, col("a", Types.DOUBLE), NormalizeOptions.DEFAULT));
    }

    @Test
    void timestampTruncatedToSecondsAtPrecision0() {
        var opts = new NormalizeOptions(0, Set.of(), false);
        var ts = Timestamp.valueOf(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_789));
        assertEquals("2026-01-02 03:04:05", normalizer.normalize(ts, col("a", Types.TIMESTAMP), opts));
    }
}