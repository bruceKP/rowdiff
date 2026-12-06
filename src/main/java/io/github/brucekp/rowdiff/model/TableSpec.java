package io.github.brucekp.rowdiff.model;

import java.util.List;

/** 一张表的比对规格。pkIndex：主键列在 columns 中的下标。 */
public record TableSpec(String name, ColumnSpec pk, List<ColumnSpec> columns, int pkIndex) {
}