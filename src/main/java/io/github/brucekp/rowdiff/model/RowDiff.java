package io.github.brucekp.rowdiff.model;

import java.util.List;

/** 一行差异：类型 + 主键展示值 + 列级差异清单。T7 L3 归并产出，T4 仅定签名。 */
public record RowDiff(DiffType type, String pkDisplay, List<ColumnDiff> columns) {}