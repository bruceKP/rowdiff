package io.github.brucekp.rowdiff.model;

/**
 * 一次校验的运行元信息。
 * reportPath 为 Markdown 报告落盘路径（Task 5 简报 Step 1「含报告文件路径字段」）。
 */
public record RunInfo(long startedAtMillis, long elapsedMillis, int chunkSize,
                      String sourceUrl, String targetUrl, String reportPath) {
}