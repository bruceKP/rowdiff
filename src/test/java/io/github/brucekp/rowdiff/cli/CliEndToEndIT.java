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
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    }

    @Test
    void unknownTableExitsTwo() {
        assertEquals(2, CliMain.execute(args("no_such_table")));
    }

    private String[] args(String table) {
        return new String[]{
                "--source-url", SOURCE.getJdbcUrl(),
                "--source-user", SOURCE.getUsername(),
                "--source-pass", SOURCE.getPassword(),
                "--target-url", TARGET.getJdbcUrl(),
                "--target-user", TARGET.getUsername(),
                "--target-pass", TARGET.getPassword(),
                "-t", table,
                "--out", outDir.toString()
        };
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