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
     * 单表比对结果（9 组件终版，T5 起消费首组件 table 渲染报告）。
     * details/detailsTruncated 由 T7 L3 接入，本任务恒为空列表。
     */
    public record TableResult(String table, TableStatus status, long sourceRows, long targetRows,
                              long mismatchedChunks, List<RowDiff> details,
                              boolean detailsTruncated, String error, long elapsedMillis) {}
}