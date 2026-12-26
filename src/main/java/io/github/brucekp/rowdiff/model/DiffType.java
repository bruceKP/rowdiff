package io.github.brucekp.rowdiff.model;

/** 差异类型：仅源端有、仅目标端有、两端都有但值不同。由行级归并在两端按主键配对时判定。 */
public enum DiffType { ONLY_SOURCE, ONLY_TARGET, MISMATCH }