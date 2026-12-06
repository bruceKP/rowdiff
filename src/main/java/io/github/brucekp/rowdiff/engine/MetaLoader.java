package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.TableSpec;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/** 从 JDBC 元数据构建 TableSpec。主键从 getPrimaryKeys 取（保序），列从 getColumns 取（按 ORDINAL_POSITION）。 */
public final class MetaLoader {

    public Map<String, TableSpec> load(Connection conn, Dialect dialect, Set<String> includeTables)
            throws SQLException {
        Map<String, TableSpec> result = new TreeMap<>();
        for (String tableName : includeTables) {
            result.put(tableName, loadOne(conn, dialect, tableName));
        }
        return result;
    }

    private TableSpec loadOne(Connection conn, Dialect dialect, String tableName) throws SQLException {
        DatabaseMetaData md = conn.getMetaData();
        // 主键列（序号 1..n，依 KEY_SEQ 升序返回）
        List<String> pkNames = new ArrayList<>();
        try (ResultSet rs = md.getPrimaryKeys(conn.getCatalog(), conn.getSchema(), tableName)) {
            while (rs.next()) {
                pkNames.add(rs.getString("COLUMN_NAME"));
            }
        }
        if (pkNames.isEmpty()) {
            throw new IllegalStateException("表 " + tableName + " 无主键，rowdiff v0.1 仅支持单列主键表（roadmap: v0.3）");
        }
        if (pkNames.size() > 1) {
            throw new IllegalStateException("表 " + tableName + " 主键为复合主键，v0.3 支持");
        }
        // 列清单（保序）
        List<ColumnSpec> columns = new ArrayList<>();
        try (ResultSet rs = md.getColumns(conn.getCatalog(), conn.getSchema(), tableName, null)) {
            while (rs.next()) {
                columns.add(new ColumnSpec(rs.getString("COLUMN_NAME"),
                        rs.getInt("DATA_TYPE"),
                        rs.getString("TYPE_NAME"),
                        rs.getInt("ORDINAL_POSITION")));
            }
        }
        int pkIndex = -1;
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equalsIgnoreCase(pkNames.get(0))) {
                pkIndex = i;
                break;
            }
        }
        if (pkIndex < 0) {
            // 上段主键加载成功但列清单里没找到——大小写敏感实例取不到伪装成"无主键"
            throw new IllegalStateException("表 " + tableName + " 主键列 " + pkNames.get(0)
                    + " 不在元数据列清单中（检查大小写敏感设置）");
        }
        return new TableSpec(tableName, columns.get(pkIndex), columns, pkIndex);
    }
}