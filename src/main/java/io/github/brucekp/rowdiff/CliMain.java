package io.github.brucekp.rowdiff;

import io.github.brucekp.rowdiff.cli.RowdiffCommand;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.Dialects;
import io.github.brucekp.rowdiff.engine.CompareEngine;
import io.github.brucekp.rowdiff.engine.ConsoleProgressSink;
import io.github.brucekp.rowdiff.engine.MetaLoader;
import io.github.brucekp.rowdiff.engine.Support.CompareOptions;
import io.github.brucekp.rowdiff.engine.Support.ConnectionFactory;
import io.github.brucekp.rowdiff.engine.Support.DriverManagerConnectionFactory;
import io.github.brucekp.rowdiff.engine.Support.TablePair;
import io.github.brucekp.rowdiff.engine.Support.TableResult;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RunInfo;
import io.github.brucekp.rowdiff.model.TableSpec;
import io.github.brucekp.rowdiff.report.HtmlReportRenderer;
import io.github.brucekp.rowdiff.report.MarkdownReportRenderer;
import io.github.brucekp.rowdiff.report.ReportModelBuilder;
import picocli.CommandLine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * 入口。退出码：0=全一致 / 1=任一表非 CONSISTENT / 2=参数解析、连接或 IO 失败。
 * 单张表的问题只影响这一张表，其余的表照常比对并生成报告：缺表记为 MISSING_TABLE；
 * 没有主键、主键由多列组成、表名匹配到多张表、两端主键列不同，都记为 FAILED 并写明原因。
 * （T10 将把 FAILED/MISSING_TABLE 的口径收敛为终版。）
 */
public final class CliMain {

    public static void main(String[] args) {
        System.exit(execute(args));
    }

    /** 解析参数并执行；--help/--version 由 Picocli 处理并返回 0。 */
    public static int execute(String... args) {
        RowdiffCommand command = new RowdiffCommand();
        CommandLine commandLine = new CommandLine(command);
        // 自定义执行策略后需自行处理 help/version（默认 RunLast 的策略里才做这件事）
        commandLine.setExecutionStrategy(parseResult -> {
            if (parseResult.isUsageHelpRequested()) {
                commandLine.usage(commandLine.getOut());
                return 0;
            }
            if (parseResult.isVersionHelpRequested()) {
                commandLine.printVersionHelp(System.out);
                return 0;
            }
            return run(command);
        });
        return commandLine.execute(args);
    }

    /** 执行策略出口：装配、连接或 IO 异常统一归为退出码 2（单张表的元数据问题已在逐表处理时记为该表失败）。 */
    private static int run(RowdiffCommand command) {
        try {
            return runChecked(command);
        } catch (Exception e) {
            System.err.println("执行失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            return 2;
        }
    }

    private static int runChecked(RowdiffCommand command) throws Exception {
        requirePositive(command.chunkSize, "--chunk-size");
        requirePositive(command.parallel, "--parallel");
        requirePositive(command.maxConnections, "--max-connections");
        List<String> tableNames = command.tables.stream().map(String::trim).toList();
        if (tableNames.stream().anyMatch(String::isEmpty)) {
            throw new IllegalArgumentException("--tables 含空表名");
        }
        long startedAt = System.currentTimeMillis();
        Path outDir = Path.of(command.outDir);
        Path reportPath = outDir.resolve("report.md");
        Dialect sourceDialect = Dialects.of(command.sourceUrl);
        Dialect targetDialect = Dialects.of(command.targetUrl);
        ConnectionFactory sourceFactory = new DriverManagerConnectionFactory(
                command.sourceUrl, command.sourceUser, command.sourcePass, sourceDialect.driverClass());
        ConnectionFactory targetFactory = new DriverManagerConnectionFactory(
                command.targetUrl, command.targetUser, command.targetPass, targetDialect.driverClass());
        ConsoleProgressSink sink = new ConsoleProgressSink(tableNames);

        // 结果按请求顺序排列；能比对的表交给引擎，结果再按位置放回
        List<TableResult> results = new ArrayList<>(Collections.nCopies(tableNames.size(), null));
        List<TablePair> comparable = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        // 元数据阶段：两端各开一个连接串行加载，各自取自己库里的表名和列名。
        // 加载时遇到的问题只影响所在的那张表，其余的表照常比对
        try (Connection source = sourceFactory.open(); Connection target = targetFactory.open()) {
            MetaLoader loader = new MetaLoader();
            for (int i = 0; i < tableNames.size(); i++) {
                String table = tableNames.get(i);
                SideLoad sourceSide = loadSide(loader, source, "源端", table);
                SideLoad targetSide = loadSide(loader, target, "目标端", table);
                // 先确认表在两端是否存在，再检查主键：一端缺表而另一端的同名表没有主键时，报的是缺表
                if (sourceSide.missing() || targetSide.missing()) {
                    results.set(i, withoutComparing(table, TableStatus.MISSING_TABLE,
                            missingSide(sourceSide.missing(), targetSide.missing()), sink));
                    continue;
                }
                List<String> errors = new ArrayList<>();
                if (sourceSide.error() != null) {
                    errors.add(sourceSide.error());
                }
                if (targetSide.error() != null) {
                    errors.add(targetSide.error());
                }
                if (!errors.isEmpty()) {
                    // 没有主键、主键由多列组成、表名匹配到多张表：原因里写明是哪一端的表
                    results.set(i, withoutComparing(table, TableStatus.FAILED, String.join("；", errors), sink));
                    continue;
                }
                try {
                    comparable.add(TablePair.align(table, sourceSide.spec().orElseThrow(),
                            targetSide.spec().orElseThrow()));
                    positions.add(i);
                } catch (IllegalStateException e) {
                    // 两端的主键列不同：这张表比对不了，原因里写明两端的主键列名
                    results.set(i, withoutComparing(table, TableStatus.FAILED, e.getMessage(), sink));
                }
            }
        }
        CompareOptions opts = new CompareOptions(command.maxDetail, NormalizeOptions.DEFAULT);
        List<TableResult> compared = new CompareEngine(command.chunkSize, command.parallel, command.maxConnections)
                .run(comparable, sourceDialect, targetDialect, sourceFactory, targetFactory, opts, sink);
        for (int k = 0; k < compared.size(); k++) {
            results.set(positions.get(k), compared.get(k));
        }

        RunInfo runInfo = new RunInfo(startedAt, System.currentTimeMillis() - startedAt,
                command.chunkSize, command.sourceUrl, command.targetUrl, reportPath.toString());
        ReportModel model = new ReportModelBuilder().build(runInfo, results);
        Files.createDirectories(outDir);
        Files.writeString(reportPath, new MarkdownReportRenderer().render(model), StandardCharsets.UTF_8);
        // 自包含的 HTML 报告与 Markdown 报告写在同一目录，同一次运行一起生成
        Path htmlReportPath = outDir.resolve("report.html");
        Files.writeString(htmlReportPath, new HtmlReportRenderer().render(model), StandardCharsets.UTF_8);
        printSummary(results, reportPath, htmlReportPath);
        return exitCode(results);
    }

    private static void requirePositive(int value, String option) {
        if (value <= 0) {
            throw new IllegalArgumentException(option + " 必须大于 0，当前 " + value);
        }
    }

    /** 缺表的是哪一端；两端都缺时都写上。 */
    private static String missingSide(boolean sourceMissing, boolean targetMissing) {
        if (sourceMissing && targetMissing) {
            return "源端与目标端都不存在";
        }
        return sourceMissing ? "源端不存在" : "目标端不存在";
    }

    /**
     * 一端的元数据加载结果。表不存在时 spec 与 error 都为空；加载时遇到问题（没有主键、表名匹配到多张表）时
     * spec 为空，error 写明是哪一端的表出了什么问题；加载成功时 spec 是这一端的表规格。
     */
    private record SideLoad(Optional<TableSpec> spec, String error) {
        boolean missing() {
            return spec.isEmpty() && error == null;
        }
    }

    /**
     * 加载一端的表规格。元数据问题不往上抛，记在结果里，由调用方把这一张表标为失败；
     * 数据库连接本身出错（SQLException）仍然往上抛。
     */
    private static SideLoad loadSide(MetaLoader loader, Connection conn, String side, String table)
            throws SQLException {
        try {
            return new SideLoad(loader.loadTable(conn, table), null);
        } catch (IllegalStateException e) {
            return new SideLoad(Optional.empty(), side + e.getMessage());
        }
    }

    /** 这张表没有比对就出了结果（缺表或失败）：记下结果，并在控制台上打出它的结束行。 */
    private static TableResult withoutComparing(String table, TableStatus status, String error,
                                                ConsoleProgressSink sink) {
        TableResult result = TableResult.notCompared(table, status, error);
        sink.finished(table, result);
        return result;
    }

    private static void printSummary(List<TableResult> results, Path reportPath, Path htmlReportPath) {
        System.out.println("表级汇总：");
        for (TableResult result : results) {
            System.out.println("  " + result.table() + "：" + result.summary());
        }
        System.out.println("报告已写入：" + reportPath);
        System.out.println("HTML 报告已写入：" + htmlReportPath);
    }

    /** T5 口径：任一表非 CONSISTENT → 1；T10 再细分 FAILED/MISSING_TABLE。 */
    private static int exitCode(List<TableResult> results) {
        return results.stream().allMatch(r -> r.status() == TableStatus.CONSISTENT) ? 0 : 1;
    }
}
