package io.github.brucekp.rowdiff.model;

import java.util.Set;

/** 规范化配置（spec §6.2）。precision：时间截断位数（毫秒=3，0=秒）。 */
public record NormalizeOptions(int precision, Set<String> ignoredColumns, boolean includeLob) {

    public static final NormalizeOptions DEFAULT = new NormalizeOptions(3, Set.of(), false);
}