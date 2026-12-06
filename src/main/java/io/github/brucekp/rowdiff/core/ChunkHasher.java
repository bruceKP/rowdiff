package io.github.brucekp.rowdiff.core;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;

/** 块摘要：按主键序把 64 位定长行哈希 hex 串续喂同一个 SHA-256（定长无需分隔符，spec §6.2）。 */
public final class ChunkHasher {

    public String digest(List<String> rowHashesInPkOrder) {
        var md = RowHasher.sha256();
        for (String rh : rowHashesInPkOrder) {
            md.update(rh.getBytes(StandardCharsets.US_ASCII));
        }
        return HexFormat.of().formatHex(md.digest());
    }
}