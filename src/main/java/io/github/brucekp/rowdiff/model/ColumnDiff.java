package io.github.brucekp.rowdiff.model;

/** 一列差异：列名 + 两端规范化展示值（NULL 显示 "NULL"）。由行级归并在两端配对的两行之间产出。 */
public record ColumnDiff(String column, String sourceDisplay, String targetDisplay) {}