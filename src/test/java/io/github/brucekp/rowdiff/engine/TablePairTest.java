package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.dialect.DmDialect;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.MysqlDialect;
import io.github.brucekp.rowdiff.engine.Support.TablePair;
import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.TableSpec;
import io.github.brucekp.rowdiff.model.UncomparedColumns;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 两端规格对齐（纯函数）：比对的列是两端都有的列（按名称匹配，不区分大小写），顺序以源端为准；
 * 主键列必须在两端都能按名称找到，否则说明是哪一端缺。
 */
class TablePairTest {

    /** 源端（MySQL，小写）：id 主键、customer、amount，外加一列目标端没有的 memo。 */
    private static final ColumnSpec ID = new ColumnSpec("id", Types.BIGINT, "BIGINT", 1);
    private static final ColumnSpec CUSTOMER = new ColumnSpec("customer", Types.VARCHAR, "VARCHAR", 2);
    private static final ColumnSpec AMOUNT = new ColumnSpec("amount", Types.DECIMAL, "DECIMAL", 3);
    private static final ColumnSpec MEMO = new ColumnSpec("memo", Types.VARCHAR, "VARCHAR", 4);

    /** 目标端（达梦大小写敏感实例上不带引号建的表，标识符存成大写）：列的顺序和源端不同，还多一列 REMARK、少一列 memo。 */
    private static final ColumnSpec UPPER_ID = new ColumnSpec("ID", Types.BIGINT, "BIGINT", 1);
    private static final ColumnSpec UPPER_REMARK = new ColumnSpec("REMARK", Types.VARCHAR, "VARCHAR", 2);
    private static final ColumnSpec UPPER_AMOUNT = new ColumnSpec("AMOUNT", Types.DECIMAL, "DECIMAL", 3);
    private static final ColumnSpec UPPER_CUSTOMER = new ColumnSpec("CUSTOMER", Types.VARCHAR, "VARCHAR", 4);

    @Test
    void columnsAreMatchedByNameIgnoringCaseInSourceOrder() {
        TableSpec source = new TableSpec("orders", ID, List.of(ID, CUSTOMER, AMOUNT, MEMO), 0);
        TableSpec target = new TableSpec("ORDERS", UPPER_ID,
                List.of(UPPER_ID, UPPER_REMARK, UPPER_AMOUNT, UPPER_CUSTOMER), 0);

        TablePair pair = TablePair.align("orders", source, target);

        assertEquals("orders", pair.table());
        // 源端：只留两端都有的列，顺序以源端为准；表名和列定义都是源端自己的
        assertEquals("orders", pair.source().name());
        assertEquals(List.of(ID, CUSTOMER, AMOUNT), pair.source().columns());
        assertEquals(ID, pair.source().pk());
        assertEquals(0, pair.source().pkIndex());
        // 目标端：与源端逐位对应，但用的是目标端自己的标识符
        assertEquals("ORDERS", pair.target().name());
        assertEquals(List.of(UPPER_ID, UPPER_CUSTOMER, UPPER_AMOUNT), pair.target().columns());
        assertEquals(UPPER_ID, pair.target().pk());
        assertEquals(0, pair.target().pkIndex());
    }

    /** 两端各用自己规格里的标识符生成 SQL：目标端的 SQL 里是目标端的表名和列名。 */
    @Test
    void eachSideGeneratesSqlFromItsOwnSpec() {
        TablePair pair = TablePair.align("orders",
                new TableSpec("orders", ID, List.of(ID, CUSTOMER, AMOUNT), 0),
                new TableSpec("ORDERS", UPPER_ID, List.of(UPPER_ID, UPPER_CUSTOMER, UPPER_AMOUNT), 0));
        Dialect mysql = new MysqlDialect();
        Dialect dm = new DmDialect();

        assertEquals("SELECT COUNT(*) FROM \"ORDERS\"", dm.countSql(pair.target().name()));
        assertEquals("SELECT \"ID\",\"CUSTOMER\",\"AMOUNT\" FROM \"ORDERS\" ORDER BY \"ID\" ASC LIMIT 10",
                dm.firstPageSql(pair.target(), 10));
        assertEquals("SELECT COUNT(*) FROM `orders`", mysql.countSql(pair.source().name()));
        assertEquals("SELECT `id`,`customer`,`amount` FROM `orders` WHERE `id` <= ? ORDER BY `id` ASC LIMIT 10",
                mysql.boundedPageSql(pair.source(), 10, false));
    }

    /** 目标端没有 memo 列：它不参与比对，主键在裁剪后的列里从下标 1 前移到 0，两端仍然逐位对应。 */
    @Test
    void primaryKeyIndexFollowsItsPositionAmongMatchedColumns() {
        TableSpec source = new TableSpec("orders", ID, List.of(MEMO, ID, CUSTOMER), 1);
        TableSpec target = new TableSpec("orders", ID, List.of(ID, CUSTOMER), 0);

        TablePair pair = TablePair.align("orders", source, target);

        assertEquals(List.of(ID, CUSTOMER), pair.source().columns());
        assertEquals(0, pair.source().pkIndex());
        assertEquals(pair.source().columns().indexOf(pair.source().pk()), pair.source().pkIndex());
        assertEquals(pair.target().columns().indexOf(pair.target().pk()), pair.target().pkIndex());
    }

    /** 主键只差大小写（源端 id、目标端 ID），且目标端的主键不在第一列：按名称不区分大小写能找到，位置跟源端对齐。 */
    @Test
    void primaryKeyMatchingIgnoresCase() {
        TablePair pair = TablePair.align("orders",
                new TableSpec("orders", ID, List.of(ID, CUSTOMER), 0),
                new TableSpec("orders", UPPER_ID, List.of(UPPER_CUSTOMER, UPPER_ID), 1));

        assertEquals(UPPER_ID, pair.target().pk());
        // 目标端的列按源端顺序排列：ID 在第一位，主键下标与源端相同
        assertEquals(List.of(UPPER_ID, UPPER_CUSTOMER), pair.target().columns());
        assertEquals(0, pair.target().pkIndex());
    }

    /**
     * 两端的主键列名不同，但这两个列名在两端都存在（源端主键是 id、目标端主键是 order_no）：这张表比对不了。
     * 否则目标端会按 id 分页，而 id 在目标端不是主键：重复的值会在翻页时被跳过，NULL 永远取不到，差异会少计。
     */
    @Test
    void primaryKeyColumnsWithDifferentNamesAreRejected() {
        ColumnSpec orderNo = new ColumnSpec("order_no", Types.BIGINT, "BIGINT", 2);
        TableSpec source = new TableSpec("orders", ID, List.of(ID, orderNo, CUSTOMER), 0);
        TableSpec target = new TableSpec("orders", orderNo, List.of(UPPER_ID, orderNo, UPPER_CUSTOMER), 1);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> TablePair.align("orders", source, target));

        assertEquals("表 orders 两端主键列不同：源端 id，目标端 order_no", e.getMessage());
    }

    /** 主键列名不同，而且一端根本没有另一端的主键列：同样按两端主键列不同处理，写明两端的名字。 */
    @Test
    void primaryKeyColumnMissingOnOneSideIsReportedAsDifferentPrimaryKeyColumns() {
        ColumnSpec orderNo = new ColumnSpec("ORDER_NO", Types.BIGINT, "BIGINT", 1);
        TableSpec target = new TableSpec("orders", orderNo, List.of(orderNo, UPPER_CUSTOMER), 0);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> TablePair.align("orders",
                        new TableSpec("orders", ID, List.of(ID, CUSTOMER), 0), target));

        assertEquals("表 orders 两端主键列不同：源端 id，目标端 ORDER_NO", e.getMessage());
    }

    /**
     * 没有参与比对的列是比对过的列的补集，分四类：只在一端存在的列（各用所在端的写法）、
     * 两端都有但被 --ignore-columns 排除的列、没有被排除而默认跳过的大对象列。主键必然在两端都有，不出现在任何一类里。
     */
    @Test
    void uncomparedColumnsAreTheComplementOfTheComparedColumns() {
        ColumnSpec note = new ColumnSpec("note", Types.CLOB, "CLOB", 5);
        ColumnSpec upperNote = new ColumnSpec("NOTE", Types.CLOB, "CLOB", 5);
        TableSpec source = new TableSpec("orders", ID, List.of(ID, CUSTOMER, AMOUNT, MEMO, note), 0);
        TableSpec target = new TableSpec("ORDERS", UPPER_ID,
                List.of(UPPER_ID, UPPER_REMARK, UPPER_AMOUNT, UPPER_CUSTOMER, upperNote), 0);

        UncomparedColumns columns = UncomparedColumns.of(source, target, new NormalizeOptions(3, Set.of("AMOUNT"), false));

        assertEquals(List.of("memo"), columns.onlySource());
        assertEquals(List.of("REMARK"), columns.onlyTarget());
        assertEquals(List.of("note"), columns.lobSkipped());
        assertEquals(List.of("amount"), columns.ignored());
        // 顺序跟源端的列顺序；打开大对象开关后其余的大对象列参与比对
        ColumnSpec legacy = new ColumnSpec("legacy", Types.VARCHAR, "VARCHAR", 4);
        UncomparedColumns inSourceOrder = UncomparedColumns.of(
                new TableSpec("orders", ID, List.of(MEMO, ID, CUSTOMER, legacy), 1), target,
                new NormalizeOptions(3, Set.of(), true));
        assertEquals(List.of("memo", "legacy"), inSourceOrder.onlySource());
        assertEquals(List.of(), inSourceOrder.lobSkipped());
        // 被忽略的列同时是大对象列时只算作忽略（使用者明确指定的优先），不重复列出
        UncomparedColumns both = UncomparedColumns.of(source, target, new NormalizeOptions(3, Set.of("NOTE"), true));
        assertEquals(List.of(), both.lobSkipped());
        assertEquals(List.of("note"), both.ignored());
        // 所有的列都参与比对时四类都为空
        assertTrue(UncomparedColumns.of(new TableSpec("orders", ID, List.of(ID, CUSTOMER), 0),
                new TableSpec("ORDERS", UPPER_ID, List.of(UPPER_ID, UPPER_CUSTOMER), 0), NormalizeOptions.DEFAULT).isEmpty());
    }
}
