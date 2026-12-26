package io.github.brucekp.rowdiff.dialect;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.TableSpec;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DmDialectTest {

    private final Dialect dialect = new DmDialect();

    private TableSpec orders() {
        ColumnSpec pk = new ColumnSpec("id", Types.BIGINT, "bigint", 0);
        ColumnSpec c2 = new ColumnSpec("customer", Types.VARCHAR, "varchar", 1);
        return new TableSpec("orders", pk, List.of(pk, c2), 0);
    }

    @Test
    void quotesWithDoubleQuotes() {
        assertEquals("\"orders\"", dialect.quote("orders"));
    }

    @Test
    void quoteDoublesEmbeddedDoubleQuotes() {
        assertEquals("\"a\"\"b\"", dialect.quote("a\"b"));
    }

    @Test
    void keysetSqlUsesDoubleQuotesAndLimit() {
        String sql = dialect.keysetPageSql(orders(), 5000);
        assertEquals("SELECT \"id\",\"customer\" FROM \"orders\" WHERE \"id\" > ? ORDER BY \"id\" ASC LIMIT 5000", sql);
    }

    @Test
    void firstPageSqlUsesDoubleQuotesAndOmitsWhere() {
        String sql = dialect.firstPageSql(orders(), 5000);
        assertEquals("SELECT \"id\",\"customer\" FROM \"orders\" ORDER BY \"id\" ASC LIMIT 5000", sql);
    }

    @Test
    void boundedSqlUsesDoubleQuotesAndBothBounds() {
        // 沿用 MySQL 方言的实现，只换成双引号引用
        assertEquals("SELECT \"id\",\"customer\" FROM \"orders\" WHERE \"id\" > ? AND \"id\" <= ? ORDER BY \"id\" ASC LIMIT 5000",
                dialect.boundedPageSql(orders(), 5000, true));
        assertEquals("SELECT \"id\",\"customer\" FROM \"orders\" WHERE \"id\" <= ? ORDER BY \"id\" ASC LIMIT 5000",
                dialect.boundedPageSql(orders(), 5000, false));
    }

    @Test
    void countSql() {
        assertEquals("SELECT COUNT(*) FROM \"orders\"", dialect.countSql("orders"));
    }

    @Test
    void dmDialectPickedByUrl() {
        assertTrue(Dialects.of("jdbc:dm://localhost:5236") instanceof DmDialect);
    }

    /** 驱动类加载失败时给使用者的提示：达梦驱动不在 rowdiff.jar 里，提示要说明这一点并给出 -cp 的写法。 */
    @Test
    void missingDriverHintTellsHowToAddTheDamengDriver() {
        String hint = dialect.missingDriverHint();

        for (String part : List.of("不在 rowdiff.jar 里", "DmJdbcDriver18.jar", "rowdiff.jar", "-cp",
                "io.github.brucekp.rowdiff.CliMain", "README")) {
            assertTrue(hint.contains(part), "提示里应有「" + part + "」：" + hint);
        }
    }
}