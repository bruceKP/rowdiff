package io.github.brucekp.rowdiff.core;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;

import java.math.BigDecimal;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

/**
 * 跨库取值规范化：把两端取值收拢成统一、可复现的规范字符串（spec §6.2，规则只在此处）。
 *
 * <p>调用方物化约定（JDBC 驱动取值后的类型）：TIMESTAMP→{@link java.sql.Timestamp} 或
 * {@link LocalDateTime}；TIME→{@link java.sql.Time} 或 {@link LocalTime}；DATE→
 * {@link java.sql.Date} 或 {@link java.time.LocalDate}；BLOB→{@code byte[]}；
 * CLOB/NCLOB→{@code String}。BLOB 在 includeLob=true 时按字节 hex 编码；CLOB/NCLOB
 * 按 String 原样归一。CHAR→{@link String}，去掉尾部的空格（见 {@link #stripTrailingSpaces}）。
 */
public final class ValueNormalizer {

    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");
    private static final DateTimeFormatter TIME_SECONDS = DateTimeFormatter.ofPattern("HH:mm:ss");

    public String normalize(Object value, ColumnSpec col, NormalizeOptions opts) {
        if (value == null) {
            return "null";
        }
        if (col.isLob() && !opts.includeLob()) {
            return "lob:skipped";
        }
        return switch (col.sqlType()) {
            // 定长 CHAR 取回的值在两端不一样：达梦是补位到声明长度的串，MySQL 去掉了尾部的空格。
            // 不去掉的话短于声明长度的值每行都会报不一致，而尾部的空格在报告里看不见。
            // 只去掉空格：中间的空格保留，制表符等其他空白不是补位，也保留；VARCHAR 的尾部空格有意义，不走这里
            case Types.CHAR -> stripTrailingSpaces(value.toString());
            case Types.DECIMAL, Types.NUMERIC -> ((BigDecimal) value).stripTrailingZeros().toPlainString();
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> {
                LocalDateTime dt = value instanceof java.sql.Timestamp t
                        ? t.toLocalDateTime() : (LocalDateTime) value;
                yield truncate(dt, opts.precision());
            }
            case Types.TIME, Types.TIME_WITH_TIMEZONE -> {
                LocalTime t = value instanceof java.sql.Time s
                        ? s.toLocalTime() : (LocalTime) value;
                yield truncate(t, opts.precision());
            }
            case Types.DATE ->
                    value instanceof java.sql.Date d ? d.toLocalDate().toString() : value.toString();
            case Types.BOOLEAN, Types.BIT ->
                    value instanceof Boolean b ? (b ? "1" : "0") : String.valueOf(((Number) value).intValue());
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB ->
                    HexFormat.of().formatHex((byte[]) value);
            case Types.DOUBLE, Types.FLOAT, Types.REAL ->
                    Double.toString(((Number) value).doubleValue());
            default -> value.toString();
        };
    }

    private static String truncate(LocalDateTime dt, int precision) {
        return appendFraction(dt.format(SECONDS), dt.getNano(), precision);
    }

    private static String truncate(LocalTime t, int precision) {
        return appendFraction(t.format(TIME_SECONDS), t.getNano(), precision);
    }

    /** 去掉 CHAR 值尾部的空格（定长补位的空格），没有尾部的空格时返回原串。 */
    private static String stripTrailingSpaces(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == ' ') {
            end--;
        }
        return end == value.length() ? value : value.substring(0, end);
    }

    /** 按配置精度附加固定宽度小数（precision<=0 只到秒），保证跨库字符串逐字一致。 */
    private static String appendFraction(String base, int nano, int precision) {
        if (precision <= 0) {
            return base;
        }
        return base + "." + String.format("%09d", nano).substring(0, precision);
    }
}