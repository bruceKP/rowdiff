package io.github.brucekp.rowdiff.cli;

import io.github.brucekp.rowdiff.CliMain;
import io.github.brucekp.rowdiff.demo.DemoDataGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CLI 端到端：双 MySQL 容器 → execute 全链路 → report.md + 退出码 0/1/2。 */
@Testcontainers
class CliEndToEndIT {

    private static final long ROWS = 5000;

    @Container
    static final MySQLContainer<?> SOURCE = new MySQLContainer<>("mysql:8.0")
            .withUsername("rowdiff")
            .withPassword("rowdiff")
            .withDatabaseName("demo");

    @Container
    static final MySQLContainer<?> TARGET = new MySQLContainer<>("mysql:8.0")
            .withUsername("rowdiff")
            .withPassword("rowdiff")
            .withDatabaseName("demo");

    @TempDir
    Path outDir;

    @Test
    void identicalTablesExitZeroAndWriteReport() throws Exception {
        String table = "orders_ok";
        seed(SOURCE, table, 0.0);
        seed(TARGET, table, 0.0);

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table)));

        assertEquals(0, exit[0]);
        Path report = outDir.resolve("report.md");
        assertTrue(Files.exists(report), "report.md 应落盘");
        String md = Files.readString(report);
        assertTrue(md.startsWith("# rowdiff 校验报告"), md);
        assertTrue(md.contains("| " + table + " | 一致 | 5000 | 5000 | 0 | 0 |"), md);
        assertTrue(stdout.contains(table), stdout);
        assertTrue(stdout.contains("报告已写入"), stdout);
    }

    @Test
    void injectedDiffExitsOneAndReportShowsMismatch() throws Exception {
        String table = "orders_diff";
        seed(SOURCE, table, 0.0);
        seed(TARGET, table, 0.01);

        int exit = CliMain.execute(args(table));

        assertEquals(1, exit);
        String md = Files.readString(outDir.resolve("report.md"));
        assertTrue(md.contains("| " + table + " | 不一致 | 5000 | 5000 |"), md);
        // L3 行级明细：造数器每个被篡改的行同时改 customer/amount/status/created_at 四列，报告里对应 4 行 MISMATCH
        long mutated = countMutated(TARGET, table);
        assertTrue(mutated > 0, "注入率 1% 下目标端应有被篡改的行");
        assertEquals(mutated * 4, countLines(md, "| MISMATCH | "), "报告中的列级明细行数：" + md);
        // 「差异行数」是全量差异行数：等于目标端实际被篡改的行数（5000 行 = 1 个分块）
        assertTrue(md.contains("| " + table + " | 不一致 | 5000 | 5000 | 1 | " + mutated + " |"), md);
        // 列级明细定位到具体的列和两端的值（取主键最小的被篡改行）
        long id = queryLong(TARGET, "SELECT MIN(id) FROM " + table + " WHERE customer LIKE 'mutated-%'");
        assertTrue(hasLine(md, "| MISMATCH | " + id + " | customer | customer-[0-9]+ | mutated-0 |"), md);
        assertTrue(hasLine(md, "| MISMATCH | " + id + " | status | (ACTIVE|INACTIVE) | corrupted0 |"), md);
        assertTrue(hasLine(md, "| MISMATCH | " + id + " | amount | [0-9]+(\\.[0-9]+)? | [0-9]+(\\.[0-9]+)? |"), md);
        assertTrue(hasLine(md, "| MISMATCH | " + id + " | created_at | [^|]+ | [^|]+ |"), md);
    }

    /**
     * 源侧缺表（目标侧有）：状态记为 MISSING_TABLE（不再是元数据阶段整体失败），错误信息写明缺表的是源端。
     * 退出码沿用现有口径（任一表非 CONSISTENT 即 1），其余表照常比对并产出报告。
     */
    @Test
    void missingTableOnSourceIsReportedWithTheSide() throws Exception {
        String table = "only_target";
        seed(TARGET, table, 0.0);

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table)));

        assertEquals(1, exit[0]);
        String md = Files.readString(outDir.resolve("report.md"));
        assertTrue(md.contains("| " + table + " | 表缺失 |"), md);
        assertTrue(stdout.contains(table + "：表缺失（源端不存在）"), stdout);
    }

    /** 目标侧缺表（源侧有）：状态 MISSING_TABLE，错误信息写明缺表的是目标端。 */
    @Test
    void missingTableOnTargetIsReportedWithTheSide() throws Exception {
        String table = "only_source";
        seed(SOURCE, table, 0.0);

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table)));

        assertEquals(1, exit[0]);
        String md = Files.readString(outDir.resolve("report.md"));
        assertTrue(md.contains("| " + table + " | 表缺失 |"), md);
        assertTrue(stdout.contains(table + "：表缺失（目标端不存在）"), stdout);
    }

    /** 两端都没有这张表：状态 MISSING_TABLE，错误信息把两端都写上。 */
    @Test
    void missingTableOnBothSidesNamesBothSides() throws Exception {
        String table = "no_such_table";

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table)));

        assertEquals(1, exit[0]);
        assertTrue(stdout.contains(table + "：表缺失（源端与目标端都不存在）"), stdout);
    }

    /** 缺表不影响其余的表：同一批里另一张表照常比对，结果按请求顺序列出。 */
    @Test
    void missingTableDoesNotStopOtherTables() throws Exception {
        String present = "orders_present";
        seed(SOURCE, present, 0.0);
        seed(TARGET, present, 0.0);

        int exit = CliMain.execute(args("no_such_table", present));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit, md);
        assertTrue(md.contains("| no_such_table | 表缺失 |"), md);
        assertTrue(md.contains("| " + present + " | 一致 | 5000 | 5000 | 0 | 0 |"), md);
        assertTrue(md.indexOf("| no_such_table | 表缺失 |") < md.indexOf("| " + present + " | 一致 |"),
                "结果应按请求顺序排列：" + md);
    }

    /**
     * 两端的主键列名对不上（源端主键是 id、目标端主键是 order_no，目标端也没有 id 列）：这张表比对不了，
     * 状态 FAILED，原因写明是哪一端缺主键列；同一批里其余的表照常比对。
     */
    @Test
    void primaryKeyColumnMissingOnOneSideFailsOnlyThatTable() throws Exception {
        String table = "pk_mismatch";
        createTable(SOURCE, table, "id BIGINT PRIMARY KEY, v VARCHAR(20)");
        createTable(TARGET, table, "order_no BIGINT PRIMARY KEY, v VARCHAR(20)");
        String present = "orders_present";
        seed(SOURCE, present, 0.0);
        seed(TARGET, present, 0.0);

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table, present)));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit[0], md);
        assertTrue(stdout.contains(table + "：失败（"), stdout);
        assertTrue(stdout.contains("目标端缺主键列 id"), stdout);
        assertTrue(stdout.contains("源端缺主键列 order_no"), stdout);
        assertTrue(md.contains("| " + present + " | 一致 | 5000 | 5000 | 0 | 0 |"), md);
    }

    /** 表存在但没有主键：仍按原样报「无主键」（与缺表区分开），整体执行失败返回 2。 */
    @Test
    void tableWithoutPrimaryKeyIsNotReportedAsMissing() throws Exception {
        String table = "no_pk";
        createTable(table, "id BIGINT, v VARCHAR(20)");

        int[] exit = new int[1];
        String stderr = captureStderr(() -> exit[0] = CliMain.execute(args(table)));

        assertEquals(2, exit[0]);
        assertTrue(stderr.contains("无主键"), stderr);
        assertFalse(stderr.contains("不存在"), "表存在时不该报成缺表：" + stderr);
    }

    /** 表存在但主键由多列组成：报「复合主键」，不与缺表混淆。 */
    @Test
    void tableWithCompositePrimaryKeyIsNotReportedAsMissing() throws Exception {
        String table = "composite_pk";
        createTable(table, "a BIGINT, b BIGINT, v VARCHAR(20), PRIMARY KEY (a, b)");

        int[] exit = new int[1];
        String stderr = captureStderr(() -> exit[0] = CliMain.execute(args(table)));

        assertEquals(2, exit[0]);
        assertTrue(stderr.contains("复合主键"), stderr);
    }

    /** 两端各建一张同定义的表（columnDefinitions 为列定义，不含外层括号）。 */
    private static void createTable(String table, String columnDefinitions) throws Exception {
        createTable(SOURCE, table, columnDefinitions);
        createTable(TARGET, table, columnDefinitions);
    }

    private static void createTable(MySQLContainer<?> container, String table, String columnDefinitions)
            throws Exception {
        try (Connection conn = DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + table);
            st.execute("CREATE TABLE " + table + " (" + columnDefinitions + ")");
        }
    }

    /** 请求比对给定的一张或多张表（按给出的顺序）。 */
    private String[] args(String... tables) {
        return new String[]{
                "--source-url", SOURCE.getJdbcUrl(),
                "--source-user", SOURCE.getUsername(),
                "--source-pass", SOURCE.getPassword(),
                "--target-url", TARGET.getJdbcUrl(),
                "--target-user", TARGET.getUsername(),
                "--target-pass", TARGET.getPassword(),
                "-t", String.join(",", tables),
                "--out", outDir.toString()
        };
    }

    /** 目标端被篡改的行数（篡改行的 customer/status 带固定前缀，与基值不重叠）。 */
    private static long countMutated(MySQLContainer<?> container, String table) throws Exception {
        return queryLong(container, "SELECT COUNT(*) FROM " + table
                + " WHERE customer LIKE 'mutated-%' OR status LIKE 'corrupted%'");
    }

    private static long queryLong(MySQLContainer<?> container, String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword());
             Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** 报告中以 prefix 开头的行数（明细表每个列级差异占一行）。 */
    private static long countLines(String md, String prefix) {
        return md.lines().filter(l -> l.startsWith(prefix)).count();
    }

    private static boolean hasLine(String md, String regex) {
        return md.lines().anyMatch(l -> l.matches(regex));
    }

    private static void seed(MySQLContainer<?> container, String table, double diffRate) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword())) {
            DemoDataGenerator.seed(conn, table, ROWS, diffRate);
        }
    }

    /** 捕获控制台输出，供断言表级汇总使用（测试串行执行，恢复原 stdout）。 */
    private static String captureStdout(IntSupplier action) {
        PrintStream original = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            action.getAsInt();
        } finally {
            System.setOut(original);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    /** 捕获错误输出，供断言失败原因点名表名使用。 */
    private static String captureStderr(IntSupplier action) {
        PrintStream original = System.err;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setErr(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            action.getAsInt();
        } finally {
            System.setErr(original);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }
}