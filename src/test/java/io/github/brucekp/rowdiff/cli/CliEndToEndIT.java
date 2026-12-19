package io.github.brucekp.rowdiff.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.brucekp.rowdiff.CliMain;
import io.github.brucekp.rowdiff.demo.DemoDataGenerator;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.TableReport;
import io.github.brucekp.rowdiff.report.HtmlReportParsing;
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
import java.util.List;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CLI 端到端：双 MySQL 容器 → execute 全链路 → report.md + report.html + 退出码 0/1/2。 */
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
        // 同一次运行在同一目录下还写出 report.html：文件是结构完好的文档，表级汇总里有这张表
        Path htmlReport = outDir.resolve("report.html");
        assertTrue(Files.exists(htmlReport), "report.html 应落盘");
        String html = Files.readString(htmlReport);
        List<String> cells = HtmlReportParsing.rowCells(HtmlReportParsing.parse(html), table);
        assertEquals(List.of(table, "一致", "5000", "5000", "0", "0"), cells.subList(0, 6), html);
        // 真正比对过的表显示这一张表的耗时；没有明细可展开
        assertTrue(cells.get(6).matches("\\d+ ms"), "比对过的表应显示耗时：" + html);
        assertEquals("—", cells.get(7), html);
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
        // HTML 报告里嵌入的数据与 Markdown 报告同口径：状态不一致、全量差异行数、每个被篡改的行 4 个列级差异
        String html = Files.readString(outDir.resolve("report.html"));
        ReportModel model = new ObjectMapper().readValue(
                HtmlReportParsing.embeddedJson(HtmlReportParsing.parse(html)), ReportModel.class);
        assertEquals(1, model.tables().size(), html);
        TableReport report = model.tables().get(0);
        assertEquals(TableStatus.MISMATCH, report.status());
        assertEquals(mutated, report.detailsCount());
        assertEquals(mutated, report.details().size());
        assertEquals(4, report.details().get(0).columns().size());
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
     * 两端的主键列名不同（源端主键是 id、目标端主键是 order_no）：这张表比对不了，状态 FAILED，
     * 原因写明两端的主键列名；同一批里其余的表照常比对。
     */
    @Test
    void primaryKeyColumnsWithDifferentNamesFailOnlyThatTable() throws Exception {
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
        String reason = "表 pk_mismatch 两端主键列不同：源端 id，目标端 order_no";
        assertTrue(stdout.contains(table + "：失败（" + reason + "）"), stdout);
        assertTrue(md.contains("| " + table + " | 失败：" + reason + " |"), md);
        assertTrue(md.contains("| " + present + " | 一致 | 5000 | 5000 | 0 | 0 |"), md);
    }

    /**
     * 表存在但没有主键：只把这一张表标为失败，原因写明是哪一端的表没有主键；
     * 同一批里正常的表照常完成比对并生成报告。
     */
    @Test
    void tableWithoutPrimaryKeyFailsOnlyThatTable() throws Exception {
        String table = "no_pk";
        createTable(table, "id BIGINT, v VARCHAR(20)");
        String present = "orders_present";
        seed(SOURCE, present, 0.0);
        seed(TARGET, present, 0.0);

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table, present)));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit[0], md);
        assertTrue(stdout.contains(table + "：失败（源端表 no_pk 无主键"), stdout);
        assertTrue(md.contains("| " + table + " | 失败：源端表 no_pk 无主键"), md);
        assertTrue(md.contains("目标端表 no_pk 无主键"), md);
        assertTrue(md.contains("| " + present + " | 一致 | 5000 | 5000 | 0 | 0 |"), md);
    }

    /** 只有目标端的表没有主键（源端的表有）：这张表失败，原因写明是目标端的表。 */
    @Test
    void tableWithoutPrimaryKeyOnTargetOnlyNamesTheTargetSide() throws Exception {
        String table = "no_pk_target";
        createTable(SOURCE, table, "id BIGINT PRIMARY KEY, v VARCHAR(20)");
        createTable(TARGET, table, "id BIGINT, v VARCHAR(20)");

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table)));

        assertEquals(1, exit[0], stdout);
        assertTrue(stdout.contains(table + "：失败（目标端表 no_pk_target 无主键"), stdout);
        assertFalse(stdout.contains("源端表"), stdout);
    }

    /** 表存在但主键由多列组成：这张表失败并写明原因，同一批里其余的表照常比对。 */
    @Test
    void tableWithCompositePrimaryKeyFailsOnlyThatTable() throws Exception {
        String table = "composite_pk";
        createTable(table, "a BIGINT, b BIGINT, v VARCHAR(20), PRIMARY KEY (a, b)");
        String present = "orders_present";
        seed(SOURCE, present, 0.0);
        seed(TARGET, present, 0.0);

        int exit = CliMain.execute(args(table, present));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit, md);
        assertTrue(md.contains("| " + table + " | 失败：源端表 composite_pk 主键为复合主键"), md);
        assertTrue(md.contains("| " + present + " | 一致 | 5000 | 5000 | 0 | 0 |"), md);
    }

    /**
     * 先确认表是否存在，再检查主键：源端缺表，而目标端的同名表又没有主键时，报的应该是缺表，不是无主键。
     */
    @Test
    void missingTableIsReportedBeforePrimaryKeyProblems() throws Exception {
        String table = "only_target_no_pk";
        createTable(TARGET, table, "id BIGINT, v VARCHAR(20)");

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table)));

        assertEquals(1, exit[0], stdout);
        assertTrue(stdout.contains(table + "：表缺失（源端不存在）"), stdout);
        assertFalse(stdout.contains("无主键"), stdout);
    }

    /** 请求的表名与库里的某张表逐字相同时，即使还有一张只差大小写的表，也按逐字相同的那一张比对。 */
    @Test
    void tableNameMatchingExactlyIsUsedEvenWhenAnotherDiffersOnlyByCase() throws Exception {
        String exact = "orders_exact";
        createTable(exact, "id BIGINT PRIMARY KEY, v VARCHAR(20)");
        createTable("Orders_Exact", "id BIGINT PRIMARY KEY, v VARCHAR(20)");

        int exit = CliMain.execute(args(exact));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(0, exit, md);
        assertTrue(md.contains("| " + exact + " | 一致 | 0 | 0 | 0 | 0 |"), md);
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
}