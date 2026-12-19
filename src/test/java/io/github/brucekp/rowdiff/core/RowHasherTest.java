package io.github.brucekp.rowdiff.core;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import org.junit.jupiter.api.Test;

import java.sql.Types;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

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
    void valueCannotSwallowNextFramePrefix() {
        // 碰撞例（修复前 value 未 hex 可吞后续帧 len: 前缀）：
        // cols[(a)]+values["A2:nm1:"] 与 cols[(a,nm)]+values["A",""] 曾产生相同字节流
        String h1 = hasher.hash(List.of(new ColumnSpec("a", Types.VARCHAR, "varchar", 0)),
                List.of("A2:nm1:"), NormalizeOptions.DEFAULT);
        String h2 = hasher.hash(List.of(new ColumnSpec("a", Types.VARCHAR, "varchar", 0),
                                        new ColumnSpec("nm", Types.VARCHAR, "varchar", 1)),
                List.of("A", ""), NormalizeOptions.DEFAULT);
        assertNotEquals(h1, h2);
    }

    @Test
    void fixedDigestVector() {
        // 帧格式防漂移：帧 = len:name:present(:hex(value))，先喂 name 字节数/名，再喂 present 位与 value hex
        String h = hasher.hash(cols(), List.of("x", 1), NormalizeOptions.DEFAULT);
        assertEquals("e899a55255ea0dfcf6226319e3e9e7ef9293cf1452da080dfe21523a13cc52b4", h);
    }

    @Test
    void fixedDigestVectorForCjkColumnName() {
        // 列名 "价" 的 UTF-8 字节数为 3：锁定长度前缀按字节数而非字符数入帧，防中文列名格式漂移
        String h = hasher.hash(List.of(new ColumnSpec("价", Types.VARCHAR, "varchar", 0),
                                       new ColumnSpec("b", Types.INTEGER, "int", 1)),
                List.of("x", 1), NormalizeOptions.DEFAULT);
        assertEquals("be6e1b12cfdc1ae8be3471d1f33fbb91d4e47c95adc5de18384404ad0c3635db", h);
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

    /**
     * 忽略名单里的列不进行哈希：这一列两端取值不同，行哈希仍然相同。
     * 明细比对本来就跳过忽略列，哈希不跳过的话会出现「不一致块大于 0、差异行数等于 0」的报告。
     */
    @Test
    void ignoredColumnDoesNotAffectHash() {
        // 列名不区分大小写：名单里写大写，列名是小写
        NormalizeOptions ignoreB = new NormalizeOptions(3, Set.of("B"), false);

        assertEquals(hasher.hash(cols(), List.of("x", 1), ignoreB), hasher.hash(cols(), List.of("x", 2), ignoreB));
        // 不忽略时这一列的取值要参与哈希
        assertNotEquals(hasher.hash(cols(), List.of("x", 1), NormalizeOptions.DEFAULT),
                hasher.hash(cols(), List.of("x", 2), NormalizeOptions.DEFAULT));
    }
}