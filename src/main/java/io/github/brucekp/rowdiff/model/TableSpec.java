package io.github.brucekp.rowdiff.model;

import java.util.List;

/**
 * 一张表的比对规格。
 * 口径：MetaLoader 直接加载出的规格里，columns 按 ColumnSpec.ordinal（1 起始的元数据 ORDINAL_POSITION）升序排列；
 * 两端对齐后的规格（见 Support.TablePair）只留两端都有的列，顺序以源端为准。
 * pkIndex 是主键列在 columns 中的 0 起始下标。
 */
public record TableSpec(String name, ColumnSpec pk, List<ColumnSpec> columns, int pkIndex) {
}