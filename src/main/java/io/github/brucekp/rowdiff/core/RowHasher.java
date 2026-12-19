package io.github.brucekp.rowdiff.core;

import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.NormalizeOptions;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * 行哈希：每列贡献一帧 `len:name:present(:hex(value))`，按列序续喂同一个 SHA-256。
 * 长度前缀取列名 UTF-8 字节数（bytes.length，兼容中文列名）；value 先经
 * {@link ValueNormalizer} 规范化再 hex 编码——hex 字符集不含 ':'，值无法吞掉
 * 后续帧的 `len:` 前缀，杜绝列拼接歧义；present 位区分 null 与 "null"
 * 字符串（spec §6.2 D1）。忽略名单里的列不入帧（与差异明细跳过忽略列的口径一致）。
 */
public final class RowHasher {

    private final ValueNormalizer normalizer = new ValueNormalizer();

    public String hash(List<ColumnSpec> cols, List<Object> values, NormalizeOptions opts) {
        MessageDigest md = sha256();
        for (int i = 0; i < cols.size(); i++) {
            ColumnSpec col = cols.get(i);
            if (opts.ignores(col.name())) continue;
            byte[] name = col.name().getBytes(StandardCharsets.UTF_8);
            md.update(String.valueOf(name.length).getBytes(StandardCharsets.US_ASCII));
            md.update((byte) ':');
            md.update(name);
            md.update((byte) ':');
            Object raw = values.get(i);
            if (raw == null) {
                md.update((byte) '0');
            } else {
                md.update((byte) '1');
                md.update((byte) ':');
                byte[] normalized = normalizer.normalize(raw, col, opts).getBytes(StandardCharsets.UTF_8);
                md.update(HexFormat.of().formatHex(normalized).getBytes(StandardCharsets.US_ASCII));
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}