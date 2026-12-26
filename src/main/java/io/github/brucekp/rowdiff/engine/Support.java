package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.core.PasswordMasker;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.RowDiff;
import io.github.brucekp.rowdiff.model.TableSpec;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;

/** 引擎层的公共小类型：集中放在一个文件里，不为每个小记录单开一个文件。 */
public final class Support {

    private Support() {}

    /** 一个分块页内的一行：主键值 + 按 spec.columns() 顺序的全列值（含主键列）。 */
    public record RowData(Object pk, List<Object> values) {}

    public enum TableStatus {
        CONSISTENT("一致"), MISMATCH("不一致"), MISSING_TABLE("表缺失"), FAILED("失败");

        private final String label;

        TableStatus(String label) {
            this.label = label;
        }

        /** 控制台用的中文状态名。 */
        public String label() {
            return label;
        }
    }

    /**
     * 比对选项。maxDetail 为每表最多保留的差异明细行数；差异行数不受它影响，始终全量统计。
     * 分块大小不在这里：它由 CompareEngine 的构造参数传入，全链路只有那一处。
     */
    public record CompareOptions(int maxDetail, NormalizeOptions normalize) {
        public static final CompareOptions DEFAULT = new CompareOptions(1000, NormalizeOptions.DEFAULT);
    }

    /** 单表比对结果（10 组件）。totalDiffRows 为截断前全量差异行数（spec §7 统计数字始终全量）。 */
    public record TableResult(String table, TableStatus status, long sourceRows, long targetRows,
                              long mismatchedChunks, List<RowDiff> details,
                              boolean detailsTruncated, String error, long elapsedMillis,
                              long totalDiffRows) {

        /**
         * 没有开始比对就出结果的表（缺表、主键列对不上）：行数与块数用 -1 占位，没有耗时，也没有明细。
         * 调用方保证 status 是 MISSING_TABLE 或 FAILED，且 error 写明原因。
         */
        public static TableResult notCompared(String table, TableStatus status, String error) {
            return new TableResult(table, status, -1, -1, -1, List.of(), false, error, 0, 0);
        }

        /**
         * 控制台用的单行摘要：状态，加两端的行数与不一致块数；没有比对过的表写明原因
         * （失败的表写失败原因，没有原因时写未知错误）。原因来自异常信息，可能带着连接地址，写出前遮掉密码。
         */
        public String summary() {
            return switch (status) {
                case CONSISTENT, MISMATCH -> status.label() + "（源 " + sourceRows + " 行 / 目标 " + targetRows
                        + " 行，不一致块 " + mismatchedChunks + "）";
                default -> status.label() + "（" + PasswordMasker.mask(error == null ? "未知错误" : error) + "）";
            };
        }
    }

    /**
     * 一张表在两端的比对规格。
     * table 是请求比对时给的表名（结果与进度都用它）；source 与 target 是两端各自的规格，
     * 表名和列名都是那一端库里实际存储的写法，各自的 SQL 由此生成。
     * 两者的列逐位对应：规范化与差异明细里的列名一律用 source 的列定义，target 只用来生成目标端 SQL。
     * 两端的主键列同名（不区分大小写），target 的主键就是目标端自己的主键列，目标端按它分页。
     */
    public record TablePair(String table, TableSpec source, TableSpec target) {

        /**
         * 两端各加载自己的元数据后对齐。比对的列是两端都有的列：按名称匹配，不区分大小写，顺序以源端为准
         * （达梦大小写敏感实例上不带引号建的表，列名会存成大写，而 MySQL 一侧通常是小写）。
         * 两端的主键列必须同名（不区分大小写），否则抛 IllegalStateException 并写明两端的主键列名。
         * 不能只要求源端的主键列在目标端存在：那样目标端会按一个不是自己主键的列分页，
         * 这一列有重复值时翻页会跳过同值的行，有 NULL 时那些行永远取不到。
         */
        public static TablePair align(String table, TableSpec source, TableSpec target) {
            if (!source.pk().name().equalsIgnoreCase(target.pk().name())) {
                throw new IllegalStateException("表 " + table + " 两端主键列不同：源端 " + source.pk().name()
                        + "，目标端 " + target.pk().name());
            }
            List<ColumnSpec> sourceColumns = new ArrayList<>();
            List<ColumnSpec> targetColumns = new ArrayList<>();
            ColumnSpec targetPk = target.pk();
            int pkIndex = -1;
            for (int i = 0; i < source.columns().size(); i++) {
                ColumnSpec sourceColumn = source.columns().get(i);
                // 主键位置直接取目标端自己的主键列，其余的列按名称对应
                ColumnSpec targetColumn = i == source.pkIndex() ? targetPk
                        : findColumn(target.columns(), sourceColumn.name());
                if (targetColumn == null) {
                    continue;
                }
                if (i == source.pkIndex()) {
                    pkIndex = sourceColumns.size();
                }
                sourceColumns.add(sourceColumn);
                targetColumns.add(targetColumn);
            }
            return new TablePair(table,
                    new TableSpec(source.name(), source.pk(), sourceColumns, pkIndex),
                    new TableSpec(target.name(), targetPk, targetColumns, pkIndex));
        }

        /** 按名称找列，不区分大小写；找不到返回 null。 */
        private static ColumnSpec findColumn(List<ColumnSpec> columns, String name) {
            for (ColumnSpec column : columns) {
                if (column.name().equalsIgnoreCase(name)) {
                    return column;
                }
            }
            return null;
        }
    }

    /**
     * 每张表比对时各自打开连接的工厂（并行比对的多张表不共用连接）。
     */
    @FunctionalInterface
    public interface ConnectionFactory {
        Connection open() throws Exception;
    }

    /**
     * 用 DriverManager 打开连接的工厂。driver 是这个连接地址对应的方言，驱动类和驱动缺失时的提示都从它这里取。
     */
    public record DriverManagerConnectionFactory(String url, String user, String pass, Dialect driver)
            implements ConnectionFactory {
        @Override
        public Connection open() throws Exception {
            try {
                Class.forName(driver.driverClass());
            } catch (ClassNotFoundException e) {
                // ClassNotFoundException 的消息只有类名，使用者看不出该做什么：写明驱动不在 classpath 里，并附上方言给的提示
                throw new IllegalStateException("JDBC 驱动 " + driver.driverClass() + " 不在 classpath 里。"
                        + driver.missingDriverHint(), e);
            }
            return DriverManager.getConnection(url, user, pass);
        }

        /**
         * 密码不进 toString：record 自动生成的写法会带出明文密码，这个对象一旦被打印进日志就泄露了。
         * 连接地址里也可能写着密码（password= 参数，或 //用户:密码@主机），同样遮掉。
         */
        @Override
        public String toString() {
            return getClass().getSimpleName() + "[url=" + PasswordMasker.mask(url) + ", user=" + user + ", pass=****, driverClass="
                    + driver.driverClass() + "]";
        }
    }
}
