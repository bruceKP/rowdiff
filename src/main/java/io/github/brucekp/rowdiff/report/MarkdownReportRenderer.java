package io.github.brucekp.rowdiff.report;

import io.github.brucekp.rowdiff.core.PasswordMasker;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import io.github.brucekp.rowdiff.model.ColumnDiff;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RowDiff;
import io.github.brucekp.rowdiff.model.RunInfo;
import io.github.brucekp.rowdiff.model.TableReport;
import io.github.brucekp.rowdiff.model.UncomparedColumns;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Markdown 报告：表级汇总 + 未比对的列 + 差异明细，CI 可贴、可进 git（spec §7）。状态文案用中文，便于交付直接阅读。
 * 连接地址与错误信息里的密码由 {@link PasswordMasker} 遮掉（与 HTML 报告共用）。
 */
public final class MarkdownReportRenderer {

    /**
     * 开始时间的写法，Markdown 与 HTML 报告共用这一份（HTML 报告经 {@link #startTime(long)} 取同一段文字）：
     * 比对开始的时刻按 JVM 默认时区显示，带时区偏移，精确到秒。
     * 小写的 xxx 在零偏移时也写成 +00:00，不写成 Z。不要改回在模板里用 FreeMarker 自己的日期格式化
     * （iso_local、X）：它们在零偏移时写的是 Z，只在默认时区是 UTC 的环境里与这里不同（UTC+8 下两种写法碰巧一样）。
     */
    private static final DateTimeFormatter START_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx");

    /** 开始时间的文字：两种报告都只从这里取，写法只在这一处定义。 */
    static String startTime(long startedAtMillis) {
        return START_TIME.format(Instant.ofEpochMilli(startedAtMillis).atZone(ZoneId.systemDefault()));
    }

    public String render(ReportModel report) {
        // 连接地址与错误信息里可能带着密码，写出前遮掉（与 HTML 报告共用同一处）
        ReportModel masked = PasswordMasker.mask(report);
        RunInfo info = masked.runInfo();
        StringBuilder out = new StringBuilder();
        out.append("# rowdiff 校验报告\n\n");
        out.append("- 开始时间：")
                .append(startTime(info.startedAtMillis()))
                .append('\n');
        out.append("- 报告文件：").append(info.reportPath()).append('\n');
        out.append("- 源库：").append(info.sourceUrl())
                .append(" / 目标库：").append(info.targetUrl()).append('\n');
        out.append("- 耗时：").append(info.elapsedMillis()).append(" ms / 分块大小：")
                .append(info.chunkSize()).append("\n\n");
        // 「差异行数」是截断前的全量差异行数（spec §7 统计数字始终全量），所以这一格不带截断标记；
        // 明细被截断时，由明细表的标题和表尾提示来说明
        out.append("| 表 | 状态 | 源行数 | 目标行数 | 不一致块 | 差异行数 |\n");
        out.append("|---|---|---|---|---|---|\n");
        for (TableReport t : masked.tables()) {
            // 表名与状态文字（失败原因来自异常信息）也来自数据：同样过单元格转义，一条失败原因里带的换行不会把表格从这一行断开
            out.append("| ").append(cell(t.table())).append(" | ").append(cell(statusText(t))).append(" | ")
                    .append(count(t.sourceRows())).append(" | ").append(count(t.targetRows())).append(" | ")
                    .append(count(t.mismatchedChunks())).append(" | ").append(t.detailsCount()).append(" |\n");
        }
        long ok = masked.tables().stream()
                .filter(t -> t.status() == TableStatus.CONSISTENT).count();
        out.append("\n共 ").append(masked.tables().size()).append(" 表，一致 ")
                .append(ok).append(" 表。\n");
        renderUncompared(out, masked.tables());
        for (TableReport t : masked.tables()) {
            renderDetails(out, t);
        }
        return out.toString();
    }

    /**
     * 没有参与比对的列：只给有这种列的表各输出一行，放在表级汇总之后、差异明细之前——表的状态只覆盖比对过的列，
     * 「一致」覆盖了什么要紧接着「一致」来说明。没有任何未比对列时这一节一个字节都不输出。
     */
    private static void renderUncompared(StringBuilder out, List<TableReport> tables) {
        if (tables.stream().allMatch(t -> t.uncompared().isEmpty())) {
            return;
        }
        out.append("\n## 未比对的列\n\n");
        out.append("上面的状态只针对参与比对的列。下面这些列没有参与比对：\n\n");
        out.append("| 表 | 仅源端有的列 | 仅目标端有的列 | 默认跳过的大对象列 | 被 --ignore-columns 排除的列 |\n");
        out.append("|---|---|---|---|---|\n");
        for (TableReport t : tables) {
            UncomparedColumns columns = t.uncompared();
            if (columns.isEmpty()) {
                continue;
            }
            out.append("| ").append(cell(t.table())).append(" |").append(group(columns.onlySource()))
                    .append(" |").append(group(columns.onlyTarget())).append(" |").append(group(columns.lobSkipped()))
                    .append(" |").append(group(columns.ignored())).append(" |\n");
        }
    }

    /** 一组列名：有列时以一个空格起头（「 |」与列名之间），用「、」连接，每个名字过单元格转义；没有列时是空的（格子留空）。 */
    private static String group(List<String> columns) {
        return columns.isEmpty() ? "" : " " + String.join("、", columns.stream().map(MarkdownReportRenderer::cell).toList());
    }

    /** 行数与不一致块数：没有比对过的表用 -1 占位，显示成破折号（与 HTML 报告一致）。 */
    private static String count(long number) {
        return number < 0 ? "—" : String.valueOf(number);
    }

    /** 差异明细节（spec §7）：只给有差异行的表输出；每个列级差异占一行，单侧独有的行列留空。 */
    private static void renderDetails(StringBuilder out, TableReport t) {
        if (t.details().isEmpty() && !t.detailsTruncated()) {
            return;
        }
        out.append("\n## ").append(t.table()).append(" 差异明细（")
                .append(t.detailsTruncated() ? "前 " : "共 ").append(t.details().size()).append(" 行）\n\n");
        out.append("| 类型 | 主键 | 列 | 源值 | 目标值 |\n");
        out.append("|---|---|---|---|---|\n");
        for (RowDiff d : t.details()) {
            String type = cell(d.type().name());
            String pk = cell(d.pkDisplay());
            if (d.columns().isEmpty()) {
                out.append("| ").append(type).append(" | ").append(pk).append(" | | | |\n");
                continue;
            }
            for (ColumnDiff c : d.columns()) {
                out.append("| ").append(type).append(" | ").append(pk).append(" | ")
                        .append(cell(c.column())).append(" | ").append(cell(c.sourceDisplay())).append(" | ")
                        .append(cell(c.targetDisplay())).append(" |\n");
            }
        }
        if (t.detailsTruncated()) {
            out.append("\n（明细已截断，完整差异行数统计见上表）\n");
        }
    }

    /**
     * 表格单元格转义。主键、列名和两端的值都来自数据：竖线会让列错位，换行会把这一行截断。
     * 做法是反斜杠和竖线前加反斜杠，换行（含 \r\n 和 \r）换成字面量 \n。
     */
    private static String cell(String value) {
        return value.replace("\\", "\\\\")
                .replace("|", "\\|")
                .replace("\r\n", "\\n")
                .replace("\r", "\\n")
                .replace("\n", "\\n");
    }

    private static String statusText(TableReport t) {
        return switch (t.status()) {
            case CONSISTENT -> "一致";
            case MISMATCH -> "不一致";
            // 写明是哪一端缺，与 HTML 报告一致；原因不会为空，真为空时只写状态
            case MISSING_TABLE -> t.error() == null ? "表缺失" : "表缺失（" + t.error() + "）";
            case FAILED -> "失败：" + (t.error() == null ? "未知错误" : t.error());
        };
    }
}