package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.demo.DemoDataGenerator;
import io.github.brucekp.rowdiff.dialect.Dialects;
import io.github.brucekp.rowdiff.model.DiffType;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;

import static io.github.brucekp.rowdiff.engine.Support.CompareOptions;
import static io.github.brucekp.rowdiff.engine.Support.TableResult;
import static io.github.brucekp.rowdiff.engine.Support.TableStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** L1 行数 + L2 keyset 分块哈希 + L3 行级明细闭环：双 MySQL 容器，同种子造数、按注入率制造差异。 */
@Testcontainers
class TableComparatorIT {

    static final long ROWS = 10_000;
    static final String TABLE = "orders";
    static final double DIFF_RATE = 0.001;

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