package io.github.brucekp.rowdiff.dialect;

public final class Dialects {

    private Dialects() {}

    public static Dialect of(String jdbcUrl) {
        if (jdbcUrl.startsWith("jdbc:mysql:") || jdbcUrl.startsWith("jdbc:mariadb:")) {
            return new MysqlDialect();
        }
        if (jdbcUrl.startsWith("jdbc:dm:")) {
            return new DmDialect();
        }
        throw new IllegalArgumentException("不支持的数据库 JDBC URL: " + jdbcUrl);
    }
}