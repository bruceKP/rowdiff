package io.github.brucekp.rowdiff.dialect;

import io.github.brucekp.rowdiff.model.TableSpec;

/** JDBC 方言 SPI：只管取数与标识符（spec §5），行哈希统一在 Java 端算。 */
public interface Dialect {

    String name();

    String driverClass();

    /**
     * 驱动类不在 classpath 里时附在错误后面的提示：告诉使用者这个方言的驱动从哪里来、怎么带上。
     * MySQL 驱动打在 rowdiff.jar 里，一般不会缺，所以默认不带提示；达梦驱动由使用者自带，见 {@link DmDialect}。
     */
    default String missingDriverHint() {
        return "";
    }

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

    /**
     * 带上限的分页 SQL：目标端按源端这一块的主键范围取数，只取主键不大于上限的行。
     * withLowerBound 为 true 时是「主键大于下限且不大于上限」，两个参数依次为下限、上限（第一块之后的块用）；
     * 为 false 时只有上限，一个参数（第一块用：没有下限，同样不能绑定 NULL）。
     */
    String boundedPageSql(TableSpec table, int chunkSize, boolean withLowerBound);
}