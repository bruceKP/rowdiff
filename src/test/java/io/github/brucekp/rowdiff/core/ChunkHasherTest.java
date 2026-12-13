package io.github.brucekp.rowdiff.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 块摘要的增量喂入与一次性喂入等价：TableComparator 逐页读取目标端数据时依赖这一点。 */
class ChunkHasherTest {

    @Test
    void incrementalUpdatesMatchOneShotDigest() {
        List<String> rowHashes = List.of("00", "11", "22", "33", "44");
        ChunkHasher chunkHasher = new ChunkHasher();

        ChunkHasher.Updater updater = chunkHasher.updater();
        updater.update("00");
        updater.update("11");
        updater.update("22");
        updater.update("33");
        updater.update("44");

        assertEquals(chunkHasher.digest(rowHashes), updater.digest());
    }

    @Test
    void digestOfNothingMatchesDigestOfEmptyList() {
        assertEquals(new ChunkHasher().digest(List.of()), new ChunkHasher().updater().digest());
    }
}
