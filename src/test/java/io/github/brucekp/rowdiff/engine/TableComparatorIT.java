package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.demo.DemoDataGenerator;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.Dialects;
import io.github.brucekp.rowdiff.dialect.MysqlDialect;
import io.github.brucekp.rowdiff.engine.Support.ConnectionFactory;
import io.github.brucekp.rowdiff.model.DiffType;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.RowDiff;
import io.github.brucekp.rowdiff.model.TableSpec;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static io.github.brucekp.rowdiff.engine.Support.CompareOptions;
import static io.github.brucekp.rowdiff.engine.Support.TablePair;
import static io.github.brucekp.rowdiff.engine.Support.TableResult;
import static io.github.brucekp.rowdiff.engine.Support.TableStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
                new CompareOptions(5, NormalizeOptions.DEFAULT));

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
        // 源端取空后目标端还有剩余行，这一页也计入不一致块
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

    // ---- 元数据：表不存在与无主键是两回事；表名只差大小写时用库中实际的表名 ----

    /** 表不存在：加载结果为空，不会报成「无主键」。 */
    @Test
    void missingTableLoadsAsEmpty() throws Exception {
        try (Connection c = conn(MYSQL)) {
            assertTrue(new MetaLoader().loadTable(c, "no_such_table").isEmpty());
        }
    }

    /** 表存在但没有主键：照样报「无主键」，不会被当成缺表。 */
    @Test
    void tableWithoutPrimaryKeyIsRejectedAsNoPrimaryKey() throws Exception {
        try (Connection c = conn(MYSQL); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS gaps_no_pk");
            st.execute("CREATE TABLE gaps_no_pk (id BIGINT, v VARCHAR(20))");
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> new MetaLoader().loadTable(c, "gaps_no_pk"));
            assertTrue(e.getMessage().contains("无主键"), e.getMessage());
            assertFalse(e.getMessage().contains("不存在"), e.getMessage());
        }
    }

    /** 表名只差大小写（Linux 上 MySQL 的表名区分大小写）：按不区分大小写找到唯一的那张表，规格用库中实际的表名。 */
    @Test
    void tableNameIsResolvedIgnoringCase() throws Exception {
        try (Connection c = conn(MYSQL); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS Gaps_Mixed");
            st.execute("CREATE TABLE Gaps_Mixed (id BIGINT PRIMARY KEY, v VARCHAR(20))");

            TableSpec spec = new MetaLoader().loadTable(c, "gaps_mixed").orElseThrow();

            assertEquals("Gaps_Mixed", spec.name());
            assertEquals("SELECT COUNT(*) FROM `Gaps_Mixed`", new MysqlDialect().countSql(spec.name()));
            st.execute("DROP TABLE Gaps_Mixed");
        }
    }

    // ---- 明细上限：差异行数全量累计，明细停在上限；截断时保留哪些行取决于明细的输出顺序 ----

    /** 目标端尾部多出 12 行（超过一页），明细上限 5：明细是目标端主键序的前 5 行，差异行数仍是 12。 */
    @Test
    void targetTailIsCappedAtMaxDetailWhileDiffRowCountStaysFull() {
        List<Long> tail = new ArrayList<>();
        for (long id = 301; id <= 312; id++) tail.add(id);

        TableResult result = compareKeys(spacedIds(30), join(spacedIds(30), tail), 5, ProgressSink.noop());

        assertDetails(result, DiffType.ONLY_TARGET, "301", "302", "303", "304", "305");
        assertTrue(result.detailsTruncated());
        assertEquals(12, result.totalDiffRows());
    }

    /** 目标端在前两块的范围内多出 15 行，明细上限 5：全部计入差异行数，明细保留目标端主键序的前 5 行。 */
    @Test
    void extraTargetRowsInsideChunksAreCappedAtMaxDetail() {
        List<Long> target = new ArrayList<>();
        for (long id = 10; id <= 300; id += 10) {
            target.add(id);
            if (id <= 150) target.add(id + 5);
        }

        TableResult result = compareKeys(spacedIds(30), target, 5, ProgressSink.noop());

        assertDetails(result, DiffType.ONLY_TARGET, "15", "25", "35", "45", "55");
        assertTrue(result.detailsTruncated());
        assertEquals(15, result.totalDiffRows());
    }

    /**
     * 第一块里既有仅源端有的行（20），又有仅目标端有的行（15、25、35；目标端在这一块的范围里超过一页），明细上限 3：
     * 先列源端主键序的差异，再列仅目标端有的行，截断按这个顺序进行；差异行数仍是 4。
     */
    @Test
    void detailsListSourceSideDiffsBeforeExtraTargetRowsWhenCapped() {
        List<Long> target = new ArrayList<>(spacedIds(30));
        target.remove(Long.valueOf(20));
        target.addAll(List.of(15L, 25L, 35L));

        TableResult result = compareKeys(spacedIds(30), target, 3, ProgressSink.noop());

        assertEquals(List.of(new RowDiff(DiffType.ONLY_SOURCE, "20", List.of()),
                new RowDiff(DiffType.ONLY_TARGET, "15", List.of()),
                new RowDiff(DiffType.ONLY_TARGET, "25", List.of())), result.details());
        assertTrue(result.detailsTruncated());
        assertEquals(4, result.totalDiffRows());
        assertEquals(1, result.mismatchedChunks());
    }

    /** 断言：表判为不一致，明细恰好是给定类型、给定主键的行（差异行数另行断言）。 */
    private static void assertDetails(TableResult result, DiffType type, String... pks) {
        assertEquals(TableStatus.MISMATCH, result.status());
        assertEquals(Arrays.stream(pks).map(pk -> new RowDiff(type, pk, List.of())).toList(), result.details());
    }

    // ---- 进度回调抛异常：回调只用于展示，不能改变比对结果 ----

    /** 结束回调抛运行时异常：表不能因此标成失败，结束回调也不能被调用第二次。 */
    @Test
    void throwingFinishedCallbackDoesNotFailTheTableOrRepeatTheCallback() {
        ThrowingSink sink = new ThrowingSink(true);

        TableResult result = compareKeys(spacedIds(30), spacedIds(30), 1000, sink);

        assertEquals(TableStatus.CONSISTENT, result.status());
        assertEquals(1, sink.finishedCalls);
    }

    /** 开始、块进度回调抛运行时异常：比对照常完成，结束回调恰好调用一次并拿到真实结果。 */
    @Test
    void throwingProgressCallbackDoesNotFailTheTable() {
        ThrowingSink sink = new ThrowingSink(false);

        TableResult result = compareKeys(spacedIds(30), spacedIds(30), 1000, sink);

        assertEquals(TableStatus.CONSISTENT, result.status());
        assertEquals(1, sink.finishedCalls);
        assertEquals(TableStatus.CONSISTENT, sink.lastStatus);
    }

    // ---- 引擎层：连接打不开只把本表标成失败；比对成功后关不掉连接不改写结果 ----

    /** 比对成功之后关闭连接出错：这张表的结果照常保留（一致），不改写成失败。 */
    @Test
    void closeFailureAfterCompareKeepsTheTableResult() throws Exception {
        List<TablePair> tables = loadIdenticalTables();

        List<TableResult> results = new CompareEngine(KEYS_CHUNK, 1, 2).run(tables, mysql(), mysql(),
                failingClose(MYSQL), failingClose(MYSQL2), CompareOptions.DEFAULT, ProgressSink.noop());

        assertEquals(1, results.size());
        assertEquals(TableStatus.CONSISTENT, results.get(0).status(), results.get(0).summary());
    }

    /** 连接打不开（比对之外的失败）：只把这一张表标成失败并写明原因。 */
    @Test
    void connectionThatCannotBeOpenedFailsOnlyThatTable() throws Exception {
        List<TablePair> tables = loadIdenticalTables();

        List<TableResult> results = new CompareEngine(KEYS_CHUNK, 1, 2).run(tables, mysql(), mysql(),
                () -> { throw new SQLException("连接被拒绝（模拟）"); }, () -> conn(MYSQL2),
                CompareOptions.DEFAULT, ProgressSink.noop());

        assertEquals(1, results.size());
        assertEquals(TableStatus.FAILED, results.get(0).status());
        assertEquals("连接被拒绝（模拟）", results.get(0).error());
    }

    /** 两端各造一张相同的 gaps 表（30 行）并加载比对规格；加载用的连接随用随关。 */
    private List<TablePair> loadIdenticalTables() throws Exception {
        try (Connection source = conn(MYSQL); Connection target = conn(MYSQL2)) {
            seedKeys(source, spacedIds(30));
            seedKeys(target, spacedIds(30));
            return List.of(loadPair(source, target, KEYS_TABLE));
        }
    }

    private static Dialect mysql() {
        return Dialects.of(MYSQL.getJdbcUrl());
    }

    /** 打开真实连接并包一层代理：close() 抛异常，其余方法原样转给真实连接。 */
    private ConnectionFactory failingClose(MySQLContainer<?> container) {
        return () -> {
            Connection real = conn(container);
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("close")) {
                            throw new SQLException("关闭连接失败（模拟）");
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        };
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

    /** 两端各建一张 gaps 表（id BIGINT 主键 + v），按给定的主键造数后以每块 10 行比对，明细上限 1000。 */
    private TableResult compareKeys(List<Long> sourceIds, List<Long> targetIds) {
        return compareKeys(sourceIds, targetIds, 1000, ProgressSink.noop());
    }

    /** 同上，并指定明细上限与进度回调。 */
    private TableResult compareKeys(List<Long> sourceIds, List<Long> targetIds, int maxDetail, ProgressSink sink) {
        try (Connection source = conn(MYSQL); Connection target = conn(MYSQL2)) {
            seedKeys(source, sourceIds);
            seedKeys(target, targetIds);
            return new TableComparator(KEYS_CHUNK).compare(loadPair(source, target, KEYS_TABLE),
                    Dialects.of(MYSQL.getJdbcUrl()), source, Dialects.of(MYSQL2.getJdbcUrl()), target,
                    new CompareOptions(maxDetail, NormalizeOptions.DEFAULT), sink, null);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 两端各加载自己的规格并按名称对齐列。 */
    private static TablePair loadPair(Connection source, Connection target, String table) throws SQLException {
        MetaLoader loader = new MetaLoader();
        return TablePair.align(table, loader.loadTable(source, table).orElseThrow(),
                loader.loadTable(target, table).orElseThrow());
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
            return new TableComparator(5000)
                    .compare(loadPair(source, target, TABLE), Dialects.of(MYSQL.getJdbcUrl()), source,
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

    /** 回调抛异常的 sink：throwOnFinished 为 true 时结束回调抛异常，否则开始与块进度回调抛异常；并统计结束回调的调用次数。 */
    private static final class ThrowingSink implements ProgressSink {
        private final boolean throwOnFinished;
        private int finishedCalls;
        private TableStatus lastStatus;

        private ThrowingSink(boolean throwOnFinished) {
            this.throwOnFinished = throwOnFinished;
        }

        @Override public void began(String table) {
            if (!throwOnFinished) throw new IllegalStateException("began 回调故障");
        }

        @Override public void chunkDone(String table, long chunksDone) {
            if (!throwOnFinished) throw new IllegalStateException("chunkDone 回调故障");
        }

        @Override public void finished(String table, TableResult result) {
            finishedCalls++;
            lastStatus = result.status();
            if (throwOnFinished) throw new IllegalStateException("finished 回调故障");
        }
    }
}