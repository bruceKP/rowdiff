package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.core.ChunkHasher;
import io.github.brucekp.rowdiff.core.RowHasher;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.RowDiff;
import io.github.brucekp.rowdiff.model.TableSpec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

import static io.github.brucekp.rowdiff.engine.Support.CompareOptions;
import static io.github.brucekp.rowdiff.engine.Support.RowData;
import static io.github.brucekp.rowdiff.engine.Support.TableResult;
import static io.github.brucekp.rowdiff.engine.Support.TableStatus;

/**
 * L1 行数 + L2 keyset 分块哈希 + L3 差异块行级归并（spec §6.1）。失败隔离到本表（§6.5）。
 * keyset 起点两侧共用源端 lastPk 推进（WHERE pk &gt; ?，边界行不入下一块）。
 * L3 只在块摘要不一致时触发：差异行数全量累计，明细列表按 {@code maxDetail} 封顶（spec §7）。
 */
public final class TableComparator {

    private final int chunkSize;
    private final RowHasher rowHasher = new RowHasher();
    private final ChunkHasher chunkHasher = new ChunkHasher();
    private final RowDiffer rowDiffer = new RowDiffer();

    public TableComparator(int chunkSize) {
        this.chunkSize = chunkSize;
    }

    public TableResult compare(TableSpec spec, Dialect sourceDialect, Connection source,
                               Dialect targetDialect, Connection target,
                               CompareOptions opts, ProgressSink sink, Semaphore connLimit) {
        long started = System.currentTimeMillis();
        try {
            sink.began(spec.name());
            long sourceRows = count(source, sourceDialect, spec.name());
            long targetRows = count(target, targetDialect, spec.name());
            long chunks = 0;
            long mismatched = 0;
            long totalDiffRows = 0;
            List<RowDiff> details = new ArrayList<>();
            boolean detailsTruncated = false;
            Object lastPk = null;
            while (true) {
                List<RowData> src = fetchPage(source, sourceDialect, spec, lastPk, connLimit);
                if (src.isEmpty()) break;
                List<RowData> tgt = fetchPage(target, targetDialect, spec, lastPk, connLimit);
                String srcDigest = digest(spec, src, opts.normalize());
                String tgtDigest = digest(spec, tgt, opts.normalize());
                chunks++;
                if (!srcDigest.equals(tgtDigest)) {
                    mismatched++;
                    for (RowDiff diff : rowDiffer.diff(spec, src, tgt, opts.normalize())) {
                        totalDiffRows++;
                        // 截断只影响展示：装不下的明细丢弃并打标记，差异行数照常累计
                        if (details.size() < opts.maxDetail()) {
                            details.add(diff);
                        } else {
                            detailsTruncated = true;
                        }
                    }
                }
                lastPk = src.get(src.size() - 1).pk();
                sink.chunkDone(spec.name(), chunks);
            }
            TableStatus status = (sourceRows == targetRows && mismatched == 0)
                    ? TableStatus.CONSISTENT : TableStatus.MISMATCH;
            TableResult result = new TableResult(spec.name(), status, sourceRows, targetRows, mismatched,
                    List.copyOf(details), detailsTruncated, null, System.currentTimeMillis() - started, totalDiffRows);
            sink.finished(spec.name(), result);
            return result;
        } catch (SQLException e) {
            return failResult(spec, sink, e, started);
        } catch (RuntimeException e) {
            // 运行时异常同样隔离到本表；若中断标志已置位则显式保留，避免上游丢失中断语义
            if (Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
            }
            return failResult(spec, sink, e, started);
        }
    }

    /** 失败隔离统一出口（spec §6.5）：-1 占位、elapsed 照算、sink.finished 照调。 */
    private TableResult failResult(TableSpec spec, ProgressSink sink, Exception e, long started) {
        TableResult failed = new TableResult(spec.name(), TableStatus.FAILED, -1, -1, -1,
                List.of(), false, e.getMessage(), System.currentTimeMillis() - started, 0);
        sink.finished(spec.name(), failed);
        return failed;
    }

    private long count(Connection c, Dialect d, String table) throws SQLException {
        try (var st = c.createStatement(); var rs = st.executeQuery(d.countSql(table))) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /**
     * 拉一个 keyset 页。显式列清单与分页 SQL 由方言 SPI 生成（不用 *）；
     * values 按 spec.columns() 顺序 rs.getObject(i+1)，主键值取 rs.getObject(pkIndex+1)。
     * 首页无起点走 {@link Dialect#firstPageSql}（不能绑定 NULL：`pk &gt; NULL` 三值逻辑恒为 UNKNOWN），
     * 后续页绑定 lastPk 走 {@link Dialect#keysetPageSql}。
     * 注：dispatch 裁定的 5 参签名带 static 与简报实现备注「用实例字段 chunkSize 拼 SQL」不可并存，
     * 参数表与可见性按裁定逐字保留，方法体落地为实例方法以取 chunkSize。
     */
    List<RowData> fetchPage(Connection c, Dialect d, TableSpec spec,
                            Object lastPk, Semaphore connLimit) throws SQLException {
        List<RowData> rows = new ArrayList<>();
        if (connLimit != null) {
            try {
                connLimit.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("等待连接许可被中断", e);
            }
        }
        try {
            String sql = lastPk == null ? d.firstPageSql(spec, chunkSize)
                    : d.keysetPageSql(spec, chunkSize);
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                if (lastPk != null) {
                    ps.setObject(1, lastPk);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    int n = spec.columns().size();
                    while (rs.next()) {
                        List<Object> values = new ArrayList<>(n);
                        for (int i = 0; i < n; i++) {
                            values.add(rs.getObject(i + 1));
                        }
                        rows.add(new RowData(rs.getObject(spec.pkIndex() + 1), values));
                    }
                }
            }
        } finally {
            if (connLimit != null) connLimit.release();
        }
        return rows;
    }

    private String digest(TableSpec spec, List<RowData> page, NormalizeOptions opts) {
        List<String> rowHashes = page.stream()
                .map(r -> rowHasher.hash(spec.columns(), r.values(), opts))
                .collect(Collectors.toList());
        return chunkHasher.digest(rowHashes);
    }
}