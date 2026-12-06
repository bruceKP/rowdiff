package io.github.brucekp.rowdiff.model;

/** 一列差异：列名 + 两端规范化展示值（NULL 显示 "NULL"）。T7 L3 产出，T4 仅定签名。 */
public record ColumnDiff(String column, String sourceDisplay, String targetDisplay) {}