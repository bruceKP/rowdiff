package io.github.brucekp.rowdiff.core;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RowHasherTest {

    private final RowHasher hasher = new RowHasher();

    private static List<ColumnSpec> cols() {
        return List.of(new ColumnSpec("a", Types.VARCHAR, "varchar", 0),
                       new ColumnSpec("b", Types.INTEGER, "int", 1));
    }

    @Test
    void sameValuesSameHash() {
        String h1 = hasher.hash(cols(), List.of("x", 1), NormalizeOptions.DEFAULT);
        String h2 = hasher.hash(cols(), List.of("x", 1), NormalizeOptions.DEFAULT);
        assertEquals(h1, h2);
    }

    @Test
    void differentValueDifferentHash() {
        String h1 = hasher.hash(cols(), List.of("x", 1), NormalizeOptions.DEFAULT);
        String h2 = hasher.hash(cols(), List.of("y", 1), NormalizeOptions.DEFAULT);
        assertNotEquals(h1, h2);
    }

    @Test
    void nullDistinguishedFromStringNull() {
        // Arrays.asList rather than List.of: List.of forbids null elements（简报原文此处会在构造期抛 NPE）
        String hNull = hasher.hash(cols(), Arrays.asList(null, 1), NormalizeOptions.DEFAULT);
        String hText = hasher.hash(cols(), Arrays.asList("null", 1), NormalizeOptions.DEFAULT);
        assertNotEquals(hNull, hText);
    }

    @Test
    void columnOrderSignificant() {
        String h1 = hasher.hash(cols(), List.of("x", 1), NormalizeOptions.DEFAULT);
        String h2 = hasher.hash(List.of(new ColumnSpec("b", Types.INTEGER, "int", 1),
                                        new ColumnSpec("a", Types.VARCHAR, "varchar", 0)),
                                List.of(1, "x"), NormalizeOptions.DEFAULT);
        assertNotEquals(h1, h2);
    }

    @Test
    void chunkDigestOrderSignificant() {
        var ch = new ChunkHasher();
        String d1 = ch.digest(List.of(hasher.hash(cols(), List.of("a", 1), NormalizeOptions.DEFAULT),
                                      hasher.hash(cols(), List.of("b", 1), NormalizeOptions.DEFAULT)));
        String d2 = ch.digest(List.of(hasher.hash(cols(), List.of("b", 1), NormalizeOptions.DEFAULT),
                                      hasher.hash(cols(), List.of("a", 1), NormalizeOptions.DEFAULT)));
        assertNotEquals(d1, d2);
    }
}