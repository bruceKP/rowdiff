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
        String cols = table.columns().stream().map(c -> quote(c.name())).collect(Collectors.joining(","));
        return "SELECT " + cols + " FROM " + quote(table.name())
                + " WHERE " + quote(table.pk().name()) + " > ?"
                + " ORDER BY " + quote(table.pk().name()) + " ASC LIMIT " + chunkSize;
    }
}