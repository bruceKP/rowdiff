package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** orderByOrdinal 纯函数单测：乱序输入 → ORDINAL_POSITION 升序输出，不改变入参。 */
class MetaLoaderOrderByOrdinalTest {

    @Test
    void sortsByOrdinalAscending() {
        ColumnSpec c1 = new ColumnSpec("id", Types.BIGINT, "bigint", 1);
        ColumnSpec c2 = new ColumnSpec("name", Types.VARCHAR, "varchar", 3);
        ColumnSpec c3 = new ColumnSpec("age", Types.INTEGER, "int", 2);
        List<ColumnSpec> sorted = MetaLoader.orderByOrdinal(List.of(c3, c1, c2));
        assertEquals(List.of("id", "age", "name"), sorted.stream().map(ColumnSpec::name).toList());
        assertEquals(3, sorted.size());
    }

    @Test
    void emptyAndSingleColumnPassThrough() {
        assertTrue(MetaLoader.orderByOrdinal(List.of()).isEmpty());
        ColumnSpec c1 = new ColumnSpec("id", Types.BIGINT, "bigint", 1);
        assertEquals(List.of(c1), MetaLoader.orderByOrdinal(List.of(c1)));
    }

    @Test
    void doesNotMutateInput() {
        ColumnSpec c1 = new ColumnSpec("id", Types.BIGINT, "bigint", 1);
        ColumnSpec c2 = new ColumnSpec("name", Types.VARCHAR, "varchar", 3);
        List<ColumnSpec> input = new ArrayList<>(List.of(c2, c1));
        MetaLoader.orderByOrdinal(input);
        assertEquals(List.of(c2, c1), input);
    }
}