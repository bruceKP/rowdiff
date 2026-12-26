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

    /**
     * CHAR 列的值去掉尾部的空格：达梦把 CHAR(n) 取成定长补空格的串，MySQL 取出时去掉了尾部空格，
     * 不去掉的话短于声明长度的值每行都会报不一致。只去空格，中间的空格与制表符等其他空白照留。
     */
    @Test
    void charTrailingSpacesAreRemoved() {
        assertEquals("ab", normalizer.normalize("ab        ", col("a", Types.CHAR), NormalizeOptions.DEFAULT));
        assertEquals("ab", normalizer.normalize("ab", col("a", Types.CHAR), NormalizeOptions.DEFAULT));
        assertEquals("a  b", normalizer.normalize("a  b      ", col("a", Types.CHAR), NormalizeOptions.DEFAULT));
        assertEquals("ab\t", normalizer.normalize("ab\t       ", col("a", Types.CHAR), NormalizeOptions.DEFAULT));
    }

    /** VARCHAR 的尾部空格是有意义的，不去掉。 */
    @Test
    void varcharTrailingSpacesAreKept() {
        assertEquals("ab ", normalizer.normalize("ab ", col("a", Types.VARCHAR), NormalizeOptions.DEFAULT));
    }

    /**
     * BINARY(n) 不做特殊处理：实测 MySQL 与达梦取回的都是右侧补 0x00 的定长字节，两端本来就一致（跨库用例在达梦组）。
     * 这里的断言锁定尾部的 0x00 原样参与比较。
     */
    @Test
    void binaryValuesKeepTrailingZeroBytes() {
        byte[] padded = {(byte) 0x41, (byte) 0x42, 0, 0, 0, 0, 0, 0};
        assertEquals("4142000000000000",
                normalizer.normalize(padded, col("a", Types.BINARY), NormalizeOptions.DEFAULT));
    }
}