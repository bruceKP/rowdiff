package io.github.brucekp.rowdiff.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/** 块摘要：按主键序把 64 位定长行哈希 hex 串续喂同一个 SHA-256（定长无需分隔符，spec §6.2）。 */
public final class ChunkHasher {

    public String digest(List<String> rowHashesInPkOrder) {
        Updater updater = new Updater();
        for (String rh : rowHashesInPkOrder) {
            updater.update(rh);
        }
        return updater.digest();
    }

    /** 新建一个可分批喂入的摘要；分批喂与一次喂完的结果相同。 */
    public Updater updater() {
        return new Updater();
    }

    /**
     * 增量续喂的块摘要。调用方逐页取数时边取边喂，就不必把整块的行哈希都留在内存里
     * （目标端在一个主键范围内可能有很多页）。
     */
    public static final class Updater {

        private final MessageDigest md = RowHasher.sha256();

        private Updater() {}

        public void update(String rowHash) {
            md.update(rowHash.getBytes(StandardCharsets.US_ASCII));
        }

        public String digest() {
            return HexFormat.of().formatHex(md.digest());
        }
    }
}
