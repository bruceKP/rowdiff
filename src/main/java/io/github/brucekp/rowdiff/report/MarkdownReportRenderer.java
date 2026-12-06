package io.github.brucekp.rowdiff.report;

import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RunInfo;
import io.github.brucekp.rowdiff.model.TableReport;

import java.time.Instant;

/** Markdown 报告：CI 可贴、可进 git（spec §7）。状态文案用中文，便于交付直接阅读。 */
public final class MarkdownReportRenderer {

    public String render(ReportModel report) {
        RunInfo info = report.runInfo();
        StringBuilder out = new StringBuilder();
        out.append("# rowdiff 校验报告\n\n");
        out.append("- 生成时间：").append(Instant.ofEpochMilli(info.startedAtMillis())).append('\n');
        out.append("- 报告文件：").append(info.reportPath()).append('\n');
        out.append("- 源库：").append(info.sourceUrl())
                .append(" / 目标库：").append(info.targetUrl()).append('\n');
        out.append("- 耗时：").append(info.elapsedMillis()).append(" ms / 分块大小：")
                .append(info.chunkSize()).append("\n\n");
        out.append("| 表 | 状态 | 源行数 | 目标行数 | 不一致块 | 明细数 |\n");
        out.append("|---|---|---|---|---|---|\n");
        for (TableReport t : report.tables()) {
            out.append("| ").append(t.table()).append(" | ").append(statusText(t)).append(" | ")
                    .append(t.sourceRows()).append(" | ").append(t.targetRows()).append(" | ")
                    .append(t.mismatchedChunks()).append(" | ").append(t.detailsCount())
                    .append(t.detailsTruncated() ? "（已截断）" : "").append(" |\n");
        }
        long ok = report.tables().stream()
                .filter(t -> t.status() == TableStatus.CONSISTENT).count();
        out.append("\n共 ").append(report.tables().size()).append(" 表，一致 ")
                .append(ok).append(" 表。\n");
        return out.toString();
    }

    private static String statusText(TableReport t) {
        return switch (t.status()) {
            case CONSISTENT -> "一致";
            case MISMATCH -> "不一致";
            case MISSING_TABLE -> "表缺失";
            case FAILED -> "失败：" + (t.error() == null ? "未知错误" : t.error());
        };
    }
}