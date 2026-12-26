package io.github.brucekp.rowdiff.cli;

import io.github.brucekp.rowdiff.CliMain;
import io.github.brucekp.rowdiff.demo.DemoDataGenerator;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.Dialects;
import io.github.brucekp.rowdiff.engine.CompareEngine;
import io.github.brucekp.rowdiff.engine.MetaLoader;
import io.github.brucekp.rowdiff.engine.ProgressSink;
import io.github.brucekp.rowdiff.engine.Support.CompareOptions;
import io.github.brucekp.rowdiff.engine.Support.ConnectionFactory;
import io.github.brucekp.rowdiff.engine.Support.TablePair;
import io.github.brucekp.rowdiff.engine.Support.TableResult;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 多表并行 + 连接限流的端到端：双 MySQL 容器，3 张表各 2 万行（每表 4 个分块）。
 * 并发正确性只断言结果（各表状态与明细正确、并行结果与串行结果相同）和任何时刻都成立的上界，不做时序断言。
 */
@Testcontainers
class CliParallelIT {

    static final long ROWS = 20_000;
    static final String[] TABLES = {"orders", "orders2", "orders3"};

    /** rewriteBatchedStatements：3 张表各 2 万行、每个用例重新造数，不开则逐行提交过慢。 */
    @Container
    static final MySQLContainer<?> SOURCE = new MySQLContainer<>("mysql:8.0")
            .withUsername("rowdiff")
            .withPassword("rowdiff")
            .withDatabaseName("demo")
            .withUrlParam("rewriteBatchedStatements", "true");

    @Container
    static final MySQLContainer<?> TARGET = new MySQLContainer<>("mysql:8.0")
            .withUsername("rowdiff")
            .withPassword("rowdiff")
            .withDatabaseName("demo")
            .withUrlParam("rewriteBatchedStatements", "true");

    @TempDir
    Path outDir;

    /** 每个用例开头把 3 张表在两端重造成零差异，用例内注入的差异不会带到下一个用例。 */
    @BeforeEach
    void seedIdenticalTables() throws Exception {
        for (String table : TABLES) {
            seed(SOURCE, table);
            seed(TARGET, table);
        }
    }

    /** 3 张表并行（每表独立连接）、同时查询数限制为 2：全部正确完成，结果一致。 */
    @Test
    void threeTablesCompareInParallelUnderConnectionLimit() throws Exception {
        int exit = execute(outDir, "--parallel", "3", "--max-connections", "2");

        String md = report(outDir);
        assertEquals(0, exit, md);
        for (String table : TABLES) {
            assertTrue(md.contains("| " + table + " | 一致 | " + ROWS + " | " + ROWS + " | 0 | 0 |"), md);
        }
    }

    /** 只在 orders2 的目标端改一行：该表不一致且明细定位到这一行这一列，另外两张表仍然一致。 */
    @Test
    void diffInOneTableIsReportedWhileOthersStayConsistent() throws Exception {
        long id = 12_345;
        assertEquals(1, update(TARGET, "UPDATE orders2 SET status = 'PARALLEL-DIFF' WHERE id = " + id));

        int exit = execute(outDir, "--parallel", "3", "--max-connections", "2");

        String md = report(outDir);
        assertEquals(1, exit, md);
        assertTrue(md.contains("| orders | 一致 | " + ROWS + " | " + ROWS + " | 0 | 0 |"), md);
        assertTrue(md.contains("| orders3 | 一致 | " + ROWS + " | " + ROWS + " | 0 | 0 |"), md);
        assertTrue(md.contains("| orders2 | 不一致 | " + ROWS + " | " + ROWS + " | 1 | 1 |"), md);
        assertTrue(md.contains("| MISMATCH | " + id + " | status | ACTIVE | PARALLEL-DIFF |\n")
                        || md.contains("| MISMATCH | " + id + " | status | INACTIVE | PARALLEL-DIFF |\n"), md);
    }

    /** 并行（3 表、限流 2）与串行（并行度 1）的除耗时以外的报告内容逐行相同。 */
    @Test
    void parallelReportMatchesSerialReport() throws Exception {
        long id = 7_777;
        assertEquals(1, update(TARGET, "UPDATE orders2 SET customer = 'serial-vs-parallel' WHERE id = " + id));
        assertEquals(1, update(TARGET, "DELETE FROM orders3 WHERE id = " + (ROWS - 1)));

        execute(outDir.resolve("serial"), "--parallel", "1");
        execute(outDir.resolve("parallel"), "--parallel", "3", "--max-connections", "2");

        assertEquals(reportBody(outDir.resolve("serial")), reportBody(outDir.resolve("parallel")));
    }

    /** 控制台进度：每张表有开始行和结束行；多线程同时输出时每一行都是完整的一行。 */
    @Test
    void consolePrintsWholeProgressLinesForEveryTable() {
        String stdout = captureStdout(() -> execute(outDir, "--parallel", "3", "--max-connections", "2"));

        for (String table : TABLES) {
            assertTrue(stdout.lines().anyMatch(l -> l.matches("\\[\\d/3\\] 表 " + table + " 开始比对")), stdout);
            assertTrue(stdout.lines().anyMatch(l -> l.matches(
                    "\\[\\d/3\\] 表 " + table + "：一致（源 " + ROWS + " 行 / 目标 " + ROWS + " 行，不一致块 0）")), stdout);
        }
        // 串行错乱的表现是一行里混进另一行的片段：含表名的进度行只允许是「[i/3] 表 X」开头的一整行
        List<String> progressLines = stdout.lines().filter(l -> l.contains("表 orders")).toList();
        assertEquals(6, progressLines.size(), stdout);
        progressLines.forEach(l -> assertTrue(l.matches("\\[\\d/3\\] 表 orders[23]?( 开始比对|：.*)"), "进度行不完整：" + l));
    }

    /**
     * 引擎级的并发上界。只断言任何时刻都成立的不变量，不依赖时序：
     * 同时执行的查询数不超过 max-connections，同时打开的连接数不超过 parallel；并行结果与串行结果相同。
     * 两组参数各让一个上界起作用：3 张表同时比而查询限 2（第三张表的查询要等许可）；
     * 并行度 2 而查询不限（第三张表要等前面的表结束才开始）。
     */
    @Test
    void engineKeepsQueriesWithinLimitAndConnectionsWithinParallelism() throws Exception {
        List<TablePair> tables = new ArrayList<>();
        try (Connection source = connect(SOURCE); Connection target = connect(TARGET)) {
            MetaLoader loader = new MetaLoader();
            for (String table : TABLES) {
                tables.add(TablePair.align(table, loader.loadTable(source, table).orElseThrow(),
                        loader.loadTable(target, table).orElseThrow()));
            }
        }
        Dialect mysql = Dialects.of(SOURCE.getJdbcUrl());
        CountingFactory limitedSource = new CountingFactory(SOURCE);
        CountingFactory limitedTarget = new CountingFactory(TARGET);
        CountingFactory boundedSource = new CountingFactory(SOURCE);
        CountingFactory boundedTarget = new CountingFactory(TARGET);

        List<TableResult> limited = new CompareEngine(5000, 3, 2)
                .run(tables, mysql, mysql, limitedSource, limitedTarget, CompareOptions.DEFAULT, ProgressSink.noop());
        List<TableResult> bounded = new CompareEngine(5000, 2, 8)
                .run(tables, mysql, mysql, boundedSource, boundedTarget, CompareOptions.DEFAULT, ProgressSink.noop());
        List<TableResult> serial = new CompareEngine(5000, 1, 8)
                .run(tables, mysql, mysql, () -> connect(SOURCE), () -> connect(TARGET),
                        CompareOptions.DEFAULT, ProgressSink.noop());

        assertTrue(limitedSource.maxInFlight.get() <= 2, "同时在执行的源端查询数：" + limitedSource.maxInFlight);
        assertTrue(limitedTarget.maxInFlight.get() <= 2, "同时在执行的目标端查询数：" + limitedTarget.maxInFlight);
        assertTrue(boundedSource.maxOpen.get() <= 2, "同时打开的源端连接数：" + boundedSource.maxOpen);
        assertTrue(boundedTarget.maxOpen.get() <= 2, "同时打开的目标端连接数：" + boundedTarget.maxOpen);
        limited.forEach(r -> assertEquals(TableStatus.CONSISTENT, r.status(), r.summary()));
        assertEquals(withoutElapsed(serial), withoutElapsed(limited));
        assertEquals(withoutElapsed(serial), withoutElapsed(bounded));
        // 实际观察到的峰值（不作断言）：说明两个上界都不是空设的
        System.out.println("3 表并行、查询限 2：同时执行的查询数峰值 源端 " + limitedSource.maxInFlight + "，目标端 "
                + limitedTarget.maxInFlight + "，同时打开的连接数峰值 源端 " + limitedSource.maxOpen
                + "，目标端 " + limitedTarget.maxOpen);
        System.out.println("并行度 2、查询不限：同时执行的查询数峰值 源端 " + boundedSource.maxInFlight + "，目标端 "
                + boundedTarget.maxInFlight + "，同时打开的连接数峰值 源端 " + boundedSource.maxOpen
                + "，目标端 " + boundedTarget.maxOpen);
    }

    /** 以给定输出目录跑一次 CLI；extraOptions 追加在基础参数之后（如 --parallel、--max-connections）。 */
    private int execute(Path out, String... extraOptions) {
        List<String> args = new ArrayList<>(List.of(
                "--source-url", SOURCE.getJdbcUrl(),
                "--source-user", SOURCE.getUsername(),
                "--source-pass", SOURCE.getPassword(),
                "--target-url", TARGET.getJdbcUrl(),
                "--target-user", TARGET.getUsername(),
                "--target-pass", TARGET.getPassword(),
                "-t", String.join(",", TABLES),
                "--out", out.toString()));
        args.addAll(Arrays.asList(extraOptions));
        return CliMain.execute(args.toArray(String[]::new));
    }

    private static Connection connect(MySQLContainer<?> container) throws Exception {
        return DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(), container.getPassword());
    }

    private static String report(Path dir) throws Exception {
        return Files.readString(dir.resolve("report.md"));
    }

    /** 报告里与运行时刻、耗时、输出路径无关的内容（表级汇总 + 差异明细）。 */
    private static String reportBody(Path dir) throws Exception {
        return Files.readString(dir.resolve("report.md"))
                .lines()
                .filter(l -> !l.startsWith("- 开始时间") && !l.startsWith("- 耗时") && !l.startsWith("- 报告文件"))
                .reduce("", (a, l) -> a + l + "\n");
    }

    /** 比对结果去掉耗时后的内容（耗时每次都不同，其余必须相同）。 */
    private static List<String> withoutElapsed(List<TableResult> results) {
        return results.stream()
                .map(r -> r.table() + "|" + r.status() + "|" + r.sourceRows() + "|" + r.targetRows() + "|"
                        + r.mismatchedChunks() + "|" + r.details() + "|" + r.detailsTruncated() + "|"
                        + r.error() + "|" + r.totalDiffRows())
                .toList();
    }

    private static int update(MySQLContainer<?> container, String sql) throws Exception {
        try (Connection conn = connect(container); Statement st = conn.createStatement()) {
            return st.executeUpdate(sql);
        }
    }

    private static void seed(MySQLContainer<?> container, String table) throws Exception {
        try (Connection conn = connect(container)) {
            DemoDataGenerator.seed(conn, table, ROWS, 0.0);
        }
    }

    /** 捕获控制台输出，供断言进度行之用（恢复原 stdout）。 */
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

    /**
     * 带计数的连接工厂：返回真实连接的代理，统计同时打开的连接数，
     * 以及同时在执行的查询数（executeQuery 进入时加一，结果集关闭时减一）。
     */
    static final class CountingFactory implements ConnectionFactory {

        final AtomicInteger open = new AtomicInteger();
        final AtomicInteger maxOpen = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();

        private final MySQLContainer<?> container;

        CountingFactory(MySQLContainer<?> container) {
            this.container = container;
        }

        @Override
        public Connection open() throws Exception {
            maxOpen.accumulateAndGet(open.incrementAndGet(), Math::max);
            return proxy(connect(container), Connection.class, open::decrementAndGet);
        }

        /** onClose 在代理对象关闭后执行；为空表示关闭时不需要做什么。 */
        private <T> T proxy(T target, Class<T> type, Runnable onClose) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, method, args) -> {
                try {
                    String name = method.getName();
                    if (name.equals("executeQuery")) {
                        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                        try {
                            // 让每条查询多停留几毫秒，不同表的查询更容易撞在一起。断言的上界对正确实现任何时刻都成立，不依赖这个停留
                            Thread.sleep(5);
                            return proxy((ResultSet) method.invoke(target, args), ResultSet.class, inFlight::decrementAndGet);
                        } catch (InvocationTargetException e) {
                            inFlight.decrementAndGet();
                            throw e.getCause();
                        }
                    }
                    if (name.equals("close") && onClose != null) {
                        try {
                            return method.invoke(target, args);
                        } finally {
                            onClose.run();
                        }
                    }
                    Object result = method.invoke(target, args);
                    if (result instanceof PreparedStatement ps) {
                        return proxy(ps, PreparedStatement.class, null);
                    }
                    if (result instanceof Statement st) {
                        return proxy(st, Statement.class, null);
                    }
                    return result;
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            }));
        }
    }
}
