package io.github.brucekp.rowdiff.model;

import io.github.brucekp.rowdiff.engine.Support.TableStatus;

import java.util.List;

/** 单表报告视图：引擎 TableResult 的渲染侧投影。detailsCount 为截断前全量差异行数；details 由 T7 L3 接入。 */
public record TableReport(String table, TableStatus status, long sourceRows, long targetRows,
                          long mismatchedChunks, int detailsCount, String error,
                          List<RowDiff> details, boolean detailsTruncated) {
}