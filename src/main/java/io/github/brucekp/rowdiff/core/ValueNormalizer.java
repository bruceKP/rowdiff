package io.github.brucekp.rowdiff.core;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

/** 跨库取值规范化：把两端取值收拢成统一、可复现的规范字符串（spec §6.2，规则只在此处）。 */
public final class ValueNormalizer {

    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");

    public String normalize(Object value, ColumnSpec col, NormalizeOptions opts) {
        if (value == null) {
            return "null";
        }
        if (col.isLob() && !opts.includeLob()) {
            return "lob:skipped";
        }
        return switch (col.sqlType()) {
            case Types.DECIMAL, Types.NUMERIC -> ((BigDecimal) value).stripTrailingZeros().toPlainString();
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> {
                LocalDateTime dt = value instanceof java.sql.Timestamp t
                        ? t.toLocalDateTime() : (LocalDateTime) value;
                yield truncate(dt, opts.precision());
            }
            case Types.TIME, Types.TIME_WITH_TIMEZONE ->
                    value instanceof java.sql.Time t ? t.toLocalTime().toString() : value.toString();
            case Types.DATE ->
                    value instanceof java.sql.Date d ? d.toLocalDate().toString() : value.toString();
            case Types.BOOLEAN, Types.BIT ->
                    value instanceof Boolean b ? (b ? "1" : "0") : String.valueOf(((Number) value).intValue());
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY ->
                    HexFormat.of().formatHex((byte[]) value);
            case Types.DOUBLE, Types.FLOAT, Types.REAL ->
                    Double.toString(((Number) value).doubleValue());
            default -> value.toString();
        };
    }

    private static String truncate(LocalDateTime dt, int precision) {
        String base = dt.format(SECONDS);
        if (precision <= 0) {
            return base;
        }
        return base + "." + String.format("%09d", dt.getNano()).substring(0, precision);
    }
}