package io.github.brucekp.rowdiff.dm;

import io.github.brucekp.rowdiff.CliMain;
import io.github.brucekp.rowdiff.core.ValueNormalizer;
import io.github.brucekp.rowdiff.demo.DemoDataGenerator;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.dialect.Dialects;
import io.github.brucekp.rowdiff.engine.MetaLoader;
import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.TableSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 达梦跨库集成：MySQL（Testcontainers 一次性容器）与达梦（本机常驻实例，不走 Testcontainers）互相比对。
 * 多数场景是源 MySQL → 目标达梦，另有反方向（源达梦 → 目标 MySQL）的用例。
 * 每个场景对达梦两种初始化各跑一遍（spec §10.3）：大小写不敏感 5236 / 大小写敏感 5237。
 * 两个实例的启动方式见 docker-compose.yml 与 scripts/dm8-sensitive.sh；仅 {@code mvn -Pdm test} 运行本类。
 */
@Tag("dm")
@Testcontainers
class DmCompareIT {

    /** 大小写不敏感实例（CASE_SENSITIVE=0）。 */
    static final String DM_CASE_INSENSITIVE = "jdbc:dm://localhost:5236";
    /** 大小写敏感实例（CASE_SENSITIVE=1）：未加引号的标识符会被转成大写。 */
    static final String DM_CASE_SENSITIVE = "jdbc:dm://localhost:5237";
    static final String DM_USER = "SYSDBA";
    static final String DM_PASS = "SYSDBA";

    static final long ROWS = 50_000;
    /** 注入率 0.1%：5 万行约 50 行被篡改。 */
    static final double DIFF_RATE = 0.001;

    /** rewriteBatchedStatements：5 万行造数按批改写为多值 INSERT；不开则逐行自动提交，单次造数约 100 秒。 */
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withUsername("rowdiff")
            .withPassword("rowdiff")
            .withDatabaseName("demo")
            .withUrlParam("rewriteBatchedStatements", "true");

    @TempDir
    Path outDir;

    /** 本次调用所用的达梦实例与其上造过的表（达梦实例是常驻开发库，用完即删，见 {@link #dropDmTables()}）。 */
    private String dmUrl;
    private final List<String> dmTables = new ArrayList<>();
    /** 用不带引号的 SQL 建的表：清理时同样不能带引号。 */
    private final List<String> dmUnquotedTables = new ArrayList<>();

    /**
     * 两种达梦实例各跑一遍（spec §10.3）。每项带上该实例应有的大写敏感模式：
     * 造数器给所有标识符加引号，两端列名都是小写，比对本身区分不出实例模式，
     * 所以模式由 {@link #assertCaseSensitiveMode(String, String)} 逐用例核对。
     */
    static Stream<Arguments> dmInstances() {
        return Stream.of(
                Arguments.of(DM_CASE_INSENSITIVE, "0"),
                Arguments.of(DM_CASE_SENSITIVE, "1"));
    }

    /** 场景 1：双端各造 5 万行零差异 → 退出码 0，报告标一致。 */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void identicalTablesExitZero(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "orders_dm_zero";
        seedMysql(table, 0.0);
        seedDm(dmUrl, table, 0.0);

        int exit = execute(dmUrl, table);

        // 报告随断言消息一并输出：表级失败（FAILED）的原因在报告里
        Path report = outDir.resolve("report.md");
        String md = Files.exists(report) ? Files.readString(report) : "<未生成报告>";
        assertEquals(0, exit, md);
        assertTrue(md.contains("| " + table + " | 一致 | " + ROWS + " | " + ROWS + " | 0 | 0 |"), md);
    }

    /** 场景 2：达梦侧注入 0.1% 差异 → 退出码 1，报告标不一致。 */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void injectedDiffExitsOneAndReportShowsMismatch(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "orders_dm_diff";
        seedMysql(table, 0.0);
        seedDm(dmUrl, table, DIFF_RATE);

        assertMismatch(dmUrl, table);

        // 不一致确由注入产生：达梦侧被篡改的行数应≈rows*rate（篡改行的 customer/status 带固定前缀）
        long mutated = queryLong(dmUrl, "SELECT COUNT(*) FROM \"" + table
                + "\" WHERE \"customer\" LIKE 'mutated-%' OR \"status\" LIKE 'corrupted%'");
        long expected = Math.round(ROWS * DIFF_RATE);
        assertTrue(mutated >= expected / 2 && mutated <= expected * 3,
                "达梦侧差异行数应≈rows*rate=" + expected + "，实际 " + mutated);
    }

    /** 场景 3：金额 DECIMAL 与时间列确实进入比对（不被跳过），且跨库取值规范化结果一致。 */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void decimalAndTimestampColumnsEnterComparison(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "orders_dm_types";
        seedMysql(table, 0.0);
        seedDm(dmUrl, table, 0.0);
        assertTypesRouteAlike(dmUrl, table);

        // 取中间一行：落在非首页分块，顺带走到达梦 keyset 翻页（WHERE pk > ?）
        long id = ROWS / 2;
        // 只把金额加 0.01（DECIMAL(12,2) 的最小刻度）→ 判不一致，说明金额列参与了比对
        updateDm(dmUrl, "UPDATE \"" + table + "\" SET \"amount\" = \"amount\" + 0.01 WHERE \"id\" = ?", id);
        // 只改一行，就应恰好一个分块摘要不同：为 0 说明该列没进比对，大于 1 说明 keyset 翻页有行重叠
        assertEquals(1, assertMismatch(dmUrl, table), "金额列单独改动后的不一致块数");
        // L3 跨库明细：差异定位到这一行的 amount 列
        String md = Files.readString(outDir.resolve("report.md"));
        assertTrue(md.contains("| MISMATCH | " + id + " | amount | "), md);

        // 重新造数还原后只把时间挪后 1 秒 → 判不一致，说明时间列参与了比对
        seedDm(dmUrl, table, 0.0);
        updateDm(dmUrl, "UPDATE \"" + table + "\" SET \"created_at\" = DATEADD(SECOND, 1, \"created_at\")"
                + " WHERE \"id\" = ?", id);
        assertEquals(1, assertMismatch(dmUrl, table), "时间列单独改动后的不一致块数");
        assertTrue(Files.readString(outDir.resolve("report.md"))
                .contains("| MISMATCH | " + id + " | created_at | "), "时间列差异的行级明细");
    }

    /**
     * 场景 4：达梦侧缺一行，并在末尾多出一行（两端主键集合不同）。
     * 达梦一侧要按源端每一块的主键范围取数（带上限的 SQL），源端取完后还要把剩下的行取完。
     * 差异应恰好是这两行；不一致块是缺行所在的块加上尾部的一块。
     */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void missingAndExtraRowsOnDamengAreReportedExactly(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "orders_dm_gap";
        seedMysql(table, 0.0);
        seedDm(dmUrl, table, 0.0);
        long missing = ROWS / 2;
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement()) {
            assertEquals(1, st.executeUpdate("DELETE FROM \"" + table + "\" WHERE \"id\" = " + missing),
                    "应恰好删除一行");
            st.executeUpdate("INSERT INTO \"" + table + "\" VALUES (" + (ROWS + 1)
                    + ", 'dm-extra', 1.00, 'EXTRA', CURRENT_TIMESTAMP)");
        }

        assertEquals(2, assertMismatch(dmUrl, table), "不一致块数：缺行所在的块，加上尾部多出的一块");
        String md = Files.readString(outDir.resolve("report.md"));
        // 删一行、加一行，两端行数相等；差异行数是 2
        assertTrue(md.contains("| " + table + " | 不一致 | " + ROWS + " | " + ROWS + " | 2 | 2 |"), md);
        assertTrue(md.contains("| ONLY_SOURCE | " + missing + " | | | |\n"), md);
        assertTrue(md.contains("| ONLY_TARGET | " + (ROWS + 1) + " | | | |\n"), md);
    }

    /**
     * 场景 5（两端各用自己库里的标识符）：达梦一侧用不带引号的 SQL 建表，列名按建表语句里的写法存成大写
     * （ID / CUSTOMER / AMOUNT …）；在大小写敏感实例上，表名也会存成大写（ORDERS_DM_UPPER）。
     * MySQL 一侧是造数器建的小写同名表（orders_dm_upper / id / customer / amount …）。
     * 两端数据相同应判一致；达梦侧改一行后应恰好报 1 行差异，并定位到 amount 列。
     * 正向（源 MySQL、目标达梦）和反向（源达梦、目标 MySQL）都要成立。
     */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void unquotedDamengTableComparesWithLowercaseMysqlTable(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "orders_dm_upper";
        seedMysql(table, 0.0);
        copyMysqlRowsToUnquotedDmTable(dmUrl, table);
        Path report = outDir.resolve("report.md");

        int exit = execute(dmUrl, table);

        String md = Files.readString(report);
        assertEquals(0, exit, md);
        assertTrue(md.contains("| " + table + " | 一致 | " + ROWS + " | " + ROWS + " | 0 | 0 |"), md);

        long id = ROWS / 2;
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement()) {
            assertEquals(1, st.executeUpdate("UPDATE " + table + " SET AMOUNT = AMOUNT + 0.01 WHERE ID = " + id),
                    "应恰好改动一行");
        }

        assertEquals(1, execute(dmUrl, table));
        md = Files.readString(report);
        assertTrue(md.contains("| " + table + " | 不一致 | " + ROWS + " | " + ROWS + " | 1 | 1 |"), md);
        // 源端是 MySQL：明细里的列名用源端的名称（小写）
        assertTrue(md.contains("| MISMATCH | " + id + " | amount | "), md);

        // 反向：达梦是源端，MySQL 是目标端。列名用源端的名称，即达梦一侧建表时写入的 AMOUNT
        assertEquals(1, executeReverse(dmUrl, table));
        md = Files.readString(report);
        assertTrue(md.contains("| " + table + " | 不一致 | " + ROWS + " | " + ROWS + " | 1 | 1 |"), md);
        assertTrue(md.contains("| MISMATCH | " + id + " | AMOUNT | "), md);

        // 请求的表名改用大写：MySQL 在 Linux 上表名区分大小写，要按不区分大小写找到小写的同名表（数据仍是改过的状态）
        String upperName = table.toUpperCase(Locale.ROOT);
        assertEquals(1, execute(dmUrl, upperName));
        md = Files.readString(report);
        assertTrue(md.contains("| " + upperName + " | 不一致 | " + ROWS + " | " + ROWS + " | 1 | 1 |"), md);
        assertTrue(md.contains("| MISMATCH | " + id + " | amount | "), md);
    }

    /** 场景 6（反方向）：源达梦、目标 MySQL。两端相同判一致；达梦（源端）改一行的时间后判不一致，明细定位到这一行的时间列。 */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void reverseDirectionDamengSourceMysqlTarget(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "orders_dm_reverse";
        seedMysql(table, 0.0);
        seedDm(dmUrl, table, 0.0);
        Path report = outDir.resolve("report.md");

        int exit = executeReverse(dmUrl, table);

        String md = Files.readString(report);
        assertEquals(0, exit, md);
        assertTrue(md.contains("| " + table + " | 一致 | " + ROWS + " | " + ROWS + " | 0 | 0 |"), md);

        long id = ROWS / 2;
        updateDm(dmUrl, "UPDATE \"" + table + "\" SET \"created_at\" = DATEADD(SECOND, 1, \"created_at\")"
                + " WHERE \"id\" = ?", id);

        assertEquals(1, executeReverse(dmUrl, table));
        md = Files.readString(report);
        assertTrue(md.contains("| " + table + " | 不一致 | " + ROWS + " | " + ROWS + " | 1 | 1 |"), md);
        assertTrue(md.contains("| MISMATCH | " + id + " | created_at | "), md);
    }

    /**
     * 场景 7（只在大小写敏感实例上）：表名匹配到多张表。同一个 schema 里有 ORDERS_AMBIGUOUS 和 Orders_Ambiguous
     * 两张只有大小写不同的表，用小写名字 orders_ambiguous 请求时无法确定是哪一张。
     * 这张表应记为失败并写明匹配到多张表，整次运行照常产出报告（MySQL 一侧的表是正常的）。
     * 有表失败、且没有任何表不一致或缺表：退出码 2。
     */
    @Test
    void ambiguousTableNameOnDamengFailsOnlyThatTable() throws Exception {
        assertCaseSensitiveMode(DM_CASE_SENSITIVE, "1");
        String table = "orders_ambiguous";
        this.dmUrl = DM_CASE_SENSITIVE;
        // 两张表的名字只差大小写，清理时必须按各自的写法加引号
        dmTables.addAll(List.of("ORDERS_AMBIGUOUS", "Orders_Ambiguous"));
        seedMysql(table, 0.0);
        try (Connection conn = dmConnection(DM_CASE_SENSITIVE); Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS \"ORDERS_AMBIGUOUS\"");
            st.execute("DROP TABLE IF EXISTS \"Orders_Ambiguous\"");
            st.execute("CREATE TABLE \"ORDERS_AMBIGUOUS\" (\"id\" BIGINT PRIMARY KEY, \"v\" VARCHAR(20))");
            st.execute("CREATE TABLE \"Orders_Ambiguous\" (\"id\" BIGINT PRIMARY KEY, \"v\" VARCHAR(20))");
        }

        int exit = execute(DM_CASE_SENSITIVE, table);

        String md = Files.readString(outDir.resolve("report.md"));
        assertEquals(2, exit, md);
        assertTrue(md.contains("| " + table + " | 失败：目标端表 orders_ambiguous 按名称不区分大小写匹配到多张表"), md);
        assertTrue(md.contains("ORDERS_AMBIGUOUS") && md.contains("Orders_Ambiguous"), md);
    }

    /**
     * 场景 8：大对象列默认跳过（两端视为相同），--include-lob 打开后参与比对，明细定位到这一列。
     * 达梦驱动对 BLOB/CLOB 列取出来的是 LOB 对象而不是 byte[]/String，取数时要先取成内容；
     * 正向（源 MySQL）和反向（源达梦）都要成立。
     */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void lobColumnsAreSkippedUntilIncluded(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "lob_dm";
        seedLobMysql(table);
        seedLobDm(dmUrl, table);

        assertEquals(0, execute(dmUrl, table), "两端相同，开关关着：" + reportText());
        assertEquals(0, execute(dmUrl, table, "--include-lob"), "两端相同，开关打开：" + reportText());

        try (Connection conn = dmConnection(dmUrl); PreparedStatement ps = conn.prepareStatement(
                "UPDATE \"" + table + "\" SET \"data\" = ?, \"note\" = ? WHERE \"id\" = 2")) {
            ps.setBytes(1, new byte[]{(byte) 0xFF, (byte) 0xFE});
            ps.setString(2, "changed");
            assertEquals(1, ps.executeUpdate(), "应恰好改动一行");
        }
        assertEquals(0, execute(dmUrl, table), "只在大对象列上有差异，开关关着：" + reportText());
        assertEquals(1, execute(dmUrl, table, "--include-lob"), reportText());
        String md = reportText();
        assertTrue(md.contains("| MISMATCH | 2 | data | 0a0b | fffe |"), md);
        assertTrue(md.contains("| MISMATCH | 2 | note | text-2 | changed |"), md);

        // 反向：达梦是源端，明细里的源值与目标值对调（源端是改过的那一侧）
        assertEquals(0, executeReverse(dmUrl, table), "反向，开关关着：" + reportText());
        assertEquals(1, executeReverse(dmUrl, table, "--include-lob"), reportText());
        md = reportText();
        assertTrue(md.contains("| MISMATCH | 2 | data | fffe | 0a0b |"), md);
        assertTrue(md.contains("| MISMATCH | 2 | note | changed | text-2 |"), md);
    }

    /**
     * 场景 9：两端的列类型不同——MySQL 是 VARCHAR、达梦是 CLOB（长字段迁移时常见的映射）。
     * 比对按源端的列定义算，这一列不是大对象、参与比对：达梦取回的 LOB 对象要先取成内容再比，两端相同应判一致，
     * 与大对象开关无关。
     */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void damengLobObjectIsReadAsContentWhenTheComparedColumnIsNotALob(String dmUrl, String caseSensitive)
            throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "varchar_vs_clob";
        this.dmUrl = dmUrl;
        dmTables.add(table);
        try (Connection conn = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + table);
            st.execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, v VARCHAR(500))");
            st.execute("INSERT INTO " + table + " VALUES (1, 'same text'), (2, NULL)");
        }
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS \"" + table + "\"");
            st.execute("CREATE TABLE \"" + table + "\" (\"id\" BIGINT PRIMARY KEY, \"v\" CLOB)");
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO \"" + table + "\" VALUES (?, ?)")) {
                ps.setInt(1, 1);
                ps.setString(2, "same text");
                ps.executeUpdate();
                ps.setInt(1, 2);
                ps.setNull(2, Types.CLOB);
                ps.executeUpdate();
            }
        }

        assertEquals(0, execute(dmUrl, table), reportText());
        assertEquals(0, execute(dmUrl, table, "--include-lob"), reportText());
    }

    /**
     * 场景 10：CHAR(10) 列。达梦取回的是定长补空格的串，MySQL 取出时去掉了尾部空格；比较时去掉尾部的空格，两端才对得上。
     * 两端数据相同应判一致（正向、反向都是）；尾部空格之外的差别照常报：达梦侧改了一行后判不一致，明细定位到这一列。
     * VARCHAR 的尾部空格有意义，不去掉，所以同一行里 VARCHAR 只差一个尾部空格也会报出来。
     */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void charColumnsCompareIgnoringTrailingSpaces(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "char_dm";
        createMysqlTable(table, "id BIGINT PRIMARY KEY, code CHAR(10), name VARCHAR(10)");
        execMysql("INSERT INTO " + table + " VALUES (1, 'ab', 'same'), (2, 'a  b', 'same '), (3, 'ab\t', NULL)");
        createDmTable(dmUrl, table, "\"id\" BIGINT PRIMARY KEY, \"code\" CHAR(10), \"name\" VARCHAR(10)");
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES (1, 'ab', 'same')");
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES (2, 'a  b', 'same ')");
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES (3, 'ab\t', NULL)");

        // 先确认两端驱动取回的原值确实不同，否则这个用例证明不了去空格
        try (Connection mysql = mysqlConnection(); Connection dm = dmConnection(dmUrl)) {
            assertEquals("ab", firstRowValue(mysql, MYSQL.getJdbcUrl(), table, "code"), "MySQL 取回的 CHAR 值");
            assertEquals("ab        ", firstRowValue(dm, dmUrl, table, "code"), "达梦取回的 CHAR 值");
        }

        String consistent = "| " + table + " | 一致 | 3 | 3 | 0 | 0 |";
        assertEquals(0, execute(dmUrl, table), reportText());
        assertTrue(reportText().contains(consistent), reportText());
        assertEquals(0, executeReverse(dmUrl, table), reportText());
        assertTrue(reportText().contains(consistent), reportText());

        // 达梦侧第 2 行：CHAR 列中间的空格数不同（a  b → a b），VARCHAR 列去掉尾部空格
        assertEquals(1, execDm(dmUrl, "UPDATE \"" + table + "\" SET \"code\" = 'a b', \"name\" = 'same' WHERE \"id\" = 2"),
                "应恰好改动一行");

        assertEquals(1, execute(dmUrl, table), reportText());
        assertTrue(reportText().contains("| " + table + " | 不一致 | 3 | 3 | 1 | 1 |"), reportText());
        assertTrue(reportText().contains("| MISMATCH | 2 | code | a  b | a b |\n"), reportText());
        assertTrue(reportText().contains("| MISMATCH | 2 | name | same  | same |\n"), reportText());

        // 反向：达梦是源端，明细里的源值与目标值对调
        assertEquals(1, executeReverse(dmUrl, table), reportText());
        assertTrue(reportText().contains("| MISMATCH | 2 | code | a b | a  b |\n"), reportText());
        assertTrue(reportText().contains("| MISMATCH | 2 | name | same | same  |\n"), reportText());
    }

    /**
     * 场景 10b（已知局限，见 README「已知局限」）：是否按 CHAR 处理看源端的列定义。源端是 VARCHAR、目标端是 CHAR 的列，
     * 源端的值不去尾部空格，目标端取回的是补位的串，两端数据相同也会报不一致。这里锁定这个行为；
     * 以后若改成两端任一为 CHAR 就去尾部空格，这个用例会失败，README 那条局限要同步改。
     */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void varcharSourceColumnAgainstDamengCharColumnIsStillReportedAsDifferent(String dmUrl, String caseSensitive)
            throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "varchar_to_char";
        createMysqlTable(table, "id BIGINT PRIMARY KEY, code VARCHAR(10)");
        execMysql("INSERT INTO " + table + " VALUES (1, 'ab')");
        createDmTable(dmUrl, table, "\"id\" BIGINT PRIMARY KEY, \"code\" CHAR(10)");
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES (1, 'ab')");

        assertEquals(1, execute(dmUrl, table), reportText());
        assertTrue(reportText().contains("| MISMATCH | 1 | code | ab | ab         |\n"), reportText());
    }

    /**
     * 场景 11：CHAR(10) 主键。行按主键配对，配对键是规范化后的主键值：不去掉尾部空格时两端的键对不上，
     * 所有行都会被报成「仅源端有」加「仅目标端有」。两端数据相同应判一致（正向、反向都是）；达梦侧改一行后恰好报这一行。
     * 分块大小取 2，让 CHAR 主键也走一遍跨块的翻页与按主键范围取数。
     */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void charPrimaryKeyRowsArePaired(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "char_pk_dm";
        createMysqlTable(table, "code CHAR(10) PRIMARY KEY, v VARCHAR(20)");
        execMysql("INSERT INTO " + table + " VALUES ('ab', 'a'), ('c', NULL), ('ab z', 'tail'), ('a  b', 'x')");
        createDmTable(dmUrl, table, "\"code\" CHAR(10) PRIMARY KEY, \"v\" VARCHAR(20)");
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES ('ab', 'a')");
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES ('c', NULL)");
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES ('ab z', 'tail')");
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES ('a  b', 'x')");

        String consistent = "| " + table + " | 一致 | 4 | 4 | 0 | 0 |";
        assertEquals(0, execute(dmUrl, table, "--chunk-size", "2"), reportText());
        assertTrue(reportText().contains(consistent), reportText());
        assertEquals(0, executeReverse(dmUrl, table, "--chunk-size", "2"), reportText());
        assertTrue(reportText().contains(consistent), reportText());

        assertEquals(1, execDm(dmUrl, "UPDATE \"" + table + "\" SET \"v\" = 'changed' WHERE \"code\" = 'ab'"),
                "应恰好改动一行");

        assertEquals(1, execute(dmUrl, table, "--chunk-size", "2"), reportText());
        assertTrue(reportText().contains("| " + table + " | 不一致 | 4 | 4 | 1 | 1 |"), reportText());
        assertTrue(reportText().contains("| MISMATCH | ab | v | a | changed |\n"), reportText());
        // 反向：达梦是源端
        assertEquals(1, executeReverse(dmUrl, table, "--chunk-size", "2"), reportText());
        assertTrue(reportText().contains("| MISMATCH | ab | v | changed | a |\n"), reportText());
    }

    /**
     * 场景 12：BINARY(8) 与 VARBINARY(8) 列。实测两端取回的 BINARY(8) 都是右侧补 0x00 的定长字节（MySQL 驱动并不会去掉
     * 尾部的 0x00），VARBINARY 不补位，所以这两种类型不需要像 CHAR 那样处理。两端数据相同应判一致；
     * 达梦侧改了这一列后判不一致，明细以十六进制显示。
     */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void binaryColumnsArePaddedOnBothSides(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        String table = "binary_dm";
        createMysqlTable(table, "id BIGINT PRIMARY KEY, b8 BINARY(8), vb VARBINARY(8)");
        execMysql("INSERT INTO " + table + " VALUES (1, X'4142', X'4142'), (2, X'414200', X'414200'), (3, NULL, NULL)");
        createDmTable(dmUrl, table, "\"id\" BIGINT PRIMARY KEY, \"b8\" BINARY(8), \"vb\" VARBINARY(8)");
        // 字节用参数写入：达梦把字面量 X'..' 按整数转换后再存，不能代表真实存入的字节
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES (?, ?, ?)", 1L, new byte[]{0x41, 0x42}, new byte[]{0x41, 0x42});
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES (?, ?, ?)", 2L, new byte[]{0x41, 0x42, 0}, new byte[]{0x41, 0x42, 0});
        execDm(dmUrl, "INSERT INTO \"" + table + "\" VALUES (3, NULL, NULL)");

        // 先确认两端取回的原值都是补位的定长字节
        try (Connection mysql = mysqlConnection(); Connection dm = dmConnection(dmUrl)) {
            assertArrayEquals(new byte[]{0x41, 0x42, 0, 0, 0, 0, 0, 0},
                    (byte[]) firstRowValue(mysql, MYSQL.getJdbcUrl(), table, "b8"), "MySQL 取回的 BINARY(8) 值");
            assertArrayEquals(new byte[]{0x41, 0x42, 0, 0, 0, 0, 0, 0},
                    (byte[]) firstRowValue(dm, dmUrl, table, "b8"), "达梦取回的 BINARY(8) 值");
        }

        String consistent = "| " + table + " | 一致 | 3 | 3 | 0 | 0 |";
        assertEquals(0, execute(dmUrl, table), reportText());
        assertTrue(reportText().contains(consistent), reportText());
        assertEquals(0, executeReverse(dmUrl, table), reportText());
        assertTrue(reportText().contains(consistent), reportText());

        assertEquals(1, execDm(dmUrl, "UPDATE \"" + table + "\" SET \"b8\" = ?, \"vb\" = ? WHERE \"id\" = 1",
                new byte[]{0x41, 0x43}, new byte[]{0x41, 0x43}), "应恰好改动一行");

        assertEquals(1, execute(dmUrl, table), reportText());
        assertTrue(reportText().contains("| MISMATCH | 1 | b8 | 4142000000000000 | 4143000000000000 |\n"), reportText());
        assertTrue(reportText().contains("| MISMATCH | 1 | vb | 4142 | 4143 |\n"), reportText());
        // 反向：达梦是源端
        assertEquals(1, executeReverse(dmUrl, table), reportText());
        assertTrue(reportText().contains("| MISMATCH | 1 | b8 | 4143000000000000 | 4142000000000000 |\n"), reportText());
        assertTrue(reportText().contains("| MISMATCH | 1 | vb | 4143 | 4142 |\n"), reportText());
    }

    /**
     * 场景 13：表名里的下划线。JDBC 元数据按表名取列时 _ 是通配符，查 a_1 的列时 aX1 的列也一起返回；
     * 并进来的列在 a_1 里不存在，以前这张表被标为失败（无效的列名）。比对 a_1 应为一致。
     */
    @ParameterizedTest(name = "[{index}] dm={0} caseSensitive={1}")
    @MethodSource("dmInstances")
    void columnsOfSiblingTablesAreNotMerged(String dmUrl, String caseSensitive) throws Exception {
        assertCaseSensitiveMode(dmUrl, caseSensitive);
        createMysqlTable("a_1", "id BIGINT PRIMARY KEY, c1 VARCHAR(20)");
        createMysqlTable("aX1", "id BIGINT PRIMARY KEY, c2 VARCHAR(20)");
        execMysql("INSERT INTO a_1 VALUES (1, 'x'), (2, 'y')");
        execMysql("INSERT INTO aX1 VALUES (1, 'x')");
        createDmTable(dmUrl, "a_1", "\"id\" BIGINT PRIMARY KEY, \"c1\" VARCHAR(20)");
        createDmTable(dmUrl, "aX1", "\"id\" BIGINT PRIMARY KEY, \"c2\" VARCHAR(20)");
        execDm(dmUrl, "INSERT INTO \"a_1\" VALUES (1, 'x')");
        execDm(dmUrl, "INSERT INTO \"a_1\" VALUES (2, 'y')");
        execDm(dmUrl, "INSERT INTO \"aX1\" VALUES (1, 'x')");

        assertEquals(0, execute(dmUrl, "a_1"), reportText());
        assertTrue(reportText().contains("| a_1 | 一致 | 2 | 2 | 0 | 0 |"), reportText());
    }

    /**
     * 达梦驱动不接受「用户名/密码@主机」写法的连接地址：斜杠前的部分被当成主机名（这里按主机名 SYSDBA 去解析）。
     * 所以遮盖连接地址里的密码时不需要处理这种写法。驱动若在升级后开始接受它，这里会失败，提醒把这种写法也遮掉。
     */
    @Test
    void damengRejectsUserPasswordHostUrlForm() {
        SQLException e = assertThrows(SQLException.class,
                () -> DriverManager.getConnection("jdbc:dm://SYSDBA/SYSDBA@localhost:5236", DM_USER, DM_PASS));

        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertInstanceOf(UnknownHostException.class, root, e.toString());
        assertEquals("SYSDBA", root.getMessage(), e.toString());
    }

    /**
     * 比对规格取源端（MySQL）元数据，达梦一侧按同一份 sqlType 规范化。
     * 断言金额=DECIMAL、时间=TIMESTAMP 且都不是 LOB；两端首行逐列规范化结果相同（即达梦取回类型被正确路由）。
     */
    private void assertTypesRouteAlike(String dmUrl, String table) throws Exception {
        Dialect mysqlDialect = Dialects.of(MYSQL.getJdbcUrl());
        Dialect dmDialect = Dialects.of(dmUrl);
        try (Connection mysql = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Connection dm = dmConnection(dmUrl)) {
            // 两端各加载自己的规格：规范化用的列定义取源端（MySQL），达梦一侧取首行时用达梦自己的规格生成 SQL
            TableSpec spec = new MetaLoader().loadTable(mysql, table).orElseThrow();
            TableSpec dmSpec = new MetaLoader().loadTable(dm, table).orElseThrow();
            ColumnSpec amount = column(spec, "amount");
            ColumnSpec createdAt = column(spec, "created_at");
            assertEquals(Types.DECIMAL, amount.sqlType(), "金额列的 JDBC 类型");
            assertEquals(Types.TIMESTAMP, createdAt.sqlType(), "时间列的 JDBC 类型");
            assertFalse(amount.isLob() || createdAt.isLob(), "金额/时间列不应按 LOB 跳过");

            List<Object> fromMysql = firstRow(mysql, mysqlDialect, spec);
            List<Object> fromDm = firstRow(dm, dmDialect, dmSpec);
            ValueNormalizer normalizer = new ValueNormalizer();
            for (int i = 0; i < spec.columns().size(); i++) {
                ColumnSpec col = spec.columns().get(i);
                String expected = normalizer.normalize(fromMysql.get(i), col, NormalizeOptions.DEFAULT);
                String actual = normalizer.normalize(fromDm.get(i), col, NormalizeOptions.DEFAULT);
                assertEquals(expected, actual, "列 " + col.name() + " 两端规范化结果");
                assertNotEquals("lob:skipped", actual, "列 " + col.name() + " 不应被跳过");
            }
            // 达梦驱动取回类型：DECIMAL → BigDecimal；TIMESTAMP → java.sql.Timestamp（驱动子类同样满足）
            assertInstanceOf(BigDecimal.class, fromDm.get(spec.columns().indexOf(amount)), "达梦金额列取回类型");
            assertInstanceOf(Timestamp.class, fromDm.get(spec.columns().indexOf(createdAt)), "达梦时间列取回类型");
        }
    }

    /** 跑一次 CLI，断言退出码 1、报告标不一致且至少一个块摘要不同，返回「不一致块」数。 */
    private long assertMismatch(String dmUrl, String table) throws Exception {
        Path report = outDir.resolve("report.md");
        Files.deleteIfExists(report); // 同一用例内的上一次报告不能冒充本次结果
        int exit = execute(dmUrl, table);

        assertEquals(1, exit);
        String md = Files.readString(report);
        assertTrue(md.contains("| " + table + " | 不一致 | " + ROWS + " | " + ROWS + " |"), md);
        long chunks = mismatchedChunks(md, table);
        assertTrue(chunks > 0, "至少一个块摘要应不一致：" + md);
        return chunks;
    }

    private int execute(String dmUrl, String table, String... extraOptions) {
        List<String> args = new ArrayList<>(List.of(
                "--source-url", MYSQL.getJdbcUrl(),
                "--source-user", MYSQL.getUsername(),
                "--source-pass", MYSQL.getPassword(),
                "--target-url", dmUrl,
                "--target-user", DM_USER,
                "--target-pass", DM_PASS,
                "-t", table,
                "--out", outDir.toString()));
        args.addAll(List.of(extraOptions));
        return CliMain.execute(args.toArray(String[]::new));
    }

    /** 反方向：源端达梦、目标端 MySQL。extraOptions 追加在末尾（如 --include-lob）。 */
    private int executeReverse(String dmUrl, String table, String... extraOptions) {
        List<String> args = new ArrayList<>(List.of(
                "--source-url", dmUrl,
                "--source-user", DM_USER,
                "--source-pass", DM_PASS,
                "--target-url", MYSQL.getJdbcUrl(),
                "--target-user", MYSQL.getUsername(),
                "--target-pass", MYSQL.getPassword(),
                "-t", table,
                "--out", outDir.toString()));
        args.addAll(List.of(extraOptions));
        return CliMain.execute(args.toArray(String[]::new));
    }

    /** 这一次运行的 Markdown 报告；没有生成时返回一句说明（随断言消息输出，便于看出表为什么失败）。 */
    private String reportText() throws Exception {
        Path report = outDir.resolve("report.md");
        return Files.exists(report) ? Files.readString(report) : "<未生成报告>";
    }

    private static Connection mysqlConnection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    /** MySQL 一侧建表（标识符不加引号，存成小写）。 */
    private static void createMysqlTable(String table, String columnDefinitions) throws SQLException {
        try (Connection conn = mysqlConnection(); Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + table);
            st.execute("CREATE TABLE " + table + " (" + columnDefinitions + ")");
        }
    }

    /** 在 MySQL 一侧执行一条写语句，返回影响的行数。 */
    private static int execMysql(String sql) throws SQLException {
        try (Connection conn = mysqlConnection(); Statement st = conn.createStatement()) {
            return st.executeUpdate(sql);
        }
    }

    /**
     * 达梦一侧建表：表名加引号，清理时同样加引号；标识符由调用方加引号，列名存成小写，与 MySQL 一侧一致。
     */
    private void createDmTable(String dmUrl, String table, String columnDefinitions) throws SQLException {
        this.dmUrl = dmUrl;
        dmTables.add(table);
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS \"" + table + "\"");
            st.execute("CREATE TABLE \"" + table + "\" (" + columnDefinitions + ")");
        }
    }

    /** 在达梦一侧执行一条写语句，返回影响的行数。 */
    private static int execDm(String dmUrl, String sql) throws SQLException {
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement()) {
            return st.executeUpdate(sql);
        }
    }

    /** 在达梦一侧执行一条带参数的写语句（参数按给出的顺序绑定），返回影响的行数。 */
    private static int execDm(String dmUrl, String sql, Object... params) throws SQLException {
        try (Connection conn = dmConnection(dmUrl); PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            return ps.executeUpdate();
        }
    }

    /** 取比对首行里某一列的原值，不经规范化；SQL 走方言 SPI，即真实比对用的那条。 */
    private static Object firstRowValue(Connection conn, String url, String table, String name) throws SQLException {
        TableSpec spec = new MetaLoader().loadTable(conn, table).orElseThrow();
        return firstRow(conn, Dialects.of(url), spec).get(spec.columns().indexOf(column(spec, name)));
    }

    /** MySQL 一侧造一张含大对象列的表（3 行）：data 是 BLOB，note 是 TEXT。 */
    private static void seedLobMysql(String table) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + table);
            st.execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, data BLOB, note TEXT)");
            st.execute("INSERT INTO " + table + " VALUES (1, X'010203', 'text-1'), (2, X'0A0B', 'text-2'), (3, NULL, NULL)");
        }
    }

    /**
     * 达梦一侧造同名同数据的表：标识符加引号，列名存成小写，与 MySQL 一侧一致；data 是 BLOB，note 是 CLOB。
     * 达梦驱动在 prepare 时就解析表名，插入语句必须在建表之后再准备。
     */
    private void seedLobDm(String dmUrl, String table) throws Exception {
        this.dmUrl = dmUrl;
        dmTables.add(table);
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS \"" + table + "\"");
            st.execute("CREATE TABLE \"" + table + "\" (\"id\" BIGINT PRIMARY KEY, \"data\" BLOB, \"note\" CLOB)");
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO \"" + table + "\" VALUES (?, ?, ?)")) {
                insertLobRow(ps, 1, new byte[]{1, 2, 3}, "text-1");
                insertLobRow(ps, 2, new byte[]{0x0A, 0x0B}, "text-2");
                insertLobRow(ps, 3, null, null);
            }
        }
    }

    private static void insertLobRow(PreparedStatement ps, int id, byte[] data, String note) throws SQLException {
        ps.setInt(1, id);
        if (data == null) {
            ps.setNull(2, Types.BLOB);
        } else {
            ps.setBytes(2, data);
        }
        if (note == null) {
            ps.setNull(3, Types.CLOB);
        } else {
            ps.setString(3, note);
        }
        ps.executeUpdate();
    }

    private static void seedMysql(String table, double diffRate) throws Exception {
        try (Connection conn = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            DemoDataGenerator.seed(conn, table, ROWS, diffRate);
        }
    }

    private void seedDm(String dmUrl, String table, double diffRate) throws Exception {
        this.dmUrl = dmUrl;
        if (!dmTables.contains(table)) {
            dmTables.add(table);
        }
        try (Connection conn = dmConnection(dmUrl)) {
            DemoDataGenerator.seed(conn, table, ROWS, diffRate);
        }
    }

    /**
     * 达梦一侧用不带引号的 SQL 建表并插入（大小写敏感实例上标识符存成大写）。
     * 数据从 MySQL 一侧逐行照搬（金额、时间按原类型写入），保证两端相同。
     */
    private void copyMysqlRowsToUnquotedDmTable(String dmUrl, String table) throws Exception {
        this.dmUrl = dmUrl;
        dmUnquotedTables.add(table);
        String columns = "ID, CUSTOMER, AMOUNT, STATUS, CREATED_AT";
        try (Connection dm = dmConnection(dmUrl); Statement st = dm.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + table);
            st.execute("CREATE TABLE " + table + " (ID BIGINT PRIMARY KEY, CUSTOMER VARCHAR(100),"
                    + " AMOUNT DECIMAL(12,2), STATUS VARCHAR(20), CREATED_AT TIMESTAMP)");
            // 达梦驱动在 prepare 时就解析表名，插入语句必须在建表之后再准备
            try (Connection mysql = DriverManager.getConnection(
                    MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
                 Statement query = mysql.createStatement();
                 ResultSet rs = query.executeQuery("SELECT " + columns + " FROM " + table);
                 PreparedStatement ps = dm.prepareStatement(
                         "INSERT INTO " + table + " (" + columns + ") VALUES (?,?,?,?,?)")) {
                int pending = 0;
                while (rs.next()) {
                    ps.setLong(1, rs.getLong(1));
                    ps.setString(2, rs.getString(2));
                    ps.setBigDecimal(3, rs.getBigDecimal(3));
                    ps.setString(4, rs.getString(4));
                    ps.setTimestamp(5, rs.getTimestamp(5));
                    ps.addBatch();
                    if (++pending % 5000 == 0) {
                        ps.executeBatch();
                    }
                }
                ps.executeBatch();
            }
        }
    }

    /** 达梦实例是常驻开发库而非一次性容器：本次调用造的表用完即删，残留数据会掩盖后续运行的方言问题。 */
    @AfterEach
    void dropDmTables() throws SQLException {
        if (dmUrl == null) {
            return;
        }
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement()) {
            for (String table : dmTables) {
                st.execute("DROP TABLE IF EXISTS \"" + table + "\"");
            }
            // 不带引号建的表在大小写敏感实例上存成大写，加引号的小写名字删不掉它，必须同样不带引号
            for (String table : dmUnquotedTables) {
                st.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private static Connection dmConnection(String url) throws SQLException {
        return DriverManager.getConnection(url, DM_USER, DM_PASS);
    }

    /**
     * 核对达梦实例的大写敏感模式与预期一致：系统函数 CASE_SENSITIVE() 返回 "0"（不敏感）或 "1"（敏感）。
     * 实例若被重建成另一种模式，后面的用例照样会通过，所以每个用例开头先做这道检查。
     */
    private static void assertCaseSensitiveMode(String dmUrl, String expected) throws SQLException {
        String actual;
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT CASE_SENSITIVE()")) {
            rs.next();
            actual = rs.getString(1).trim();
        }
        assertEquals(expected, actual, "达梦实例 " + dmUrl + " 的大写敏感模式与预期不符");
    }

    /** 在达梦侧按主键改一行，并断言恰好改动这一行（防止改动落空让后续断言失真）。 */
    private static void updateDm(String dmUrl, String sql, long id) throws SQLException {
        try (Connection conn = dmConnection(dmUrl); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            assertEquals(1, ps.executeUpdate(), "应恰好改动一行：" + sql);
        }
    }

    private static long queryLong(String dmUrl, String sql) throws SQLException {
        try (Connection conn = dmConnection(dmUrl); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** 取比对首行（主键最小的一行）的全列原值，SQL 走方言 SPI，即真实比对用的那条。 */
    private static List<Object> firstRow(Connection conn, Dialect dialect, TableSpec spec) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(dialect.firstPageSql(spec, 1));
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            List<Object> values = new ArrayList<>();
            for (int i = 1; i <= spec.columns().size(); i++) {
                values.add(rs.getObject(i));
            }
            return values;
        }
    }

    private static ColumnSpec column(TableSpec spec, String name) {
        return spec.columns().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }

    /** 报告表级汇总某行的「不一致块」列（列序：表 | 状态 | 源行数 | 目标行数 | 不一致块 | 差异行数）。 */
    private static long mismatchedChunks(String md, String table) {
        String row = md.lines().filter(l -> l.startsWith("| " + table + " |")).findFirst().orElseThrow();
        return Long.parseLong(row.split("\\|")[5].trim());
    }
}
