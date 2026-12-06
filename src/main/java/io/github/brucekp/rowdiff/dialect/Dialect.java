package io.github.brucekp.rowdiff.dialect;

import io.github.brucekp.rowdiff.model.TableSpec;

/** JDBC 方言 SPI：只管取数与标识符（spec §5），行哈希统一在 Java 端算。 */
public interface Dialect {

    String name();

    String driverClass();

    /** 元数据原样套引号（达梦大小写敏感实例必须按原样引用，spec §6.5）。 */
    String quote(String identifier);

    String countSql(String tableName);

    /** keyset 分页：显式列清单 + 主键上推起跑点，无 OFFSET 深翻页（spec §6.3）。 */
    String keysetPageSql(TableSpec table, int chunkSize);

    /**
     * 首页页 SQL：无起点（无 WHERE），显式列清单 + 主键升序 + LIMIT。
     * 首页不能走 keyset 绑定 NULL——`pk &gt; NULL` 在三值逻辑下恒为 UNKNOWN，会取回空页。
     */
    String firstPageSql(TableSpec table, int chunkSize);
}