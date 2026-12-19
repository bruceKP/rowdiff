package io.github.brucekp.rowdiff.model;

import io.github.brucekp.rowdiff.engine.Support.TableStatus;

import java.util.List;

/**
 * 单表报告视图：引擎 TableResult 的渲染侧投影。detailsCount 为截断前全量差异行数；details 由 T7 L3 接入。
 * elapsedMillis 是这一张表的比对耗时；没有比对过的表（缺表、加载元数据就失败）为 0。
 */
public record TableReport(String table, TableStatus status, long sourceRows, long targetRows,
                          long mismatchedChunks, int detailsCount, String error,
                          List<RowDiff> details, boolean detailsTruncated, long elapsedMillis) {
}
