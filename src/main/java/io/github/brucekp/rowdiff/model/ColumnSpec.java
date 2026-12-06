package io.github.brucekp.rowdiff.model;

import java.sql.Types;

/** 比对涉及的列：名称 + JDBC 类型（跨库统一取源端元数据）。 */
public record ColumnSpec(String name, int sqlType, String typeName, int ordinal) {

    /** 该列是否按 spec §6.2 跳过哈希的大对象类型。 */
    public boolean isLob() {
        return switch (sqlType) {
            case Types.BLOB, Types.CLOB, Types.NCLOB, Types.LONGVARBINARY, Types.LONGVARCHAR -> true;
            default -> false;
        };
    }
}