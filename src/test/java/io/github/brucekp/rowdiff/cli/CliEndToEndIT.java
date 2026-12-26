package io.github.brucekp.rowdiff.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.brucekp.rowdiff.CliMain;
import io.github.brucekp.rowdiff.ConnectionFaults;
import io.github.brucekp.rowdiff.demo.DemoDataGenerator;
import io.github.brucekp.rowdiff.engine.MetaLoader;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import io.github.brucekp.rowdiff.model.ColumnSpec;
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
import java.util.Arrays;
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
        assertTrue(md.contains("| " + table + " | 表缺失（源端不存在） |"), md);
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
        assertTrue(md.contains("| " + table + " | 表缺失（目标端不存在） |"), md);
        assertTrue(stdout.contains(table + "：表缺失（目标端不存在）"), stdout);
    }

    /** 两端都没有这张表：状态 MISSING_TABLE，错误信息把两端都写上。 */
    @Test
    void missingTableOnBothSidesNamesBothSides() throws Exception {
        String table = "no_such_table";

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table)));

        assertEquals(1, exit[0]);
        String md = Files.readString(outDir.resolve("report.md"));
        // 报告里同样写明两端都缺（与 HTML 报告一致）
        assertTrue(md.contains("| " + table + " | 表缺失（源端与目标端都不存在） |"), md);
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
        assertTrue(md.contains("| no_such_table | 表缺失（源端与目标端都不存在） |"), md);
        assertTrue(md.contains("| " + present + " | 一致 | 5000 | 5000 | 0 | 0 |"), md);
        assertTrue(md.indexOf("| no_such_table | 表缺失（") < md.indexOf("| " + present + " | 一致 |"),
                "结果应按请求顺序排列：" + md);
    }

    /**
     * 两端的主键列名不同（源端主键是 id、目标端主键是 order_no）：这张表比对不了，状态 FAILED，
     * 原因写明两端的主键列名；同一批里其余的表照常比对。
     * 有表失败、且没有任何表不一致或缺表：退出码 2。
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
        assertEquals(2, exit[0], md);
        String reason = "表 pk_mismatch 两端主键列不同：源端 id，目标端 order_no";
        assertTrue(stdout.contains(table + "：失败（" + reason + "）"), stdout);
        assertTrue(md.contains("| " + table + " | 失败：" + reason + " |"), md);
        assertTrue(md.contains("| " + present + " | 一致 | 5000 | 5000 | 0 | 0 |"), md);
    }

    /**
     * 表存在但没有主键：只把这一张表标为失败，原因写明是哪一端的表没有主键；
     * 同一批里正常的表照常完成比对并生成报告。有表失败、没有表不一致或缺表：退出码 2。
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
        assertEquals(2, exit[0], md);
        assertTrue(stdout.contains(table + "：失败（源端表 no_pk 无主键"), stdout);
        assertTrue(md.contains("| " + table + " | 失败：源端表 no_pk 无主键"), md);
        assertTrue(md.contains("目标端表 no_pk 无主键"), md);
        assertTrue(md.contains("| " + present + " | 一致 | 5000 | 5000 | 0 | 0 |"), md);
    }

    /** 只有目标端的表没有主键（源端的表有）：这张表失败，原因写明是目标端的表；只有表失败，退出码 2。 */
    @Test
    void tableWithoutPrimaryKeyOnTargetOnlyNamesTheTargetSide() throws Exception {
        String table = "no_pk_target";
        createTable(SOURCE, table, "id BIGINT PRIMARY KEY, v VARCHAR(20)");
        createTable(TARGET, table, "id BIGINT, v VARCHAR(20)");

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table)));

        assertEquals(2, exit[0], stdout);
        assertTrue(stdout.contains(table + "：失败（目标端表 no_pk_target 无主键"), stdout);
        assertFalse(stdout.contains("源端表"), stdout);
    }

    /** 表存在但主键由多列组成：这张表失败并写明原因，同一批里其余的表照常比对；有表失败而无差异：退出码 2。 */
    @Test
    void tableWithCompositePrimaryKeyFailsOnlyThatTable() throws Exception {
        String table = "composite_pk";
        createTable(table, "a BIGINT, b BIGINT, v VARCHAR(20), PRIMARY KEY (a, b)");
        String present = "orders_present";
        seed(SOURCE, present, 0.0);
        seed(TARGET, present, 0.0);

        int exit = CliMain.execute(args(table, present));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(2, exit, md);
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

    // ---- 退出码规则 ----

    /** 既有表失败又有表不一致：有差异就按差异报，退出码 1（失败不把退出码升级成 2）。 */
    @Test
    void failedTableTogetherWithMismatchedTableExitsOne() throws Exception {
        String noPk = "no_pk_mixed";
        createTable(noPk, "id BIGINT, v VARCHAR(20)");
        String diff = "orders_mixed";
        seed(SOURCE, diff, 0.0);
        seed(TARGET, diff, 0.01);

        int exit = CliMain.execute(args(noPk, diff));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit, md);
        assertTrue(md.contains("| " + noPk + " | 失败：源端表 no_pk_mixed 无主键"), md);
        assertTrue(md.contains("| " + diff + " | 不一致 | 5000 | 5000 |"), md);
    }

    // ---- --ignore-columns ----

    /**
     * 被忽略的列不参与比对（块哈希与明细都跳过）。两端只有被忽略的那一列不同时：
     * 带上参数判一致；不带判不一致，明细定位到这一列。列名不区分大小写，名字两头的空白与空名字都不算数。
     */
    @Test
    void ignoredColumnIsNotCompared() throws Exception {
        String table = "ignored_col";
        createTable(table, "id BIGINT PRIMARY KEY, v VARCHAR(20), updated_at VARCHAR(20)");
        exec(SOURCE, "INSERT INTO " + table + " VALUES (1, 'a', 'same'), (2, 'b', 'CHANGED')");
        exec(TARGET, "INSERT INTO " + table + " VALUES (1, 'a', 'same'), (2, 'b', 'same')");

        int exit = CliMain.execute(withOptions(new String[]{"--ignore-columns", ", Updated_At ,"}, table));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(0, exit, md);
        assertTrue(md.contains("| " + table + " | 一致 | 2 | 2 | 0 | 0 |"), md);

        exit = CliMain.execute(args(table));

        md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit, md);
        assertTrue(md.contains("| " + table + " | 不一致 | 2 | 2 | 1 | 1 |"), md);
        assertTrue(md.contains("| MISMATCH | 2 | updated_at | CHANGED | same |\n"), md);
    }

    /**
     * 主键列不能被忽略：把它列进 --ignore-columns 按参数错误处理——返回 2，一句话说明是哪个参数、哪张表；
     * 比对开始之前就报错，不生成报告。
     */
    @Test
    void ignoringAPrimaryKeyColumnIsAParameterError() throws Exception {
        String table = "pk_ignored";
        createTable(table, "id BIGINT PRIMARY KEY, v VARCHAR(20)");

        Output output = run(() -> CliMain.execute(withOptions(new String[]{"--ignore-columns", "v,ID"}, table)));

        assertEquals(2, output.exit(), output.stderr());
        assertEquals("执行失败：--ignore-columns 不能包含主键列：表 pk_ignored 的主键列 id", output.stderr().trim());
        assertFalse(output.stdout().contains("开始比对"), output.stdout());
        assertFalse(Files.exists(outDir.resolve("report.md")), "参数错误时不生成报告");
    }

    // ---- --include-lob ----

    /**
     * 大对象列默认跳过（两端视为相同），--include-lob 打开后参与比对。
     * 两端相同时开关关着、打开都判一致；只在大对象列上制造差异时，关着判一致，打开判不一致并且明细定位到这一列。
     */
    @Test
    void lobColumnsAreSkippedUntilIncluded() throws Exception {
        String table = "lob_rows";
        createTable(table, "id BIGINT PRIMARY KEY, v VARCHAR(20), data MEDIUMBLOB, note TEXT");
        String rows = "(1, 'a', X'010203', 'text-1'), (2, 'b', X'0A0B', 'text-2'), (3, 'c', NULL, NULL)";
        exec(SOURCE, "INSERT INTO " + table + " VALUES " + rows);
        exec(TARGET, "INSERT INTO " + table + " VALUES " + rows);

        int exit = CliMain.execute(args(table));
        assertEquals(0, exit, "两端相同，开关关着：" + Files.readString(outDir.resolve("report.md")));
        exit = CliMain.execute(withOptions(new String[]{"--include-lob"}, table));
        assertEquals(0, exit, "两端相同，开关打开：" + Files.readString(outDir.resolve("report.md")));

        exec(TARGET, "UPDATE " + table + " SET data = X'FFFE', note = 'changed' WHERE id = 2");

        exit = CliMain.execute(args(table));
        assertEquals(0, exit, "只在大对象列上有差异，开关关着：" + Files.readString(outDir.resolve("report.md")));
        exit = CliMain.execute(withOptions(new String[]{"--include-lob"}, table));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit, md);
        assertTrue(md.contains("| " + table + " | 不一致 | 3 | 3 | 1 | 1 |"), md);
        // 二进制大对象按十六进制显示，文本大对象按文字显示
        assertTrue(md.contains("| MISMATCH | 2 | data | 0a0b | fffe |\n"), md);
        assertTrue(md.contains("| MISMATCH | 2 | note | text-2 | changed |\n"), md);
    }

    // ---- 表名里的下划线 ----

    /**
     * JDBC 元数据按表名取列时，表名里的 _ 是通配符：查 a_1 的列，aX1 的列也会一起返回。
     * 并进来的列在 a_1 里不存在，以前这张表被标为失败（Unknown column 'c2'）。比对 a_1 应为一致。
     */
    @Test
    void columnsOfSiblingTablesAreNotMerged() throws Exception {
        createTable("a_1", "id BIGINT PRIMARY KEY, c1 VARCHAR(20)");
        createTable("aX1", "id BIGINT PRIMARY KEY, c2 VARCHAR(20)");
        exec(SOURCE, "INSERT INTO a_1 VALUES (1, 'x'), (2, 'y')");
        exec(TARGET, "INSERT INTO a_1 VALUES (1, 'x'), (2, 'y')");
        try (Connection conn = DriverManager.getConnection(
                SOURCE.getJdbcUrl(), SOURCE.getUsername(), SOURCE.getPassword())) {
            assertEquals(List.of("id", "c1"), new MetaLoader().loadTable(conn, "a_1").orElseThrow().columns().stream()
                    .map(ColumnSpec::name).toList(), "a_1 的列里不应混进 aX1 的列");
        }

        int exit = CliMain.execute(args("a_1"));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(0, exit, md);
        assertTrue(md.contains("| a_1 | 一致 | 2 | 2 | 0 | 0 |"), md);
    }

    // ---- -t 的写法 ----

    /**
     * -t 只写表名，不支持「库.表」「模式.表」的写法：给的名字被原样当成表名去找，写成 demo.<表名> 的结果是表缺失，
     * 哪怕这个表就在当前的库里。要比对哪个库（MySQL 的库写在连接地址里）、哪个模式（达梦是登录用户的模式）里的表，
     * 由连接地址和登录用户决定。README「已知局限」里写了这一条。
     */
    @Test
    void schemaQualifiedTableNameIsLookedUpAsItself() throws Exception {
        String table = "plain_table";
        createTable(table, "id BIGINT PRIMARY KEY, v VARCHAR(20)");

        int exit = CliMain.execute(args("demo." + table));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit, md);
        assertTrue(md.contains("| demo.plain_table | 表缺失（源端与目标端都不存在） |"), md);
    }

    // ---- 未比对的列 ----

    /**
     * 没有参与比对的列在两种报告里各占一行，分四类：只在一端存在的列、默认跳过的大对象列、被 --ignore-columns 排除的列。
     * 迁移后目标端少了一列正是校验要发现的缺陷；这种列不比对，但以前在报告里也不提，表照样显示「一致」。
     * 状态与退出码不变：这里两端比对过的数据相同，仍是「一致」（被忽略的 c2 两端不同也不影响）。
     */
    @Test
    void uncomparedColumnsAreListedInBothReports() throws Exception {
        String table = "uncompared_cols";
        createTable(SOURCE, table, "id BIGINT PRIMARY KEY, v VARCHAR(20), src_only VARCHAR(20), note TEXT,"
                + " c1 VARCHAR(20), c2 VARCHAR(20)");
        createTable(TARGET, table, "id BIGINT PRIMARY KEY, v VARCHAR(20), tgt_only VARCHAR(20), note TEXT,"
                + " c1 VARCHAR(20), c2 VARCHAR(20)");
        exec(SOURCE, "INSERT INTO " + table + " (id, v, src_only, note, c1, c2) VALUES (1, 'a', 's', 'n', 'x', 'y')");
        exec(TARGET, "INSERT INTO " + table + " (id, v, tgt_only, note, c1, c2) VALUES (1, 'a', 't', 'n', 'x', 'different')");

        int exit = CliMain.execute(withOptions(new String[]{"--ignore-columns", "c2"}, table));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(0, exit, md);
        assertTrue(md.contains("| " + table + " | 一致 | 1 | 1 | 0 | 0 |"), md);
        assertTrue(md.contains("| " + table + " | src_only | tgt_only | note | c2 |\n"), md);
        String html = Files.readString(outDir.resolve("report.html"));
        assertEquals(List.of(table, "src_only", "tgt_only", "note", "c2"),
                HtmlReportParsing.rowCells(HtmlReportParsing.parse(html), "uncompared", table), html);
    }

    /** 所有的列都参与了比对时（带 --include-lob 时大对象列也算），两种报告里都没有「未比对的列」这一节。 */
    @Test
    void noUncomparedColumnsSectionWhenEveryColumnIsCompared() throws Exception {
        String table = "all_columns";
        createTable(table, "id BIGINT PRIMARY KEY, v VARCHAR(20), note TEXT");
        exec(SOURCE, "INSERT INTO " + table + " VALUES (1, 'a', 'n')");
        exec(TARGET, "INSERT INTO " + table + " VALUES (1, 'a', 'n')");

        int exit = CliMain.execute(withOptions(new String[]{"--include-lob"}, table));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(0, exit, md);
        assertFalse(md.contains("未比对的列"), md);
        String html = Files.readString(outDir.resolve("report.html"));
        assertFalse(html.contains("未比对的列"), html);
        assertFalse(html.contains("uncompared"), html);
    }

    // ---- CHAR 列 ----

    /**
     * CHAR 列比较时忽略尾部的空格。MySQL 取出 CHAR 值时去掉了尾部空格，达梦取成定长补空格的串（跨库用例在达梦组）；
     * 这里让源端的会话启用 PAD_CHAR_TO_FULL_LENGTH，源端取出的值同样带补位的空格。
     * 两端 CHAR 列的数据相同时这一列不该报差异；尾部空格之外的差别照常报；VARCHAR 的尾部空格有意义，照常报。
     */
    @Test
    void charColumnsIgnoreTrailingSpaces() throws Exception {
        String table = "char_rows";
        createTable(table, "id BIGINT PRIMARY KEY, code CHAR(10), name VARCHAR(10)");
        exec(SOURCE, "INSERT INTO " + table + " VALUES (1, 'ab', 'same'), (2, 'abc', 'same'), (3, 'ab', 'x ')");
        exec(TARGET, "INSERT INTO " + table + " VALUES (1, 'ab', 'same'), (2, 'abx', 'same'), (3, 'ab', 'x')");
        String paddedUrl = SOURCE.getJdbcUrl() + "?sessionVariables=sql_mode=%27PAD_CHAR_TO_FULL_LENGTH%27";
        // 先确认源端取出的 CHAR 值确实带着补位的空格，否则这个用例证明不了去空格
        try (Connection conn = DriverManager.getConnection(
                paddedUrl, SOURCE.getUsername(), SOURCE.getPassword());
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT code FROM " + table + " WHERE id = 1")) {
            rs.next();
            assertEquals("ab        ", rs.getString(1), "源端会话应启用 PAD_CHAR_TO_FULL_LENGTH");
        }
        String[] args = args(table);
        args[1] = paddedUrl;

        int exit = CliMain.execute(args);

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit, md);
        assertTrue(md.contains("| " + table + " | 不一致 | 3 | 3 | 1 | 2 |"), md);
        assertTrue(md.contains("| MISMATCH | 2 | code | abc | abx |\n"), md);
        assertTrue(md.contains("| MISMATCH | 3 | name | x  | x |\n"), md);
        assertEquals(2, countLines(md, "| MISMATCH | "), md);
    }

    // ---- 表名去重 ----

    /** 表列表里有重复的表名时每张表只比对一次：报告里只有一行，控制台只出现一次 [1/1]。 */
    @Test
    void duplicateTableNamesAreComparedOnce() throws Exception {
        String table = "orders_dup";
        createTable(table, "id BIGINT PRIMARY KEY, v VARCHAR(20)");

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(table, " " + table + " ")));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(0, exit[0], md);
        assertEquals(1, countLines(md, "| " + table + " |"), md);
        assertEquals(1, countLines(stdout, "[1/1] 表 " + table + " 开始比对"), stdout);
        assertFalse(stdout.contains("[2/2]"), stdout);
    }

    // ---- 控制台 ----

    /**
     * 没有比对就出结果的表（表缺失、加载表信息失败）在控制台上打结束行时回调抛了运行时异常：
     * 整次运行照常完成，其余的表照常比对并生成报告，退出码按结果算。
     */
    @Test
    void failingConsoleCallbackForUncomparedTablesDoesNotAbortTheRun() throws Exception {
        String noPk = "no_pk";
        createTable(noPk, "id BIGINT, v VARCHAR(20)");
        String present = "orders_present";
        createTable(present, "id BIGINT PRIMARY KEY, v VARCHAR(20)");
        int[] exit = new int[1];
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        PrintStream original = System.out;
        System.setOut(consoleFailingOnProgressLines(buffer));
        try {
            exit[0] = CliMain.execute(args("no_such_table", noPk, present));
        } finally {
            System.setOut(original);
        }

        // 表缺失、表失败、表一致各一张：有表缺失，退出码 1
        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit[0], md);
        assertTrue(md.contains("| no_such_table | 表缺失（源端与目标端都不存在） |"), md);
        assertTrue(md.contains("| " + noPk + " | 失败：源端表 no_pk 无主键"), md);
        assertTrue(md.contains("| " + present + " | 一致 | 0 | 0 | 0 | 0 |"), md);
        // 其余的表比对完，汇总照常打印
        String stdout = buffer.toString(StandardCharsets.UTF_8);
        assertTrue(stdout.contains("  " + present + "：一致（源 0 行 / 目标 0 行，不一致块 0）"), stdout);
    }

    /** 控制台的表级汇总：失败的表写明失败原因，汇总的最后是总计（一共多少张表、其中多少张一致）。 */
    @Test
    void consoleSummaryShowsFailureReasonAndTotal() throws Exception {
        String noPk = "no_pk";
        createTable(noPk, "id BIGINT, v VARCHAR(20)");
        String present = "orders_present";
        createTable(present, "id BIGINT PRIMARY KEY, v VARCHAR(20)");

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = CliMain.execute(args(noPk, present)));

        assertEquals(2, exit[0], stdout);
        List<String> lines = stdout.lines().toList();
        int summary = lines.indexOf("表级汇总：");
        assertTrue(lines.get(summary + 1).startsWith("  " + noPk + "：失败（源端表 no_pk 无主键"), stdout);
        assertTrue(lines.get(summary + 2).startsWith("  " + present + "：一致（"), stdout);
        assertEquals("共 2 张表，一致 1 张。", lines.get(summary + 3), stdout);
    }

    // ---- 密码遮盖 ----

    /** 连接地址里带着密码（//用户名:密码@主机，MySQL 驱动接受的写法）：Markdown 与 HTML 两种报告里都遮掉。 */
    @Test
    void passwordInConnectionUrlIsMaskedInBothReports() throws Exception {
        String table = "orders_masked";
        createTable(table, "id BIGINT PRIMARY KEY, v VARCHAR(20)");
        // 容器的账号与密码都是 rowdiff：把密码写进源库地址
        String sourceUrl = SOURCE.getJdbcUrl();
        String[] args = args(table);
        args[1] = sourceUrl.replace("jdbc:mysql://", "jdbc:mysql://rowdiff:rowdiff@");

        int exit = CliMain.execute(args);

        String masked = sourceUrl.replace("jdbc:mysql://", "jdbc:mysql://rowdiff:****@");
        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(0, exit, md);
        assertTrue(md.contains("- 源库：" + masked + " / "), md);
        assertFalse(md.contains("rowdiff:rowdiff@"), md);
        String html = Files.readString(outDir.resolve("report.html"));
        assertTrue(html.contains(masked), html);
        assertFalse(html.contains("rowdiff:rowdiff@"), html);
    }

    // ---- 连接故障：关闭失败不改写已经得出的结果，其余照旧 ----

    /**
     * 连接读取正常、关闭时抛异常：整次运行的报告与退出码和正常情况相同。
     * 元数据阶段的两个连接和每张表比对用的连接都是这样——关闭失败只记录，不改写任何结果。
     */
    @Test
    void connectionsThatFailToCloseDoNotChangeTheRun() throws Exception {
        String consistent = "close_ok";
        String different = "close_diff";
        createTable(consistent, "id BIGINT PRIMARY KEY, v VARCHAR(20)");
        createTable(different, "id BIGINT PRIMARY KEY, v VARCHAR(20)");
        exec(SOURCE, "INSERT INTO " + different + " VALUES (1, 'same'), (2, 'source')");
        exec(TARGET, "INSERT INTO " + different + " VALUES (1, 'same'), (2, 'target')");

        int exit = CliMain.execute(args(consistent, different));
        String normal = Files.readString(outDir.resolve("report.md"));

        int failingClose = ConnectionFaults.execute("close", "关闭连接失败（模拟）", args(consistent, different));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(1, exit, normal);
        assertEquals(exit, failingClose, md);
        assertEquals(reportBody(normal), reportBody(md), md);
    }

    /**
     * 连接打不开：整次运行以 2 结束，不生成报告。
     * 连接能打开但读不了元数据：读元数据出的 SQLException 也只把所在的表标为失败并写明原因，报告照常生成。
     * 连接真的断了时每张表都会这样失败——有表失败、没有表不一致或缺表，退出码仍是 2。
     */
    @Test
    void connectionProblemsBeforeComparingAreReportedPerTable() throws Exception {
        String table = "orders_connect";
        createTable(table, "id BIGINT PRIMARY KEY, v VARCHAR(20)");

        Output cannotOpen = run(() -> ConnectionFaults.executeOpeningFails("连接被拒绝（模拟）", args(table)));
        assertEquals(2, cannotOpen.exit(), cannotOpen.stderr());
        assertEquals("执行失败：连接被拒绝（模拟）", cannotOpen.stderr().trim());
        assertFalse(Files.exists(outDir.resolve("report.md")), "连不上数据库时不生成报告");

        Output cannotRead = run(() -> ConnectionFaults.execute("getMetaData", "读取元数据失败（模拟）", args(table)));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(2, cannotRead.exit(), md);
        assertEquals("", cannotRead.stderr().trim(), cannotRead.stderr());
        assertTrue(md.contains("| " + table + " | 失败：源端读取表 orders_connect 的元数据失败：读取元数据失败（模拟）；"
                + "目标端读取表 orders_connect 的元数据失败：读取元数据失败（模拟） |"), md);
    }

    /**
     * 读取某一张表的元数据出错（例如对这张表没有权限）：只有这张表记为失败并写明原因，
     * 同一批里其余的表照常比对并出报告。有表失败、没有表不一致或缺表：退出码 2。
     */
    @Test
    void metadataReadFailureIsIsolatedToThatTable() throws Exception {
        String broken = "meta_broken";
        String present = "orders_present";
        createTable(broken, "id BIGINT PRIMARY KEY, v VARCHAR(20)");
        createTable(present, "id BIGINT PRIMARY KEY, v VARCHAR(20)");

        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = ConnectionFaults.executeMetadataReadFails(broken,
                "SELECT command denied on table meta_broken（模拟）", args(broken, present)));

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(2, exit[0], md);
        String reason = "源端读取表 meta_broken 的元数据失败：SELECT command denied on table meta_broken（模拟）；"
                + "目标端读取表 meta_broken 的元数据失败：SELECT command denied on table meta_broken（模拟）";
        assertTrue(stdout.contains("[1/2] 表 " + broken + "：失败（" + reason + "）"), stdout);
        assertTrue(md.contains("| " + broken + " | 失败：" + reason + " |"), md);
        assertTrue(md.contains("| " + present + " | 一致 | 0 | 0 | 0 | 0 |"), md);
    }

    /**
     * 失败原因来自异常信息，可能带着连接地址：逐表的进度行、表级汇总、两种报告里都看不到密码。
     * 这里让比对的第一条查询抛出带地址的异常，使这张表带上这样的失败原因。
     */
    @Test
    void failureReasonWithPasswordIsMaskedOnConsoleAndInReports() throws Exception {
        String table = "orders_leak";
        createTable(table, "id BIGINT PRIMARY KEY, v VARCHAR(20)");
        int[] exit = new int[1];
        String stdout = captureStdout(() -> exit[0] = ConnectionFaults.execute("createStatement",
                "查询失败：jdbc:mysql://root:pw-s3cret@src:3306/demo?password=param-s3cret", args(table)));

        String masked = "查询失败：jdbc:mysql://root:****@src:3306/demo?password=****";
        assertEquals(2, exit[0], stdout);
        assertFalse(stdout.contains("pw-s3cret") || stdout.contains("param-s3cret"), stdout);
        assertTrue(stdout.contains("[1/1] 表 " + table + "：失败（" + masked + "）"), stdout);
        assertTrue(stdout.contains("  " + table + "：失败（" + masked + "）"), stdout);
        String md = Files.readString(outDir.resolve("report.md"));
        String html = Files.readString(outDir.resolve("report.html"));
        for (String report : List.of(md, html)) {
            assertFalse(report.contains("pw-s3cret") || report.contains("param-s3cret"), report);
        }
        assertTrue(md.contains("| " + table + " | 失败：" + masked + " |"), md);
    }

    /** 报告里与运行时刻、耗时无关的内容：两次运行除这两项外应逐行相同。 */
    private static String reportBody(String md) {
        return md.lines()
                .filter(l -> !l.startsWith("- 开始时间") && !l.startsWith("- 耗时"))
                .reduce("", (all, line) -> all + line + "\n");
    }

    /** 在基础参数之后追加额外的选项（如 --include-lob）。 */
    private String[] withOptions(String[] extraOptions, String... tables) {
        String[] args = args(tables);
        String[] all = Arrays.copyOf(args, args.length + extraOptions.length);
        System.arraycopy(extraOptions, 0, all, args.length, extraOptions.length);
        return all;
    }

    /** 在一个容器上执行一条 SQL（造数与改动）。 */
    private static void exec(MySQLContainer<?> container, String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword());
             Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    /** 跑一次 action（通常是一次完整的运行），同时捕获标准输出与错误输出（跑完恢复）。 */
    private static Output run(IntSupplier action) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream outBuffer = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuffer = new ByteArrayOutputStream();
        int[] exit = new int[1];
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBuffer, true, StandardCharsets.UTF_8));
        try {
            exit[0] = action.getAsInt();
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return new Output(exit[0], outBuffer.toString(StandardCharsets.UTF_8),
                errBuffer.toString(StandardCharsets.UTF_8));
    }

    private record Output(int exit, String stdout, String stderr) {}

    /** 写进度行（以「[」开头）时抛运行时异常的控制台，其余的行照常写出：模拟控制台写出失败。 */
    private static PrintStream consoleFailingOnProgressLines(ByteArrayOutputStream buffer) {
        return new PrintStream(buffer, true, StandardCharsets.UTF_8) {
            @Override
            public void println(String line) {
                if (line.startsWith("[")) {
                    throw new IllegalStateException("控制台写出失败（模拟）");
                }
                super.println(line);
            }
        };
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