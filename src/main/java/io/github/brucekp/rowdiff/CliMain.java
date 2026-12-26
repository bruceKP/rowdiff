package io.github.brucekp.rowdiff;

import io.github.brucekp.rowdiff.cli.RowdiffCommand;
import io.github.brucekp.rowdiff.core.PasswordMasker;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.Dialects;
import io.github.brucekp.rowdiff.engine.CompareEngine;
import io.github.brucekp.rowdiff.engine.ConsoleProgressSink;
import io.github.brucekp.rowdiff.engine.MetaLoader;
import io.github.brucekp.rowdiff.engine.ProgressSink;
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
import io.github.brucekp.rowdiff.model.UncomparedColumns;
import io.github.brucekp.rowdiff.report.HtmlReportRenderer;
import io.github.brucekp.rowdiff.report.MarkdownReportRenderer;
import io.github.brucekp.rowdiff.report.ReportModelBuilder;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * 入口。退出码：0=全部一致 / 1=有表不一致或表缺失（包括同时还有比对失败的表）/ 2=只有表失败，或参数、连接、IO 出错
 * （按表结果的退出码在 {@link #exitCode}；装配、连接数据库、读写文件出错的 2 由 {@link #run} 直接给出，
 * 内存溢出、类加载失败这类 Error 的 2 由 {@link #execute(UnaryOperator, String...)} 给出——1 只留给「有差异」）。
 * 单张表的问题只影响这一张表，其余的表照常比对并生成报告：缺表记为 MISSING_TABLE；
 * 没有主键、主键由多列组成、表名匹配到多张表、两端主键列不同、读取这张表的元数据出错，都记为 FAILED 并写明原因。
 */
public final class CliMain {

    public static void main(String[] args) {
        System.exit(execute(args));
    }

    /** 解析参数并执行；--help/--version 由 Picocli 处理并返回 0。 */
    public static int execute(String... args) {
        return execute(factory -> factory, args);
    }

    /**
     * 同上，但两端打开连接之前，连接工厂先交给 decorator 包一层。
     * 正式入口不装饰；测试用它给真实连接加上故障（如关闭时抛异常），跑一次完整的运行。
     */
    static int execute(UnaryOperator<ConnectionFactory> decorator, String... args) {
        try {
            return parseAndRun(decorator, args);
        } catch (Error e) {
            // 内存溢出、类加载失败这类错误同样以退出码 2 结束：1 留给「有差异」，CI 会把它当成不一致。
            // 说明可能原样带着连接地址，密码同样遮掉；堆栈跟在说明后面打到 stderr，排查用
            System.err.println("执行失败：" + PasswordMasker.mask(e.getMessage() == null ? e.toString() : e.getMessage()));
            e.printStackTrace();
            return 2;
        }
    }

    /**
     * 解析参数并运行。参数错误由 Picocli 的处理器转成退出码 2，运行中的 Exception 由 {@link #run} 转成退出码 2 和一行说明；
     * Error 原样往上抛，由 execute 转成退出码 2 和一行说明。
     */
    private static int parseAndRun(UnaryOperator<ConnectionFactory> decorator, String... args) {
        RowdiffCommand command = new RowdiffCommand();
        CommandLine commandLine = new CommandLine(command);
        // Picocli 的解析错误会把出错的参数原文写进提示（如多出来的位置参数恰好是带密码的连接地址）：
        // 打印前遮掉密码，其余与默认处理相同——提示保持英文，能给出建议就给建议、否则附用法说明，退出码 2
        commandLine.setParameterExceptionHandler((ex, argv) -> {
            CommandLine failing = ex.getCommandLine();
            failing.getErr().println(failing.getColorScheme().errorText(PasswordMasker.mask(ex.getMessage())));
            if (!CommandLine.UnmatchedArgumentException.printSuggestions(ex, failing.getErr())) {
                failing.usage(failing.getErr(), failing.getColorScheme());
            }
            return failing.getCommandSpec().exitCodeOnInvalidInput();
        });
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
            return run(command, decorator);
        });
        return commandLine.execute(args);
    }

    /**
     * 执行策略出口：参数、装配、连接或 IO 出错统一归为退出码 2
     * （单张表的元数据问题已在逐表处理时记为该表失败）。错误提示可能原样带着连接地址，密码遮掉再输出。
     */
    private static int run(RowdiffCommand command, UnaryOperator<ConnectionFactory> decorator) {
        try {
            return runChecked(command, decorator);
        } catch (Exception e) {
            System.err.println("执行失败：" + PasswordMasker.mask(e.getMessage() == null ? e.toString() : e.getMessage()));
            return 2;
        }
    }

    private static int runChecked(RowdiffCommand command, UnaryOperator<ConnectionFactory> decorator)
            throws Exception {
        requirePositive(command.chunkSize, "--chunk-size");
        requirePositive(command.parallel, "--parallel");
        requirePositive(command.maxConnections, "--max-connections");
        requirePositive(command.maxDetail, "--max-detail");
        // 表名去空白、去重：重复的表名每张只比对一次，结果与进度按请求顺序里的第一次出现排列
        List<String> tableNames = new ArrayList<>(new LinkedHashSet<>(
                command.tables.stream().map(String::trim).toList()));
        if (tableNames.stream().anyMatch(String::isEmpty)) {
            throw new IllegalArgumentException("--tables 含空表名");
        }
        // 输出目录在比对开始之前建好：建不出来立即按参数错误返回，不等比对跑完才报错
        Path outDir = createOutputDirectory(command.outDir);
        Path reportPath = outDir.resolve("report.md");
        long startedAt = System.currentTimeMillis();
        Dialect sourceDialect = Dialects.of(command.sourceUrl);
        Dialect targetDialect = Dialects.of(command.targetUrl);
        ConnectionFactory sourceFactory = decorator.apply(new DriverManagerConnectionFactory(
                command.sourceUrl, command.sourceUser, command.sourcePass, sourceDialect));
        ConnectionFactory targetFactory = decorator.apply(new DriverManagerConnectionFactory(
                command.targetUrl, command.targetUser, command.targetPass, targetDialect));
        ProgressSink sink = new ConsoleProgressSink(tableNames);
        NormalizeOptions normalize = new NormalizeOptions(NormalizeOptions.DEFAULT.precision(),
                ignoredColumns(command.ignoreColumns), command.includeLob);

        // 结果按请求顺序排列；能比对的表交给引擎，结果再按位置放回
        List<TableResult> results = new ArrayList<>(Collections.nCopies(tableNames.size(), null));
        List<TablePair> comparable = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        // 每张表没有参与比对的列（只在一端有的列、默认跳过的大对象列、被忽略的列），报告里要列出来；与 results 按位置对应
        List<UncomparedColumns> uncompared = new ArrayList<>(
                Collections.nCopies(tableNames.size(), UncomparedColumns.NONE));
        // 元数据阶段：两端各开一个连接串行加载，各自取自己库里的表名和列名。
        // 加载时遇到的问题只影响所在的那张表，其余的表照常比对。
        // 加载全部成功之后关闭连接出错：忽略，结果与退出码和正常情况相同（与每张表比对用的连接同样处理）
        boolean loaded = false;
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
                // 主键用来配对两端的行，不能被忽略：列进了忽略名单按参数错误处理，这时比对还没有开始
                for (TableSpec side : List.of(sourceSide.spec().orElseThrow(), targetSide.spec().orElseThrow())) {
                    if (normalize.ignores(side.pk().name())) {
                        throw new IllegalArgumentException("--ignore-columns 不能包含主键列：表 " + table
                                + " 的主键列 " + side.pk().name());
                    }
                }
                try {
                    comparable.add(TablePair.align(table, sourceSide.spec().orElseThrow(),
                            targetSide.spec().orElseThrow()));
                    positions.add(i);
                    // 比对只覆盖两端都有的列，且跳过默认跳过的大对象列与被忽略的列：其余的列记下来，报告里列出来
                    uncompared.set(i, UncomparedColumns.of(sourceSide.spec().orElseThrow(),
                            targetSide.spec().orElseThrow(), normalize));
                } catch (IllegalStateException e) {
                    // 两端的主键列不同：这张表比对不了，原因里写明两端的主键列名
                    results.set(i, withoutComparing(table, TableStatus.FAILED, e.getMessage(), sink));
                }
            }
            loaded = true;
        } catch (Exception e) {
            if (!loaded) {
                throw e;
            }
            // 已全部加载成功：这个异常来自关闭连接，忽略
        }
        CompareOptions opts = new CompareOptions(command.maxDetail, normalize);
        List<TableResult> compared = new CompareEngine(command.chunkSize, command.parallel, command.maxConnections)
                .run(comparable, sourceDialect, targetDialect, sourceFactory, targetFactory, opts, sink);
        for (int k = 0; k < compared.size(); k++) {
            results.set(positions.get(k), compared.get(k));
        }

        RunInfo runInfo = new RunInfo(startedAt, System.currentTimeMillis() - startedAt,
                command.chunkSize, command.sourceUrl, command.targetUrl, reportPath.toString());
        ReportModel model = new ReportModelBuilder().build(runInfo, results, uncompared);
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

    /** 建输出目录：路径不合法或建不出来时按参数错误处理，一句话说明是 --out 的问题。 */
    private static Path createOutputDirectory(String outDir) {
        Path path;
        try {
            path = Path.of(outDir);
            Files.createDirectories(path);
        } catch (IOException | InvalidPathException e) {
            throw new IllegalArgumentException("--out 无法创建输出目录 " + outDir + "：" + e.getMessage(), e);
        }
        return path;
    }

    /** 忽略的列：去掉名字两头的空白，空名字丢掉（不给这个选项时 Picocli 给的是一个空字符串）。 */
    private static Set<String> ignoredColumns(List<String> names) {
        return names.stream().map(String::trim).filter(name -> !name.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    /** 缺表的是哪一端；两端都缺时都写上。 */
    private static String missingSide(boolean sourceMissing, boolean targetMissing) {
        if (sourceMissing && targetMissing) {
            return "源端与目标端都不存在";
        }
        return sourceMissing ? "源端不存在" : "目标端不存在";
    }

    /**
     * 一端的元数据加载结果。表不存在时 spec 与 error 都为空；加载时遇到问题（没有主键、表名匹配到多张表、
     * 读取元数据出错）时 spec 为空，error 写明是哪一端的表出了什么问题；加载成功时 spec 是这一端的表规格。
     */
    private record SideLoad(Optional<TableSpec> spec, String error) {
        boolean missing() {
            return spec.isEmpty() && error == null;
        }
    }

    /**
     * 加载一端的表规格。加载时的问题只关系到这一张表，不往上抛，记在结果里，由调用方把这一张表标为失败：
     * 没有主键、主键由多列组成、表名匹配到多张表，以及读取元数据出错（SQLException，例如对这张表没有权限、
     * 驱动对这个对象报错）。连接真的断了时，后面的表会逐个这样失败，整次运行的退出码仍是 2。
     */
    private static SideLoad loadSide(MetaLoader loader, Connection conn, String side, String table) {
        try {
            return new SideLoad(loader.loadTable(conn, table), null);
        } catch (IllegalStateException e) {
            return new SideLoad(Optional.empty(), side + e.getMessage());
        } catch (SQLException e) {
            return new SideLoad(Optional.empty(), side + "读取表 " + table + " 的元数据失败："
                    + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    /**
     * 这张表没有比对就出了结果（缺表或失败）：记下结果，并在控制台上打出它的结束行。
     * 回调只用于展示：它抛出的运行时异常不能让整次运行中止（与比对阶段的回调一样，经 ProgressSink.emit 发出）。
     */
    private static TableResult withoutComparing(String table, TableStatus status, String error, ProgressSink sink) {
        TableResult result = TableResult.notCompared(table, status, error);
        ProgressSink.emit(sink, s -> s.finished(table, result));
        return result;
    }

    /** 控制台的表级汇总：每张表一行（没有比对过的表写明原因），最后是总计：一共多少张表、其中多少张一致。 */
    private static void printSummary(List<TableResult> results, Path reportPath, Path htmlReportPath) {
        System.out.println("表级汇总：");
        for (TableResult result : results) {
            System.out.println("  " + result.table() + "：" + result.summary());
        }
        long consistent = results.stream().filter(r -> r.status() == TableStatus.CONSISTENT).count();
        System.out.println("共 " + results.size() + " 张表，一致 " + consistent + " 张。");
        System.out.println("报告已写入：" + reportPath);
        System.out.println("HTML 报告已写入：" + htmlReportPath);
    }

    /**
     * 退出码规则：有表失败、且没有任何表不一致或缺表 → 2；否则只要有表不是一致 → 1；全部一致 → 0。
     * 装配、连接数据库、读写文件出错的 2 由 run() 直接给出，不经过这里。
     */
    static int exitCode(List<TableResult> results) {
        boolean failed = results.stream().anyMatch(r -> r.status() == TableStatus.FAILED);
        boolean differs = results.stream().anyMatch(r -> r.status() == TableStatus.MISMATCH
                || r.status() == TableStatus.MISSING_TABLE);
        if (failed && !differs) {
            return 2;
        }
        return failed || differs ? 1 : 0;
    }
}
