package io.github.brucekp.rowdiff.model;

/** 差异类型：仅源端有、仅目标端有、两端都有但值不同。T7 L3 归并产出，T4 仅定签名。 */
public enum DiffType { ONLY_SOURCE, ONLY_TARGET, MISMATCH }