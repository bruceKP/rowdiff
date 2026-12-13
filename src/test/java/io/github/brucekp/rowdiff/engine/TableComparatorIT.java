package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.demo.DemoDataGenerator;
import io.github.brucekp.rowdiff.dialect.Dialects;
import io.github.brucekp.rowdiff.model.DiffType;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.RowDiff;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static io.github.brucekp.rowdiff.engine.Support.CompareOptions;
import static io.github.brucekp.rowdiff.engine.Support.TableResult;
import static io.github.brucekp.rowdiff.engine.Support.TableStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L1 行数 + L2 keyset 分块哈希 + L3 行级明细闭环：双 MySQL 容器。
 * 一部分用例两端同种子造数、按注入率制造差异；另一部分用例两端主键集合不同（有行只在一端存在）。
 */
@Testcontainers
class TableComparatorIT {

    static final long ROWS = 10_000;
    static final String TABLE = "orders";
    static final double DIFF_RATE = 0.001;
    /** 主键集合不同的用例用的表和块大小。 */
    static final String KEYS_TABLE = "gaps";
    static final int KEYS_CHUNK = 10;

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withUsername("rowdiff")
            .withPassword("rowdiff")
            .withDatabaseName("demo");

    // 单库双用户不可行时用两个容器同 schema——Testcontainers MySQL 用两个容器最省事
    @Container
    static final MySQLContainer<?> MYSQL2 = new MySQLContainer<>("mysql:8.0")
            .withUsername("rowdiff")
            .withPassword("rowdiff")
            .withDatabaseName("demo");

    @Test
    void identicalTablesReportConsistent() throws Exception {
        CountingSink sink = new CountingSink();
        TableResult result = runCompare(0.0, sink, CompareOptions.DEFAULT);
        assertEquals(TABLE, result.table());
        assertEquals(TableStatus.CONSISTENT, result.status());
        assertEquals(ROWS, result.sourceRows());
        assertEquals(ROWS, result.targetRows());
        assertEquals(0, result.mismatchedChunks());
        // L2 必须真实执行：10k 行 / 5000 行每块 = 2 块（防"空对空"空转假绿）
        assertEquals(ROWS / 5000, sink.chunks());
        assertTrue(result.elapsedMillis() >= 0);
        // 一致表没有差异行，也就没有明细
        assertEquals(0, result.totalDiffRows());
        assertTrue(result.details().isEmpty());
        assertFalse(result.detailsTruncated());
    }

    @Test
    void injectedDiffReportsMismatch() throws Exception {
        CountingSink sink = new CountingSink();
        TableResult result = runCompare(DIFF_RATE, sink, CompareOptions.DEFAULT);
        assertEquals(TABLE, result.table());
        assertEquals(TableStatus.MISMATCH, result.status());
        assertEquals(ROWS, result.sourceRows());
        assertEquals(ROWS, result.targetRows());
        assertTrue(result.mismatchedChunks() > 0,
                "0.1% 注入率、行数相等时，块摘要应至少有一块不一致");
        // 同种子下差异行数应≈rows*rate：mutate 不扰动随机流，无级联错位
        long mutated = countMutated(MYSQL2);
        long expected = Math.round(ROWS * DIFF_RATE);
        assertTrue(mutated >= expected / 2 && mutated <= expected * 3,
                "差异行数应≈rows*rate=" + expected + "，实际 " + mutated);
        // L3：差异行数是全量（等于目标端实际被篡改的行数），默认上限 1000 未触及时全部进明细
        assertEquals(mutated, result.totalDiffRows());
        assertEquals(mutated, result.details().size());
        assertFalse(result.detailsTruncated());
        assertTrue(result.details().stream().allMatch(d -> d.type() == DiffType.MISMATCH),
                "两端主键集合相同，差异应全部是 MISMATCH：" + result.details());
    }

    /** 明细按 maxDetail 封顶并标记截断；差异行数不受上限影响，仍是全量。 */
    @Test
    void detailsCappedAtMaxDetailWhileDiffRowCountStaysFull() throws Exception {
        TableResult result = runCompare(DIFF_RATE, new CountingSink(),
                new CompareOptions(5000, 5, NormalizeOptions.DEFAULT));

        assertEquals(TableStatus.MISMATCH, result.status());
        assertEquals(5, result.details().size());
        assertTrue(result.detailsTruncated());
        assertEquals(countMutated(MYSQL2), result.totalDiffRows());
    }

    // ---- 两端主键集合不同：目标端必须按源端这一块的主键范围取数，差异行数与明细才是准的 ----
    // 以下用例的源端主键都是 10、20、…、300（30 行），每块 10 行，共 3 块。

    /** 目标端删除一行：只报这一行，只有一个不一致块。 */
    @Test
    void targetMissingRowIsReportedOnce() {
        List<Long> target = spacedIds(30);
        target.remove(Long.valueOf(70));

        TableResult result = compareKeys(spacedIds(30), target);

        assertDiffs(result, DiffType.ONLY_SOURCE, "70");
        assertEquals(1, result.mismatchedChunks());
    }

    /** 目标端插入一行，主键比源端最大值大：源端取完后要把目标端剩下的行取完。 */
    @Test
    void targetRowAboveSourceMaxKeyIsReported() {
        TableResult result = compareKeys(spacedIds(30), join(spacedIds(30), List.of(999L)));

        assertDiffs(result, DiffType.ONLY_TARGET, "999");
        // 源端取空后目标端还有剩余行，按裁定计入不一致块
        assertEquals(1, result.mismatchedChunks());
    }

    /** 目标端插入一行，主键比源端最小值小：第一块的目标端范围里行数超过一页，要接着取。 */
    @Test
    void targetRowBelowSourceMinKeyIsReported() {
        TableResult result = compareKeys(spacedIds(30), join(List.of(5L), spacedIds(30)));

        assertDiffs(result, DiffType.ONLY_TARGET, "5");
        assertEquals(1, result.mismatchedChunks());
    }

    /** 目标端在前两块的范围里各多出若干行（共 15 行）：全部报为仅目标端有，不能有误报，也不能漏报。 */
    @Test
    void extraTargetRowsInsideChunksAreAllReported() {
        List<Long> target = new ArrayList<>();
        for (long id = 10; id <= 300; id += 10) {
            target.add(id);
            if (id <= 150) target.add(id + 5);
        }

        TableResult result = compareKeys(spacedIds(30), target);

        assertDiffs(result, DiffType.ONLY_TARGET, "15", "25", "35", "45", "55", "65", "75", "85", "95",
                "105", "115", "125", "135", "145", "155");
        assertEquals(2, result.mismatchedChunks());
    }

    /** 目标端比源端多出 12 行，主键都比源端最大值大：超过一页的尾部也要全部取到。 */
    @Test
    void targetTailLongerThanOnePageIsFullyReported() {
        List<Long> tail = new ArrayList<>();
        for (long id = 301; id <= 312; id++) tail.add(id);

        TableResult result = compareKeys(spacedIds(30), join(spacedIds(30), tail));

        assertDiffs(result, DiffType.ONLY_TARGET, "301", "302", "303", "304", "305", "306", "307",
                "308", "309", "310", "311", "312");
        assertEquals(1, result.mismatchedChunks());
    }

    /** 源表是空的：目标端的每一行都是仅目标端有。 */
    @Test
    void emptySourceReportsEveryTargetRow() {
        List<Long> target = new ArrayList<>();
        for (long id = 1; id <= 12; id++) target.add(id);

        TableResult result = compareKeys(List.of(), target);

        assertDiffs(result, DiffType.ONLY_TARGET, "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12");
        assertEquals(1, result.mismatchedChunks());
    }

    /** 断言：表判为不一致，差异明细恰好是给定类型、给定主键的行，差异行数等于主键个数。 */
    private static void assertDiffs(TableResult result, DiffType type, String... pks) {
        assertEquals(TableStatus.MISMATCH, result.status());
        List<RowDiff> expected = Arrays.stream(pks).map(pk -> new RowDiff(type, pk, List.of())).toList();
        assertEquals(expected, result.details());
        assertEquals(pks.length, result.totalDiffRows());
    }

    /** 主键 10、20、…（count 行）。 */
    private static List<Long> spacedIds(int count) {
        List<Long> ids = new ArrayList<>();
        for (int i = 1; i <= count; i++) ids.add((long) i * 10);
        return ids;
    }

    private static List<Long> join(List<Long> first, List<Long> second) {
        List<Long> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }

    /** 两端各建一张 gaps 表（id BIGINT 主键 + v），按给定的主键造数后以每块 10 行比对。 */
    private TableResult compareKeys(List<Long> sourceIds, List<Long> targetIds) {
        try (Connection source = conn(MYSQL); Connection target = conn(MYSQL2)) {
            seedKeys(source, sourceIds);
            seedKeys(target, targetIds);
            var spec = new MetaLoader()
                    .load(source, Dialects.of(MYSQL.getJdbcUrl()), Set.of(KEYS_TABLE))
                    .get(KEYS_TABLE);
            return new TableComparator(KEYS_CHUNK).compare(spec, Dialects.of(MYSQL.getJdbcUrl()), source,
                    Dialects.of(MYSQL2.getJdbcUrl()), target,
                    new CompareOptions(KEYS_CHUNK, 1000, NormalizeOptions.DEFAULT), ProgressSink.noop(), null);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void seedKeys(Connection c, List<Long> ids) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + KEYS_TABLE);
            st.execute("CREATE TABLE " + KEYS_TABLE + " (id BIGINT PRIMARY KEY, v VARCHAR(20))");
            if (!ids.isEmpty()) {
                st.execute("INSERT INTO " + KEYS_TABLE + " VALUES " + ids.stream()
                        .map(id -> "(" + id + ",'v" + id + "')").collect(Collectors.joining(",")));
            }
        }
    }

    /** 两端同种子造数（目标端按 diffRate 注入差异），加载源端规格后跑 L1+L2+L3。 */
    private TableResult runCompare(double diffRate, ProgressSink sink, CompareOptions opts) throws Exception {
        try (Connection source = conn(MYSQL); Connection target = conn(MYSQL2)) {
            DemoDataGenerator.seed(source, TABLE, ROWS, 0.0);
            DemoDataGenerator.seed(target, TABLE, ROWS, diffRate);
            var spec = new MetaLoader()
                    .load(source, Dialects.of(MYSQL.getJdbcUrl()), Set.of(TABLE))
                    .get(TABLE);
            return new TableComparator(5000)
                    .compare(spec, Dialects.of(MYSQL.getJdbcUrl()), source,
                            Dialects.of(MYSQL2.getJdbcUrl()), target,
                            opts, sink, null);
        }
    }

    /** 目标端篡改行计数（篡改行的 customer/status 带固定前缀，与基值不重叠）。 */
    private long countMutated(MySQLContainer<?> c) throws SQLException {
        try (Connection conn = conn(c); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + TABLE
                     + " WHERE customer LIKE 'mutated-%' OR status LIKE 'corrupted%'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private Connection conn(MySQLContainer<?> c) throws SQLException {
        return DriverManager.getConnection(c.getJdbcUrl(), c.getUsername(), c.getPassword());
    }

    /** 计数器 sink：chunkDone 记录累计块数，用于证明 L2 真实执行。 */
    private static final class CountingSink implements ProgressSink {
        private long chunks;

        @Override public void began(String table) {}

        @Override public void chunkDone(String table, long chunksDone) { this.chunks = chunksDone; }

        @Override public void finished(String table, TableResult result) {}

        long chunks() { return this.chunks; }
    }
}