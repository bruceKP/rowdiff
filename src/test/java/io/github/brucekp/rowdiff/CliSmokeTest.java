package io.github.brucekp.rowdiff;

import io.github.brucekp.rowdiff.cli.RowdiffCommand;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CliSmokeTest {

    @Test
    void versionExitsZeroAndPrintsVersion() {
        String stdout = captureStdout(() -> CliMain.execute("--version"));
        assertEquals("rowdiff 0.1.0", stdout.trim());
    }

    @Test
    void helpExitsZero() {
        int[] exit = new int[1];
        captureStdout(() -> exit[0] = CliMain.execute("--help"));
        assertEquals(0, exit[0]);
    }

    @Test
    void missingRequiredOptionsExitTwo() {
        assertEquals(2, CliMain.execute());
    }

    /** --parallel 与 --max-connections 的默认值：同时比对 4 张表，同时执行的查询不超过 8 个。 */
    @Test
    void parallelismDefaultsToFourTablesAndEightQueries() {
        RowdiffCommand command = new RowdiffCommand();
        new CommandLine(command).parseArgs(
                "--source-url", "jdbc:mysql://localhost/source", "--target-url", "jdbc:mysql://localhost/target",
                "-t", "orders");

        assertEquals(4, command.parallel);
        assertEquals(8, command.maxConnections);
    }

    /** 并行表数或查询上限小于 1 时报参数错误并返回 2（0 会让比对一直等不到许可），不会去连接数据库。 */
    @Test
    void nonPositiveParallelismOrQueryLimitExitsTwo() {
        String[] base = {"--source-url", "jdbc:mysql://localhost/source",
                "--target-url", "jdbc:mysql://localhost/target", "-t", "orders"};

        String parallelMessage = captureStderr(() -> CliMain.execute(with(base, "--parallel", "0")));
        assertEquals("执行失败：--parallel 必须大于 0，当前 0", parallelMessage.trim());

        String limitMessage = captureStderr(() -> CliMain.execute(with(base, "--max-connections", "-3")));
        assertEquals("执行失败：--max-connections 必须大于 0，当前 -3", limitMessage.trim());
    }

    private static String[] with(String[] base, String... extra) {
        String[] args = Arrays.copyOf(base, base.length + extra.length);
        System.arraycopy(extra, 0, args, base.length, extra.length);
        return args;
    }

    private static String captureStdout(java.util.function.IntSupplier action) {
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

    /** 捕获错误输出（恢复原 stderr）。 */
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