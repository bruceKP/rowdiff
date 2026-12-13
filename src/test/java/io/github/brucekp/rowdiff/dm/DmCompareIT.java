package io.github.brucekp.rowdiff.dm;

import io.github.brucekp.rowdiff.CliMain;
import io.github.brucekp.rowdiff.core.ValueNormalizer;
import io.github.brucekp.rowdiff.demo.DemoDataGenerator;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.Dialects;
import io.github.brucekp.rowdiff.engine.MetaLoader;
import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.TableSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 达梦跨库集成：源 MySQL（Testcontainers 一次性容器）→ 目标达梦（本机常驻实例，不走 Testcontainers）。
 * 每个场景对达梦两种初始化各跑一遍（spec §10.3）：大小写不敏感 5236 / 大小写敏感 5237。
 * 两个实例的启动方式见 docker-compose.yml 与 scripts/dm8-sensitive.sh；仅 {@code mvn -Pdm test} 运行本类。
 */
@Tag("dm")
@Testcontainers
class DmCompareIT {

    /** 大小写不敏感实例（CASE_SENSITIVE=0）。 */
    static final String DM_CASE_INSENSITIVE = "jdbc:dm://localhost:5236";
    /** 大小写敏感实例（CASE_SENSITIVE=1）：未加引号的标识符会被转成大写。 */
    static final String DM_CASE_SENSITIVE = "jdbc:dm://localhost:5237";
    static final String DM_USER = "SYSDBA";
    static final String DM_PASS = "SYSDBA";

    static final long ROWS = 50_000;
    /** 注入率 0.1%：5 万行约 50 行被篡改。 */
    static final double DIFF_RATE = 0.001;

    /** rewriteBatchedStatements：5 万行造数按批改写为多值 INSERT；不开则逐行自动提交，单次造数约 100 秒。 */
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withUsername("rowdiff")
            .withPassword("rowdiff")
            .withDatabaseName("demo")
            .withUrlParam("rewriteBatchedStatements", "true");

    @TempDir
    Path outDir;

    /** 本次调用所用的达梦实例与其上造过的表（达梦实例是常驻开发库，用完即删，见 {@link #dropDmTables()}）。 */
    private String dmUrl;
    private final List<String> dmTables = new ArrayList<>();

    /**
     * 两种达梦实例各跑一遍（spec §10.3）。每项带上该实例应有的大写敏感模式：
     * 造数器给所有标识符加引号，两端列名都是小写，比对本身区分不出实例模式，
     * 所以模式由 {@link #assertCaseSensitiveMode(String, String)} 逐用例核对。
     */
    static Stream<Arguments> dmInstances() {
        return Stream.of(
                Arguments.of(DM_CASE_INSENSITIVE, "0"),
                Arguments.of(DM_CASE_SENSITIVE, "1"));
    }

    /** 场景 1：双端各造 5 万行零差异 → 退出码 0，报告标一致。 */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void identicalTablesExitZero(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "orders_dm_zero";
        seedMysql(table, 0.0);
        seedDm(dmUrl, table, 0.0);

        int exit = execute(dmUrl, table);

        // 报告随断言消息一并输出：表级失败（FAILED）的原因在报告里
        Path report = outDir.resolve("report.md");
        String md = Files.exists(report) ? Files.readString(report) : "<未生成报告>";
        assertEquals(0, exit, md);
        assertTrue(md.contains("| " + table + " | 一致 | " + ROWS + " | " + ROWS + " | 0 | 0 |"), md);
    }

    /** 场景 2：达梦侧注入 0.1% 差异 → 退出码 1，报告标不一致。 */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void injectedDiffExitsOneAndReportShowsMismatch(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "orders_dm_diff";
        seedMysql(table, 0.0);
        seedDm(dmUrl, table, DIFF_RATE);

        assertMismatch(dmUrl, table);

        // 不一致确由注入产生：达梦侧被篡改的行数应≈rows*rate（篡改行的 customer/status 带固定前缀）
        long mutated = queryLong(dmUrl, "SELECT COUNT(*) FROM \"" + table
                + "\" WHERE \"customer\" LIKE 'mutated-%' OR \"status\" LIKE 'corrupted%'");
        long expected = Math.round(ROWS * DIFF_RATE);
        assertTrue(mutated >= expected / 2 && mutated <= expected * 3,
                "达梦侧差异行数应≈rows*rate=" + expected + "，实际 " + mutated);
    }

    /** 场景 3：金额 DECIMAL 与时间列确实进入比对（不被跳过），且跨库取值规范化结果一致。 */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void decimalAndTimestampColumnsEnterComparison(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "orders_dm_types";
        seedMysql(table, 0.0);
        seedDm(dmUrl, table, 0.0);
        assertTypesRouteAlike(dmUrl, table);

        // 取中间一行：落在非首页分块，顺带走到达梦 keyset 翻页（WHERE pk > ?）
        long id = ROWS / 2;
        // 只把金额加 0.01（DECIMAL(12,2) 的最小刻度）→ 判不一致，说明金额列参与了比对
        updateDm(dmUrl, "UPDATE \"" + table + "\" SET \"amount\" = \"amount\" + 0.01 WHERE \"id\" = ?", id);
        // 只改一行，就应恰好一个分块摘要不同：为 0 说明该列没进比对，大于 1 说明 keyset 翻页有行重叠
        assertEquals(1, assertMismatch(dmUrl, table), "金额列单独改动后的不一致块数");
        // L3 跨库明细：差异定位到这一行的 amount 列
        String md = Files.readString(outDir.resolve("report.md"));
        assertTrue(md.contains("| MISMATCH | " + id + " | amount | "), md);

        // 重新造数还原后只把时间挪后 1 秒 → 判不一致，说明时间列参与了比对
        seedDm(dmUrl, table, 0.0);
        updateDm(dmUrl, "UPDATE \"" + table + "\" SET \"created_at\" = DATEADD(SECOND, 1, \"created_at\")"
                + " WHERE \"id\" = ?", id);
        assertEquals(1, assertMismatch(dmUrl, table), "时间列单独改动后的不一致块数");
        assertTrue(Files.readString(outDir.resolve("report.md"))
                .contains("| MISMATCH | " + id + " | created_at | "), "时间列差异的行级明细");
    }

    /**
     * 场景 4：达梦侧缺一行，并在末尾多出一行（两端主键集合不同）。
     * 达梦一侧要按源端每一块的主键范围取数（带上限的 SQL），源端取完后还要把剩下的行取完。
     * 差异应恰好是这两行；不一致块是缺行所在的块加上尾部的一块。
     */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void missingAndExtraRowsOnDamengAreReportedExactly(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "orders_dm_gap";
        seedMysql(table, 0.0);
        seedDm(dmUrl, table, 0.0);
        long missing = ROWS / 2;
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement()) {
            assertEquals(1, st.executeUpdate("DELETE FROM \"" + table + "\" WHERE \"id\" = " + missing),
                    "应恰好删除一行");
            st.executeUpdate("INSERT INTO \"" + table + "\" VALUES (" + (ROWS + 1)
                    + ", 'dm-extra', 1.00, 'EXTRA', CURRENT_TIMESTAMP)");
        }

        assertEquals(2, assertMismatch(dmUrl, table), "不一致块数：缺行所在的块，加上尾部多出的一块");
        String md = Files.readString(outDir.resolve("report.md"));
        // 删一行、加一行，两端行数相等；差异行数是 2
        assertTrue(md.contains("| " + table + " | 不一致 | " + ROWS + " | " + ROWS + " | 2 | 2 |"), md);
        assertTrue(md.contains("| ONLY_SOURCE | " + missing + " | | | |\n"), md);
        assertTrue(md.contains("| ONLY_TARGET | " + (ROWS + 1) + " | | | |\n"), md);
    }

    /**
     * 比对规格取源端（MySQL）元数据，达梦一侧按同一份 sqlType 规范化。
     * 断言金额=DECIMAL、时间=TIMESTAMP 且都不是 LOB；两端首行逐列规范化结果相同（即达梦取回类型被正确路由）。
     */
    private void assertTypesRouteAlike(String dmUrl, String table) throws Exception {
        Dialect mysqlDialect = Dialects.of(MYSQL.getJdbcUrl());
        Dialect dmDialect = Dialects.of(dmUrl);
        try (Connection mysql = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Connection dm = dmConnection(dmUrl)) {
            TableSpec spec = new MetaLoader().load(mysql, mysqlDialect, Set.of(table)).get(table);
            ColumnSpec amount = column(spec, "amount");
            ColumnSpec createdAt = column(spec, "created_at");
            assertEquals(Types.DECIMAL, amount.sqlType(), "金额列的 JDBC 类型");
            assertEquals(Types.TIMESTAMP, createdAt.sqlType(), "时间列的 JDBC 类型");
            assertFalse(amount.isLob() || createdAt.isLob(), "金额/时间列不应按 LOB 跳过");

            List<Object> fromMysql = firstRow(mysql, mysqlDialect, spec);
            List<Object> fromDm = firstRow(dm, dmDialect, spec);
            ValueNormalizer normalizer = new ValueNormalizer();
            for (int i = 0; i < spec.columns().size(); i++) {
                ColumnSpec col = spec.columns().get(i);
                String expected = normalizer.normalize(fromMysql.get(i), col, NormalizeOptions.DEFAULT);
                String actual = normalizer.normalize(fromDm.get(i), col, NormalizeOptions.DEFAULT);
                assertEquals(expected, actual, "列 " + col.name() + " 两端规范化结果");
                assertNotEquals("lob:skipped", actual, "列 " + col.name() + " 不应被跳过");
            }
            // 达梦驱动取回类型：DECIMAL → BigDecimal；TIMESTAMP → java.sql.Timestamp（驱动子类同样满足）
            assertInstanceOf(BigDecimal.class, fromDm.get(spec.columns().indexOf(amount)), "达梦金额列取回类型");
            assertInstanceOf(Timestamp.class, fromDm.get(spec.columns().indexOf(createdAt)), "达梦时间列取回类型");
        }
    }

    /** 跑一次 CLI，断言退出码 1、报告标不一致且至少一个块摘要不同，返回「不一致块」数。 */
    private long assertMismatch(String dmUrl, String table) throws Exception {
        Path report = outDir.resolve("report.md");
        Files.deleteIfExists(report); // 同一用例内的上一次报告不能冒充本次结果
        int exit = execute(dmUrl, table);

        assertEquals(1, exit);
        String md = Files.readString(report);
        assertTrue(md.contains("| " + table + " | 不一致 | " + ROWS + " | " + ROWS + " |"), md);
        long chunks = mismatchedChunks(md, table);
        assertTrue(chunks > 0, "至少一个块摘要应不一致：" + md);
        return chunks;
    }

    private int execute(String dmUrl, String table) {
        return CliMain.execute(
                "--source-url", MYSQL.getJdbcUrl(),
                "--source-user", MYSQL.getUsername(),
                "--source-pass", MYSQL.getPassword(),
                "--target-url", dmUrl,
                "--target-user", DM_USER,
                "--target-pass", DM_PASS,
                "-t", table,
                "--out", outDir.toString());
    }

    private static void seedMysql(String table, double diffRate) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            DemoDataGenerator.seed(conn, table, ROWS, diffRate);
        }
    }

    private void seedDm(String dmUrl, String table, double diffRate) throws Exception {
        this.dmUrl = dmUrl;
        if (!dmTables.contains(table)) {
            dmTables.add(table);
        }
        try (Connection conn = dmConnection(dmUrl)) {
            DemoDataGenerator.seed(conn, table, ROWS, diffRate);
        }
    }

    /** 达梦实例是常驻开发库而非一次性容器：本次调用造的表用完即删，残留数据会掩盖后续运行的方言问题。 */
    @AfterEach
    void dropDmTables() throws SQLException {
        if (dmUrl == null) {
            return;
        }
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement()) {
            for (String table : dmTables) {
                st.execute("DROP TABLE IF EXISTS \"" + table + "\"");
            }
        }
    }

    private static Connection dmConnection(String url) throws SQLException {
        return DriverManager.getConnection(url, DM_USER, DM_PASS);
    }

    /**
     * 核对达梦实例的大写敏感模式与预期一致：系统函数 CASE_SENSITIVE() 返回 "0"（不敏感）或 "1"（敏感）。
     * 实例若被重建成另一种模式，后面的用例照样会通过，所以每个用例开头先做这道检查。
     */
    private static void assertCaseSensitiveMode(String dmUrl, String expected) throws SQLException {
        String actual;
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT CASE_SENSITIVE()")) {
            rs.next();
            actual = rs.getString(1).trim();
        }
        assertEquals(expected, actual, "达梦实例 " + dmUrl + " 的大写敏感模式与预期不符");
    }

    /** 在达梦侧按主键改一行，并断言恰好改动这一行（防止改动落空让后续断言失真）。 */
    private static void updateDm(String dmUrl, String sql, long id) throws SQLException {
        try (Connection conn = dmConnection(dmUrl); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            assertEquals(1, ps.executeUpdate(), "应恰好改动一行：" + sql);
        }
    }

    private static long queryLong(String dmUrl, String sql) throws SQLException {
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** 取比对首行（主键最小的一行）的全列原值，SQL 走方言 SPI，即真实比对用的那条。 */
    private static List<Object> firstRow(Connection conn, Dialect dialect, TableSpec spec) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(dialect.firstPageSql(spec, 1));
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            List<Object> values = new ArrayList<>();
            for (int i = 1; i <= spec.columns().size(); i++) {
                values.add(rs.getObject(i));
            }
            return values;
        }
    }

    private static ColumnSpec column(TableSpec spec, String name) {
        return spec.columns().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }

    /** 报告表级汇总某行的「不一致块」列（列序：表 | 状态 | 源行数 | 目标行数 | 不一致块 | 差异行数）。 */
    private static long mismatchedChunks(String md, String table) {
        String row = md.lines().filter(l -> l.startsWith("| " + table + " |")).findFirst().orElseThrow();
        return Long.parseLong(row.split("\\|")[5].trim());
    }
}
