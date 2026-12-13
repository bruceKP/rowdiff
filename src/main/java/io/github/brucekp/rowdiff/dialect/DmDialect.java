package io.github.brucekp.rowdiff.dialect;

/** 达梦 DM8 方言。大小写敏感实例：标识符必须按元数据原样引用，不得转大写。 */
public final class DmDialect extends MysqlDialect {

    @Override public String name() { return "dm"; }

    @Override public String driverClass() { return "dm.jdbc.driver.DmDriver"; }

    @Override public String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    // 分页/count 沿用 MySQL 的 LIMIT n 写法（含带上限的 boundedPageSql）：已在 DM8 8.1.2.114 的两种大小写实例
    // （CASE_SENSITIVE=0/1）实测通过，无需分叉为 TOP n / OFFSET-FETCH（DmCompareIT 守护）。
}