package io.github.brucekp.rowdiff.model;

/**
 * 一次校验的运行元信息。
 * startedAtMillis 是这次运行开始的时刻，两种报告都按它显示开始时间（不是报告写出的时刻）；
 * reportPath 为 Markdown 报告落盘路径。
 */
public record RunInfo(long startedAtMillis, long elapsedMillis, int chunkSize,
                      String sourceUrl, String targetUrl, String reportPath) {
}
