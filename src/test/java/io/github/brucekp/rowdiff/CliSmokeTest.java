package io.github.brucekp.rowdiff;

import io.github.brucekp.rowdiff.cli.RowdiffCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import picocli.CommandLine;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliSmokeTest {

    @Test
    void versionExitsZeroAndPrintsVersion() {
        String stdout = captureStdout(() -> CliMain.execute("--version"));
        assertEquals("rowdiff 0.1.0", stdout.trim());
    }

    /**
     * --version 打印的版本写在 RowdiffCommand 的注解里，发布物的版本写在 pom.xml 里，两处各自维护。
     * 只改其中一处，--version 就会与发布物对不上：这里读项目根目录的 pom.xml，断言两处一致。
     */
    @Test
    void versionPrintedMatchesPom() throws Exception {
        Path projectRoot = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (projectRoot != null && !Files.exists(projectRoot.resolve("pom.xml"))) {
            projectRoot = projectRoot.getParent();
        }
        assertNotNull(projectRoot, "从当前目录向上找不到 pom.xml");
        Document pom = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(projectRoot.resolve("pom.xml").toFile());
        // 直接挂在 project 下的 version 是项目自身的版本；父项目的版本在 project/parent 下，是另一个元素
        String projectVersion = null;
        NodeList versions = pom.getElementsByTagName("version");
        for (int i = 0; i < versions.getLength(); i++) {
            Node version = versions.item(i);
            if (version.getParentNode() == pom.getDocumentElement()) {
                projectVersion = version.getTextContent().trim();
            }
        }
        assertNotNull(projectVersion, "pom.xml 里没有项目自身的 <version>");

        String printed = captureStdout(() -> CliMain.execute("--version")).trim();

        assertEquals("rowdiff " + projectVersion, printed);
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

    /** --max-detail 小于 1 时报参数错误并返回 2，不会去连接数据库。 */
    @Test
    void nonPositiveMaxDetailExitsTwo() {
        String message = captureStderr(() -> CliMain.execute(with(UNREACHABLE, "--max-detail", "0")));

        assertEquals("执行失败：--max-detail 必须大于 0，当前 0", lastLine(message));
    }

    /** 输出目录建不出来（上级路径是一个文件）：立即返回 2 并说明是 --out 的问题，没有先去连数据库。 */
    @Test
    void unusableOutputDirectoryExitsTwoBeforeConnecting(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("not-a-directory"), "x");

        String message = captureStderr(
                () -> CliMain.execute(with(UNREACHABLE, "--out", file.resolve("reports").toString())));

        assertTrue(lastLine(message).startsWith("执行失败：--out 无法创建输出目录 "), message);
    }

    /** 控制台的错误提示里也可能原样带着连接地址（如不支持的地址写法）：密码同样遮掉。 */
    @Test
    void passwordInConnectionUrlIsMaskedInConsoleError(@TempDir Path dir) {
        String[] args = {"--source-url", "mysql://root:s3cret-pw@src:3306/demo?password=param-pw",
                "--target-url", "jdbc:mysql://localhost/target", "-t", "orders", "--out", dir.toString()};

        String message = captureStderr(() -> CliMain.execute(args));

        assertEquals("执行失败：不支持的数据库 JDBC URL: mysql://root:****@src:3306/demo?password=****",
                lastLine(message));
    }

    /** 错误输出的最后一行（前面可能夹着测试环境自己打到 stderr 的告警）。 */
    private static String lastLine(String stderr) {
        return stderr.lines().reduce("", (previous, line) -> line);
    }

    /** 必填项齐全的基础参数：用来构造「多出来一个位置参数」这类解析错误。 */
    private static final String[] COMPLETE = {"--source-url", "jdbc:mysql://localhost/source",
            "--target-url", "jdbc:mysql://localhost/target", "-t", "orders"};

    /**
     * Picocli 的解析错误会把出错的参数原文写进提示——多出来的位置参数恰好是带密码的连接地址时，
     * 打印前遮掉密码；退出码仍是 2，用法说明照默认行为附上。
     */
    @Test
    void passwordInUnmatchedArgumentIsMaskedInParseError() {
        int[] exit = new int[1];
        String stderr = plain(captureStderr(() -> exit[0] = CliMain.execute(with(COMPLETE,
                "jdbc:mysql://root:s3cret-pw@src:3306/demo?password=param-pw"))));

        assertEquals(2, exit[0]);
        assertFalse(stderr.contains("s3cret-pw"), stderr);
        assertFalse(stderr.contains("param-pw"), stderr);
        assertTrue(stderr.contains("Unmatched argument at index 6: 'jdbc:mysql://root:****@src:3306/demo?password=****"),
                stderr);
        assertTrue(stderr.contains("Usage: rowdiff"), stderr);
    }

    /** 解析错误的其余输出沿用 Picocli 的默认行为：认不出的选项给出建议，这时不附用法说明。 */
    @Test
    void parseErrorKeepsPicocliSuggestions() {
        int[] exit = new int[1];
        String stderr = plain(captureStderr(() -> exit[0] = CliMain.execute(with(COMPLETE, "--include-lb"))));

        assertEquals(2, exit[0]);
        assertTrue(stderr.contains("Unknown option: '--include-lb'"), stderr);
        assertTrue(stderr.contains("Possible solutions: --include-lob"), stderr);
        assertFalse(stderr.contains("Usage: rowdiff"), stderr);
    }

    /** 去掉终端颜色转义序列：Picocli 在有的环境下会给提示和用法说明加颜色，断言只看文字。 */
    private static String plain(String text) {
        return text.replaceAll("\u001b\\[[0-9;]*m", "");
    }

    /** 数据库连不上的基础参数：参数校验的用例用它们证明报错发生在连接数据库之前。 */
    private static final String[] UNREACHABLE = {"--source-url", "jdbc:mysql://localhost:1/none",
            "--target-url", "jdbc:mysql://localhost:1/none", "-t", "orders"};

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