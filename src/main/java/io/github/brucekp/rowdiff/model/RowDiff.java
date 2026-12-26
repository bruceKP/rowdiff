package io.github.brucekp.rowdiff.model;

import java.util.List;

/** 一行差异：类型 + 主键展示值 + 列级差异清单，由行级归并产出；单侧独有的行没有列级清单。 */
public record RowDiff(DiffType type, String pkDisplay, List<ColumnDiff> columns) {}