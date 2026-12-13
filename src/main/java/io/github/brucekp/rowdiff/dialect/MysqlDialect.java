package io.github.brucekp.rowdiff.dialect;

import io.github.brucekp.rowdiff.model.TableSpec;

import java.util.stream.Collectors;

public class MysqlDialect implements Dialect {

    @Override public String name() { return "mysql"; }

    @Override public String driverClass() { return "com.mysql.cj.jdbc.Driver"; }

    @Override public String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    @Override public String countSql(String tableName) {
        return "SELECT COUNT(*) FROM " + quote(tableName);
    }

    @Override public String keysetPageSql(TableSpec table, int chunkSize) {
        return pageSql(table, chunkSize, " WHERE " + quote(table.pk().name()) + " > ?");
    }

    @Override public String firstPageSql(TableSpec table, int chunkSize) {
        return pageSql(table, chunkSize, "");
    }

    @Override public String boundedPageSql(TableSpec table, int chunkSize, boolean withLowerBound) {
        String pk = quote(table.pk().name());
        return pageSql(table, chunkSize, withLowerBound
                ? " WHERE " + pk + " > ? AND " + pk + " <= ?"
                : " WHERE " + pk + " <= ?");
    }

    /** 首页、keyset 页与带上限的页共享列清单/排序段，仅 WHERE 段不同（首页无起点）。 */
    private String pageSql(TableSpec table, int chunkSize, String where) {
        String cols = table.columns().stream().map(c -> quote(c.name())).collect(Collectors.joining(","));
        return "SELECT " + cols + " FROM " + quote(table.name()) + where
                + " ORDER BY " + quote(table.pk().name()) + " ASC LIMIT " + chunkSize;
    }
}