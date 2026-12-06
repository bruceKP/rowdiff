package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.RowDiff;

import java.util.List;

/** 引擎层公共小类型（文件聚集，避免一记录一文件，ponytail）。 */
public final class Support {

    private Support() {}

    /** 一个分块页内的一行：主键值 + 按 spec.columns() 顺序的全列值（含主键列）。 */
    public record RowData(Object pk, List<Object> values) {}

    public enum TableStatus { CONSISTENT, MISMATCH, MISSING_TABLE, FAILED }

    public record CompareOptions(int chunkSize, int maxDetail, NormalizeOptions normalize) {
        public static final CompareOptions DEFAULT = new CompareOptions(5000, 1000, NormalizeOptions.DEFAULT);
    }

    /**
     * 单表比对结果（10 组件终版）。
     * totalDiffRows 为截断前全量差异行数（spec §7 统计数字始终全量），T5 阶段 L3 未接入恒为 0，T7 填真值；
     * details/detailsTruncated 由 T7 L3 接入，本任务恒为空列表/false。
     */
    public record TableResult(String table, TableStatus status, long sourceRows, long targetRows,
                              long mismatchedChunks, List<RowDiff> details,
                              boolean detailsTruncated, String error, long elapsedMillis,
                              long totalDiffRows) {}
}