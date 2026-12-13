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
import io.github.brucekp.rowdiff.report.MarkdownReportRenderer;
import io.github.brucekp.rowdiff.report.ReportModelBuilder;
import picocli.CommandLine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * 入口。退出码：0=全一致 / 1=任一表非 CONSISTENT（不一致、缺表、比对失败）/ 2=参数解析、连接、元数据或 IO 失败。
 * 缺表按表记为 MISSING_TABLE，其余表照常比对；表存在但没有（单列）主键仍属于元数据失败，返回 2。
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
        // 元数据阶段：两端各开一个连接串行加载，各自取自己库里的表名和列名。缺表、主键列对不上的表在这里就出结果
        try (Connection source = sourceFactory.open(); Connection target = targetFactory.open()) {
            MetaLoader loader = new MetaLoader();
            for (int i = 0; i < tableNames.size(); i++) {
                String table = tableNames.get(i);
                Optional<TableSpec> sourceSpec = loader.loadTable(source, table);
                Optional<TableSpec> targetSpec = loader.loadTable(target, table);
                if (sourceSpec.isEmpty() || targetSpec.isEmpty()) {
                    TableResult missing = TableResult.notCompared(table, TableStatus.MISSING_TABLE,
                            missingSide(sourceSpec.isEmpty(), targetSpec.isEmpty()));
                    results.set(i, missing);
                    sink.finished(table, missing);
                    continue;
                }
                try {
                    comparable.add(TablePair.align(table, sourceSpec.get(), targetSpec.get()));
                    positions.add(i);
                } catch (IllegalStateException e) {
                    // 主键列在某一端按名称找不到：这张表比对不了，原因里写明是哪一端缺
                    TableResult failed = TableResult.notCompared(table, TableStatus.FAILED, e.getMessage());
                    results.set(i, failed);
                    sink.finished(table, failed);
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
        printSummary(results, reportPath);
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

    private static void printSummary(List<TableResult> results, Path reportPath) {
        System.out.println("表级汇总：");
        for (TableResult result : results) {
            System.out.println("  " + result.table() + "：" + result.summary());
        }
        System.out.println("报告已写入：" + reportPath);
    }

    /** T5 口径：任一表非 CONSISTENT → 1；T10 再细分 FAILED/MISSING_TABLE。 */
    private static int exitCode(List<TableResult> results) {
        return results.stream().allMatch(r -> r.status() == TableStatus.CONSISTENT) ? 0 : 1;
    }
}
