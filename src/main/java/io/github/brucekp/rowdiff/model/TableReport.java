package io.github.brucekp.rowdiff.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;

import java.util.List;

/**
 * 单表报告视图：引擎 TableResult 的渲染侧投影。detailsCount 为截断前全量差异行数；details 由 L3 行级归并产出。
 * elapsedMillis 是这一张表的比对耗时；没有比对过的表（缺表、加载元数据就失败）为 0。
 * uncompared 是没有参与比对的列：表的状态只覆盖比对过的列，报告要把没比对的列列出来。
 * 写进报告的数据块时，「四类都为空」的这一项不写出，没有未比对列的报告内容不因它改变。
 */
public record TableReport(String table, TableStatus status, long sourceRows, long targetRows,
                          long mismatchedChunks, int detailsCount, String error,
                          List<RowDiff> details, boolean detailsTruncated, long elapsedMillis,
                          @JsonInclude(value = JsonInclude.Include.CUSTOM,
                                  valueFilter = UncomparedColumns.EmptyFilter.class)
                          UncomparedColumns uncompared) {

    /** 没有未比对列的表。 */
    public TableReport(String table, TableStatus status, long sourceRows, long targetRows,
                       long mismatchedChunks, int detailsCount, String error,
                       List<RowDiff> details, boolean detailsTruncated, long elapsedMillis) {
        this(table, status, sourceRows, targetRows, mismatchedChunks, detailsCount, error, details, detailsTruncated,
                elapsedMillis, UncomparedColumns.NONE);
    }

    public TableReport {
        // 数据块里不带这一项时读回来是 null：与「没有未比对列」是同一个意思
        uncompared = uncompared == null ? UncomparedColumns.NONE : uncompared;
    }
}
