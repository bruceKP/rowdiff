package io.github.brucekp.rowdiff.model;

import java.util.List;

/**
 * 一张表的比对规格。
 * 口径：columns 按 ColumnSpec.ordinal（1 起始的元数据 ORDINAL_POSITION）升序排列；
 * pkIndex 是主键列在 columns 中的 0 起始下标。
 */
public record TableSpec(String name, ColumnSpec pk, List<ColumnSpec> columns, int pkIndex) {
}