package io.github.brucekp.rowdiff.model;

import java.util.List;

/** 一次校验的完整报告模型：运行元信息 + 逐表结果。渲染器与后续 HTML 报告共用。 */
public record ReportModel(RunInfo runInfo, List<TableReport> tables) {
}