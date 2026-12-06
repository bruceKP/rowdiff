package io.github.brucekp.rowdiff;

import io.github.brucekp.rowdiff.cli.RowdiffCommand;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.Dialects;
import io.github.brucekp.rowdiff.engine.MetaLoader;
import io.github.brucekp.rowdiff.engine.ProgressSink;
import io.github.brucekp.rowdiff.engine.Support.CompareOptions;
import io.github.brucekp.rowdiff.engine.Support.TableResult;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import io.github.brucekp.rowdiff.engine.TableComparator;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RunInfo;
import io.github.brucekp.rowdiff.model.TableSpec;
import io.github.brucekp.rowdiff.report.MarkdownReportRenderer;
import io.github.brucekp.rowdiff.report.ReportModelBuilder;
import picocli.CommandLine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 入口。退出码：0=全一致 / 1=任一表非 CONSISTENT / 2=参数解析、连接、元数据或 IO 失败。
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

    /** 执行策略出口：本任务任何装配/连接/元数据/IO 异常统一归为退出码 2。 */
    private static int run(RowdiffCommand command) {
        try {
            return runChecked(command);
        } catch (Exception e) {
            System.err.println("执行失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            return 2;
        }
    }

    private static int runChecked(RowdiffCommand command) throws Exception {
        if (command.chunkSize <= 0) {
            throw new IllegalArgumentException("--chunk-size 必须大于 0，当前 " + command.chunkSize);
        }
        List<String> tableNames = command.tables.stream().map(String::trim).toList();
        if (tableNames.stream().anyMatch(String::isEmpty)) {
            throw new IllegalArgumentException("--tables 含空表名");
        }
        long startedAt = System.currentTimeMillis();
        Path outDir = Path.of(command.outDir);
        Path reportPath = outDir.resolve("report.md");
        Dialect sourceDialect = Dialects.of(command.sourceUrl);
        Dialect targetDialect = Dialects.of(command.targetUrl);

        List<TableResult> results = new ArrayList<>();
        try (Connection source = open(command.sourceUrl, command.sourceUser, command.sourcePass, sourceDialect);
             Connection target = open(command.targetUrl, command.targetUser, command.targetPass, targetDialect)) {
            Set<String> tableSet = new LinkedHashSet<>(tableNames);
            Map<String, TableSpec> sourceSpecs = new MetaLoader().load(source, sourceDialect, tableSet);
            // 目标侧元数据同载：缺失表在此暴露（T10 转 MISSING_TABLE，本任务按执行失败返回 2）
            new MetaLoader().load(target, targetDialect, tableSet);
            TableComparator comparator = new TableComparator(command.chunkSize);
            CompareOptions opts = new CompareOptions(command.chunkSize, command.maxDetail,
                    NormalizeOptions.DEFAULT);
            // 串行逐表；T8 换 CompareEngine 做虚拟线程并行
            for (String table : tableNames) {
                results.add(comparator.compare(sourceSpecs.get(table), sourceDialect, source,
                        targetDialect, target, opts, ProgressSink.noop(), null));
            }
        }

        RunInfo runInfo = new RunInfo(startedAt, System.currentTimeMillis() - startedAt,
                command.chunkSize, command.sourceUrl, command.targetUrl, reportPath.toString());
        ReportModel model = new ReportModelBuilder().build(runInfo, results);
        Files.createDirectories(outDir);
        Files.writeString(reportPath, new MarkdownReportRenderer().render(model), StandardCharsets.UTF_8);
        printSummary(results, reportPath);
        return exitCode(results);
    }

    private static Connection open(String url, String user, String pass, Dialect dialect) throws Exception {
        Class.forName(dialect.driverClass());
        return DriverManager.getConnection(url, user, pass);
    }

    private static void printSummary(List<TableResult> results, Path reportPath) {
        System.out.println("表级汇总：");
        for (TableResult r : results) {
            System.out.println("  " + r.table() + "：" + statusLabel(r.status())
                    + "（源 " + r.sourceRows() + " 行 / 目标 " + r.targetRows()
                    + " 行，不一致块 " + r.mismatchedChunks() + "）");
        }
        System.out.println("报告已写入：" + reportPath);
    }

    private static String statusLabel(TableStatus status) {
        return switch (status) {
            case CONSISTENT -> "一致";
            case MISMATCH -> "不一致";
            case MISSING_TABLE -> "表缺失";
            case FAILED -> "失败";
        };
    }

    /** T5 口径：任一表非 CONSISTENT → 1；T10 再细分 FAILED/MISSING_TABLE。 */
    private static int exitCode(List<TableResult> results) {
        return results.stream().allMatch(r -> r.status() == TableStatus.CONSISTENT) ? 0 : 1;
    }
}