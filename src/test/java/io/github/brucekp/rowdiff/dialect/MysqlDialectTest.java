package io.github.brucekp.rowdiff.dialect;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.TableSpec;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MysqlDialectTest {

    private final Dialect dialect = new MysqlDialect();

    private TableSpec orders() {
        ColumnSpec pk = new ColumnSpec("id", Types.BIGINT, "bigint", 0);
        ColumnSpec c2 = new ColumnSpec("customer", Types.VARCHAR, "varchar", 1);
        return new TableSpec("orders", pk, List.of(pk, c2), 0);
    }

    @Test
    void quotesWithBackticks() {
        assertEquals("`orders`", dialect.quote("orders"));
    }

    @Test
    void quoteDoublesEmbeddedBackticks() {
        assertEquals("`a``b`", dialect.quote("a`b"));
    }

    @Test
    void keysetSqlUsesColumnListAndLimitWithoutOffset() {
        String sql = dialect.keysetPageSql(orders(), 5000);
        assertEquals("SELECT `id`,`customer` FROM `orders` WHERE `id` > ? ORDER BY `id` ASC LIMIT 5000", sql);
    }

    @Test
    void firstPageSqlOmitsWhereAndKeepsLimit() {
        String sql = dialect.firstPageSql(orders(), 5000);
        assertEquals("SELECT `id`,`customer` FROM `orders` ORDER BY `id` ASC LIMIT 5000", sql);
    }

    @Test
    void boundedSqlWithLowerBoundHasLowerAndUpperBound() {
        // 后面的块：主键大于下限且不大于上限，两个参数依次是下限、上限
        String sql = dialect.boundedPageSql(orders(), 5000, true);
        assertEquals("SELECT `id`,`customer` FROM `orders` WHERE `id` > ? AND `id` <= ? ORDER BY `id` ASC LIMIT 5000", sql);
    }

    @Test
    void boundedSqlWithoutLowerBoundHasOnlyUpperBound() {
        // 第一块没有下限（不能绑定 NULL），只有上限
        String sql = dialect.boundedPageSql(orders(), 5000, false);
        assertEquals("SELECT `id`,`customer` FROM `orders` WHERE `id` <= ? ORDER BY `id` ASC LIMIT 5000", sql);
    }

    @Test
    void countSql() {
        assertEquals("SELECT COUNT(*) FROM `orders`", dialect.countSql("orders"));
    }

    @Test
    void dialectsPickedByUrl() {
        assertTrue(Dialects.of("jdbc:mysql://localhost:3306/demo") instanceof MysqlDialect);
        assertTrue(Dialects.of("jdbc:dm://localhost:5236") instanceof DmDialect);
        assertThrows(IllegalArgumentException.class, () -> Dialects.of("jdbc:oracle:thin:@x")); // Oracle 方言未实现
    }
}