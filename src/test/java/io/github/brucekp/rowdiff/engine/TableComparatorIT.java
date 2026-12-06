package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.demo.DemoDataGenerator;
import io.github.brucekp.rowdiff.dialect.Dialects;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Set;

import static io.github.brucekp.rowdiff.engine.Support.CompareOptions;
import static io.github.brucekp.rowdiff.engine.Support.TableResult;
import static io.github.brucekp.rowdiff.engine.Support.TableStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** L1 行数 + L2 keyset 分块哈希闭环：双 MySQL 容器，同种子造数、按注入率制造差异。 */
@Testcontainers
class TableComparatorIT {

    static final long ROWS = 10_000;
    static final String TABLE = "orders";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withUsername("rowdiff")
            .withPassword("rowdiff")
            .withDatabaseName("demo");

    // 单库双用户不可行时用两个容器同 schema——Testcontainers MySQL 用两个容器最省事
    @Container
    static final MySQLContainer<?> MYSQL2 = new MySQLContainer<>("mysql:8.0")
            .withUsername("rowdiff")
            .withPassword("rowdiff")
            .withDatabaseName("demo");

    @Test
    void identicalTablesReportConsistent() throws Exception {
        TableResult result = runCompare(0.0);
        assertEquals(TABLE, result.table());
        assertEquals(TableStatus.CONSISTENT, result.status());
        assertEquals(ROWS, result.sourceRows());
        assertEquals(ROWS, result.targetRows());
        assertEquals(0, result.mismatchedChunks());
        assertTrue(result.elapsedMillis() >= 0);
    }

    @Test
    void injectedDiffReportsMismatch() throws Exception {
        TableResult result = runCompare(0.001);
        assertEquals(TABLE, result.table());
        assertEquals(TableStatus.MISMATCH, result.status());
        assertEquals(ROWS, result.sourceRows());
        assertEquals(ROWS, result.targetRows());
        assertTrue(result.mismatchedChunks() > 0,
                "0.1% 注入率、行数相等时，块摘要应至少有一块不一致");
    }

    /** 两端同种子造数（目标端按 diffRate 注入差异），加载源端规格后跑 L1+L2。 */
    private TableResult runCompare(double diffRate) throws Exception {
        try (Connection source = conn(MYSQL); Connection target = conn(MYSQL2)) {
            DemoDataGenerator.seed(source, TABLE, ROWS, 0.0);
            DemoDataGenerator.seed(target, TABLE, ROWS, diffRate);
            var spec = new MetaLoader()
                    .load(source, Dialects.of(MYSQL.getJdbcUrl()), Set.of(TABLE))
                    .get(TABLE);
            return new TableComparator(5000)
                    .compare(spec, Dialects.of(MYSQL.getJdbcUrl()), source,
                            Dialects.of(MYSQL2.getJdbcUrl()), target,
                            CompareOptions.DEFAULT, ProgressSink.noop(), null);
        }
    }

    private Connection conn(MySQLContainer<?> c) throws SQLException {
        return DriverManager.getConnection(c.getJdbcUrl(), c.getUsername(), c.getPassword());
    }
}