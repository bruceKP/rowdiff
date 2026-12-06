package io.github.brucekp.rowdiff.dialect;

/** 达梦 DM8 方言。大小写敏感实例：标识符必须按元数据原样引用，不得转大写。 */
public final class DmDialect extends MysqlDialect {

    @Override public String name() { return "dm"; }

    @Override public String driverClass() { return "dm.jdbc.driver.DmDriver"; }

    @Override public String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    // ponytail: DM8 若在目标版本不支持 LIMIT 再分叉，上限=一条 SQL 无法生成时（T6 实测验证）
}