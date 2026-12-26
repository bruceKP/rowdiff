package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.engine.Support.RowData;
import io.github.brucekp.rowdiff.model.ColumnDiff;
import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.DiffType;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.RowDiff;
import io.github.brucekp.rowdiff.model.TableSpec;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** L3 行级归并（纯函数）：按主键配对，配对行逐列按规范化值比较，产出 ONLY_SOURCE / ONLY_TARGET / MISMATCH。 */
class RowDifferTest {

    /** orders 形状（与造数器一致）：id BIGINT 主键 + customer / amount / status / created_at。 */
    private static final ColumnSpec ID = new ColumnSpec("id", Types.BIGINT, "BIGINT", 1);
    private static final ColumnSpec CUSTOMER = new ColumnSpec("customer", Types.VARCHAR, "VARCHAR", 2);
    private static final ColumnSpec AMOUNT = new ColumnSpec("amount", Types.DECIMAL, "DECIMAL", 3);
    private static final ColumnSpec STATUS = new ColumnSpec("status", Types.VARCHAR, "VARCHAR", 4);
    private static final ColumnSpec CREATED_AT = new ColumnSpec("created_at", Types.TIMESTAMP, "TIMESTAMP", 5);
    private static final TableSpec ORDERS = new TableSpec("orders", ID,
            List.of(ID, CUSTOMER, AMOUNT, STATUS, CREATED_AT), 0);

    private final RowDiffer differ = new RowDiffer();

    @Test
    void classifiesOnlySourceOnlyTargetAndMismatch() {
        // 5 个主键：1 仅源端、5 仅目标端、2 两列不等（customer、amount）、3 和 4 完全相等
        List<RowData> source = List.of(
                row(1, "customer-1", "10.00", "ACTIVE"),
                row(2, null, "100.50", "ACTIVE"),
                row(3, "customer-3", "30.00", "INACTIVE"),
                row(4, "customer-4", "40.00", "ACTIVE"));
        List<RowData> target = List.of(
                row(5, "customer-5", "50.00", "INACTIVE"),
                row(2, "customer-2", "99.50", "ACTIVE"),
                row(3, "customer-3", "30.00", "INACTIVE"),
                row(4, "customer-4", "40.00", "ACTIVE"));

        List<RowDiff> diffs = differ.diff(ORDERS, source, target, NormalizeOptions.DEFAULT);

        assertEquals(3, diffs.size());
        assertEquals(new RowDiff(DiffType.ONLY_SOURCE, "1", List.of()), diffs.get(0));
        // 展示值取规范化串：amount 去尾零；NULL 显示 "NULL"
        assertEquals(new RowDiff(DiffType.MISMATCH, "2", List.of(
                new ColumnDiff("customer", "NULL", "customer-2"),
                new ColumnDiff("amount", "100.5", "99.5"))), diffs.get(1));
        assertEquals(new RowDiff(DiffType.ONLY_TARGET, "5", List.of()), diffs.get(2));
    }

    @Test
    void targetOnlyRowsKeepPrimaryKeyOrder() {
        // 三个仅目标端行：输出必须按目标端主键序。这组键特意选了哈希桶序与主键序相反的组合
        // （"11" 的桶位排在 "2"、"3" 之前），换成无序 Map 会在这里失败
        List<RowDiff> diffs = differ.diff(ORDERS, List.of(),
                List.of(row(2, "customer-2", "20.00", "ACTIVE"),
                        row(3, "customer-3", "30.00", "INACTIVE"),
                        row(11, "customer-11", "110.00", "ACTIVE")),
                NormalizeOptions.DEFAULT);

        assertEquals(List.of(new RowDiff(DiffType.ONLY_TARGET, "2", List.of()),
                new RowDiff(DiffType.ONLY_TARGET, "3", List.of()),
                new RowDiff(DiffType.ONLY_TARGET, "11", List.of())), diffs);
    }

    @Test
    void valuesEqualAfterNormalizationAreNotDiffs() {
        // 判等复用 ValueNormalizer：amount 标度不同但数值相等；created_at 只差亚毫秒（默认精度 3 位截断后相等）
        RowData source = new RowData(2L, Arrays.asList(2L, "customer-2", new BigDecimal("100.50"), "ACTIVE", at(123_000_000)));
        RowData target = new RowData(2L, Arrays.asList(2L, "customer-2", new BigDecimal("100.5"), "ACTIVE", at(123_456_789)));

        List<RowDiff> diffs = differ.diff(ORDERS, List.of(source), List.of(target), NormalizeOptions.DEFAULT);

        assertEquals(List.of(), diffs);
    }

    @Test
    void nullDiffersFromLiteralNullString() {
        // 行哈希靠 present 位区分 NULL 与字符串 "null"（RowHasherTest 同款向量）；列级判等口径必须一致，
        // 否则块摘要不一致却定位不到任何差异行
        List<RowDiff> diffs = differ.diff(ORDERS,
                List.of(row(2, null, "30.00", "ACTIVE")),
                List.of(row(2, "null", "30.00", "ACTIVE")),
                NormalizeOptions.DEFAULT);

        assertEquals(List.of(new RowDiff(DiffType.MISMATCH, "2",
                List.of(new ColumnDiff("customer", "NULL", "null")))), diffs);
    }

    @Test
    void ignoredColumnsAreNotCompared() {
        // 列名不区分大小写：名单里写大写，照样忽略小写的列名
        NormalizeOptions opts = new NormalizeOptions(3, Set.of("AMOUNT"), false);

        List<RowDiff> diffs = differ.diff(ORDERS,
                List.of(row(2, "customer-2", "100.50", "ACTIVE")),
                List.of(row(2, "customer-x", "99.50", "ACTIVE")),
                opts);

        assertEquals(1, diffs.size());
        assertEquals(List.of(new ColumnDiff("customer", "customer-2", "customer-x")), diffs.get(0).columns());
    }

    @Test
    void binaryValuesDisplayAsHex() {
        ColumnSpec payload = new ColumnSpec("payload", Types.VARBINARY, "VARBINARY", 2);
        TableSpec spec = new TableSpec("t", ID, List.of(ID, payload), 0);

        List<RowDiff> diffs = differ.diff(spec,
                List.of(new RowData(1L, Arrays.asList(1L, new byte[]{1, 2}))),
                List.of(new RowData(1L, Arrays.asList(1L, new byte[]{10, 11}))),
                NormalizeOptions.DEFAULT);

        assertEquals(List.of(new RowDiff(DiffType.MISMATCH, "1",
                List.of(new ColumnDiff("payload", "0102", "0a0b")))), diffs);
    }

    @Test
    void binaryPrimaryKeyMatchesByContent() {
        // 主键按规范化值（十六进制）配对：两个内容相同的不同 byte[] 实例应视为同一行
        ColumnSpec binaryId = new ColumnSpec("id", Types.BINARY, "BINARY", 1);
        TableSpec spec = new TableSpec("t", binaryId, List.of(binaryId, STATUS), 0);

        List<RowDiff> diffs = differ.diff(spec,
                List.of(new RowData(new byte[]{1, 2}, Arrays.asList(new byte[]{1, 2}, "ACTIVE"))),
                List.of(new RowData(new byte[]{1, 2}, Arrays.asList(new byte[]{1, 2}, "INACTIVE"))),
                NormalizeOptions.DEFAULT);

        assertEquals(List.of(new RowDiff(DiffType.MISMATCH, "0102",
                List.of(new ColumnDiff("status", "ACTIVE", "INACTIVE")))), diffs);
    }

    /**
     * CHAR 主键：达梦取回的是定长补空格的串，MySQL 去掉了尾部空格。主键配对走的是规范化后的值，
     * 所以两端的键认得出是同一行；不去尾部空格的话，所有行都会被报成单侧独有。展示值同样是去掉尾部空格之后的。
     */
    @Test
    void charPrimaryKeyIsPairedOnTheNormalizedValue() {
        ColumnSpec charId = new ColumnSpec("id", Types.CHAR, "CHAR", 1);
        TableSpec spec = new TableSpec("t", charId, List.of(charId, STATUS), 0);

        List<RowDiff> diffs = differ.diff(spec,
                List.of(new RowData("ab", Arrays.asList("ab", "ACTIVE")),
                        new RowData("c", Arrays.asList("c", "INACTIVE"))),
                List.of(new RowData("ab        ", Arrays.asList("ab        ", "ACTIVE")),
                        new RowData("c         ", Arrays.asList("c         ", "CHANGED"))),
                NormalizeOptions.DEFAULT);

        // 第一行配对且相同；第二行配对，只有 status 不同
        assertEquals(List.of(new RowDiff(DiffType.MISMATCH, "c",
                List.of(new ColumnDiff("status", "INACTIVE", "CHANGED")))), diffs);
    }

    /** created_at 两端取同一时刻；amount 以字符串构造，保留标度（DECIMAL(12,2) 的驱动取值形态）。 */
    private static RowData row(long id, Object customer, String amount, Object status) {
        return new RowData(id, Arrays.asList(id, customer, new BigDecimal(amount), status, at(0)));
    }

    private static Timestamp at(int nano) {
        return Timestamp.valueOf(LocalDateTime.of(2026, 1, 2, 3, 4, 5, nano));
    }
}
