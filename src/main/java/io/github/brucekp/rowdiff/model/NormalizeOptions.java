package io.github.brucekp.rowdiff.model;

import java.util.Set;

/**
 * 规范化配置（spec §6.2）。precision：时间截断位数（毫秒=3，0=秒）。
 * ignoredColumns 是不参与比对的列（块哈希与差异明细都跳过），按列名匹配时不区分大小写；
 * includeLob 为 false 时大对象列不参与比对（两端都视为相同）。
 */
public record NormalizeOptions(int precision, Set<String> ignoredColumns, boolean includeLob) {

    public static final NormalizeOptions DEFAULT = new NormalizeOptions(3, Set.of(), false);

    /** 这一列是否在忽略名单里：列名不区分大小写。 */
    public boolean ignores(String column) {
        for (String ignored : ignoredColumns) {
            if (ignored.equalsIgnoreCase(column)) {
                return true;
            }
        }
        return false;
    }
}