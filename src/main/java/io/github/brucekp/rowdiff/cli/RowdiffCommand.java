package io.github.brucekp.rowdiff.cli;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.List;

/** rowdiff 命令行参数（Picocli）。装配与执行在 CliMain，便于测试直接驱动 execute。 */
@Command(name = "rowdiff", mixinStandardHelpOptions = true, version = "rowdiff 0.1.0",
        description = "核对两个数据库的数据一致性（MySQL/达梦）")
public final class RowdiffCommand {

    @Option(names = "--source-url", required = true, description = "源库 JDBC URL")
    public String sourceUrl;

    @Option(names = "--source-user", defaultValue = "root", description = "源库用户名")
    public String sourceUser;

    @Option(names = "--source-pass", defaultValue = "", description = "源库密码")
    public String sourcePass;

    @Option(names = "--target-url", required = true, description = "目标库 JDBC URL")
    public String targetUrl;

    @Option(names = "--target-user", defaultValue = "root", description = "目标库用户名")
    public String targetUser;

    @Option(names = "--target-pass", defaultValue = "", description = "目标库密码")
    public String targetPass;

    @Option(names = {"-t", "--tables"}, required = true, split = ",", description = "待比对表，逗号分隔")
    public List<String> tables;

    @Option(names = "--chunk-size", defaultValue = "5000", description = "keyset 分块大小")
    public int chunkSize;

    @Option(names = "--max-detail", defaultValue = "1000", description = "每表最多保留的差异明细行数")
    public int maxDetail;

    @Option(names = "--parallel", defaultValue = "4", description = "同时比对的表数（每张表使用各自的数据库连接）")
    public int parallel;

    @Option(names = "--max-connections", defaultValue = "8", description = "同时执行的数据库查询数上限")
    public int maxConnections;

    @Option(names = "--out", defaultValue = "./rowdiff-report", description = "报告输出目录")
    public String outDir;

    @Option(names = "--ignore-columns", split = ",", defaultValue = "",
            description = "不参与比对的列，逗号分隔，列名不区分大小写（不能包含主键列）")
    public List<String> ignoreColumns;

    @Option(names = "--include-lob", description = "比对大对象列（BLOB/CLOB/TEXT 等）；默认跳过，两端视为相同")
    public boolean includeLob;
}