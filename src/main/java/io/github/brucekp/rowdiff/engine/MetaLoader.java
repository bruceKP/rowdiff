package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.TableSpec;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 从 JDBC 元数据构建 TableSpec。先确认表存在，再取主键（保序）和列（按 ORDINAL_POSITION）。
 * 表名和列名都取这一端库里实际存储的写法，这一端的 SQL 由此生成。
 */
public final class MetaLoader {

    /**
     * 加载一张表的规格。
     * 表不存在时返回 empty；表存在但没有主键、主键由多列组成、或表名匹配到多张表时抛 IllegalStateException。
     * 缺表与无主键是两回事，不能混在一起报。抛出的异常只关系到这一张表，由调用方按表处理。
     */
    public Optional<TableSpec> loadTable(Connection conn, String tableName) throws SQLException {
        DatabaseMetaData md = conn.getMetaData();
        String catalog = conn.getCatalog();
        String schema = conn.getSchema();
        String storedName = findTable(md, catalog, schema, tableName);
        if (storedName == null) {
            return Optional.empty();
        }
        // 主键列（序号 1..n，依 KEY_SEQ 升序返回）
        List<String> pkNames = new ArrayList<>();
        try (ResultSet rs = md.getPrimaryKeys(catalog, schema, storedName)) {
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
        // 列清单（读取后按 ORDINAL_POSITION 升序排序，防驱动不保序）
        List<ColumnSpec> columns = new ArrayList<>();
        try (ResultSet rs = md.getColumns(catalog, schema, storedName, null)) {
            while (rs.next()) {
                // 表名参数里的 _ 和 % 是通配符：同一模式下名字相近的表（如 a_1 与 aX1）的列也会一起返回，
                // 并进来的列在本表里不存在，后面的 SQL 会报「无效的列名」。只认 TABLE_NAME 与解析出的表名逐字相同的行
                if (!storedName.equals(rs.getString("TABLE_NAME"))) {
                    continue;
                }
                columns.add(new ColumnSpec(rs.getString("COLUMN_NAME"),
                        rs.getInt("DATA_TYPE"),
                        rs.getString("TYPE_NAME"),
                        rs.getInt("ORDINAL_POSITION")));
            }
        }
        columns = orderByOrdinal(columns);
        // 主键名与列清单同源同大小写，精确匹配在大小写敏感与不敏感的实例上都成立（spec §6.5）
        int pkIndex = -1;
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equals(pkNames.get(0))) {
                pkIndex = i;
                break;
            }
        }
        if (pkIndex < 0) {
            // 主键加载成功但列清单里没找到——大小写敏感实例取不到时不能伪装成"无主键"
            throw new IllegalStateException("表 " + tableName + " 主键列 " + pkNames.get(0)
                    + " 不在元数据列清单中（检查大小写敏感设置）");
        }
        return Optional.of(new TableSpec(storedName, columns.get(pkIndex), columns, pkIndex));
    }

    /**
     * 表是否存在；存在则返回库里实际存储的表名（后续的元数据查询和 SQL 都用它），不存在返回 null。
     * 先按给定名称直接查，有逐字相同的表就用它（名称里的 _ 和 % 会被驱动当成通配符，所以结果还要逐字比对）；
     * 没有时再在当前 schema 的全部表里按不区分大小写找一次——达梦大小写敏感实例上不带引号建的表会存成大写，
     * 而命令行给的通常是另一端（如 MySQL）的小写名。
     * 不区分大小写匹配到多张表时无法确定是哪一张，抛 IllegalStateException 并列出匹配到的表名。
     */
    private static String findTable(DatabaseMetaData md, String catalog, String schema, String tableName)
            throws SQLException {
        try (ResultSet rs = md.getTables(catalog, schema, tableName, null)) {
            while (rs.next()) {
                if (tableName.equals(rs.getString("TABLE_NAME"))) {
                    return tableName;
                }
            }
        }
        List<String> sameNameIgnoringCase = new ArrayList<>();
        try (ResultSet rs = md.getTables(catalog, schema, null, null)) {
            while (rs.next()) {
                String stored = rs.getString("TABLE_NAME");
                if (tableName.equals(stored)) {
                    return stored;
                }
                if (stored != null && stored.equalsIgnoreCase(tableName)) {
                    sameNameIgnoringCase.add(stored);
                }
            }
        }
        if (sameNameIgnoringCase.size() > 1) {
            throw new IllegalStateException("表 " + tableName + " 按名称不区分大小写匹配到多张表："
                    + String.join("、", sameNameIgnoringCase) + "，请改用与库中一致的表名");
        }
        return sameNameIgnoringCase.isEmpty() ? null : sameNameIgnoringCase.get(0);
    }

    /** 按 ColumnSpec.ordinal（1 起始的元数据 ORDINAL_POSITION）升序返回新列表，不改动入参。 */
    static List<ColumnSpec> orderByOrdinal(List<ColumnSpec> columns) {
        List<ColumnSpec> sorted = new ArrayList<>(columns);
        sorted.sort(Comparator.comparingInt(ColumnSpec::ordinal));
        return sorted;
    }
}
