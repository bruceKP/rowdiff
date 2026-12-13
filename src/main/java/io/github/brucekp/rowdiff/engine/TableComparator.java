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
 * 源端按 keyset 取数（WHERE pk &gt; ?，边界行不入下一块），起点是上一块源端的末主键。
 * 目标端按源端这一块的主键范围取数（上一块的末主键，本块源端的末主键]，两端因此覆盖同一批主键；
 * 源端取完后，目标端剩下的行全部记为仅目标端有。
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
                // 两端的块要覆盖同一个主键范围：目标端取 (上一块的末主键, 本块源端的末主键] 内的全部行，
                // 否则两端各取固定行数只对齐了起点，单侧独有的行会让后面的行错位
                Object upperPk = src.get(src.size() - 1).pk();
                List<RowData> tgt = fetchTargetRange(target, targetDialect, spec, lastPk, upperPk, connLimit);
                chunks++;
                if (!digest(spec, src, opts.normalize()).equals(digest(spec, tgt, opts.normalize()))) {
                    mismatched++;
                    // 截断只影响展示：差异行数全量累计，装不下的明细丢弃并打标记
                    List<RowDiff> chunkDiffs = rowDiffer.diff(spec, src, tgt, opts.normalize());
                    totalDiffRows += chunkDiffs.size();
                    detailsTruncated |= retain(details, chunkDiffs, opts.maxDetail());
                }
                lastPk = upperPk;
                sink.chunkDone(spec.name(), chunks);
            }
            // 源端已取完：主键比源端最大主键还大的目标端行不属于任何一块，分页取完，全部是仅目标端有
            List<RowDiff> tailDiffs = drainTargetTail(target, targetDialect, spec, lastPk, opts.normalize(), connLimit);
            if (!tailDiffs.isEmpty()) {
                // 按裁定计入不一致块：否则会出现状态是不一致、不一致块却是 0 的报告
                chunks++;
                mismatched++;
                totalDiffRows += tailDiffs.size();
                detailsTruncated |= retain(details, tailDiffs, opts.maxDetail());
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

    /** 明细按 maxDetail 封顶：装得下的才保留，返回是否有明细被丢弃（差异行数由调用方全量累计）。 */
    private static boolean retain(List<RowDiff> details, List<RowDiff> diffs, int maxDetail) {
        boolean dropped = false;
        for (RowDiff diff : diffs) {
            if (details.size() < maxDetail) {
                details.add(diff);
            } else {
                dropped = true;
            }
        }
        return dropped;
    }

    /**
     * 源端取完后，把目标端主键大于 lowerPk 的行分页取完，全部作为仅目标端有返回。
     * lowerPk 为空表示源表没有行，此时取目标端的全部行。分页沿用 {@link #fetchPage} 的 keyset 路径。
     */
    private List<RowDiff> drainTargetTail(Connection c, Dialect d, TableSpec spec, Object lowerPk,
                                          NormalizeOptions opts, Semaphore connLimit) throws SQLException {
        List<RowDiff> diffs = new ArrayList<>();
        Object cursor = lowerPk;
        while (true) {
            List<RowData> page = fetchPage(c, d, spec, cursor, connLimit);
            // 源端已经没有行了：这一页的每一行都配不上，即仅目标端有
            diffs.addAll(rowDiffer.diff(spec, List.of(), page, opts));
            if (page.size() < chunkSize) {
                return diffs;
            }
            cursor = page.get(page.size() - 1).pk();
        }
    }

    /**
     * 目标端按源端这一块的主键范围取数：(lowerPk, upperPk] 内的全部行，lowerPk 为空表示没有下限。
     * 取满一页说明范围内可能还有行，以本页末主键为新的下限接着取，直到取到不满的一页。
     */
    private List<RowData> fetchTargetRange(Connection c, Dialect d, TableSpec spec,
                                           Object lowerPk, Object upperPk, Semaphore connLimit) throws SQLException {
        List<RowData> rows = new ArrayList<>();
        Object lower = lowerPk;
        while (true) {
            // 第一块的第一页没有下限（不能绑定 NULL）；翻页后下限是上一页的末主键
            boolean hasLower = lower != null;
            List<RowData> page = readPage(c, d.boundedPageSql(spec, chunkSize, hasLower),
                    hasLower ? new Object[]{lower, upperPk} : new Object[]{upperPk}, spec, connLimit);
            rows.addAll(page);
            if (page.size() < chunkSize) {
                return rows;
            }
            lower = page.get(page.size() - 1).pk();
        }
    }

    /**
     * 拉一个 keyset 页（不带上限）。显式列清单与分页 SQL 由方言 SPI 生成（不用 *）；
     * values 按 spec.columns() 顺序 rs.getObject(i+1)，主键值取 rs.getObject(pkIndex+1)。
     * 首页无起点走 {@link Dialect#firstPageSql}（不能绑定 NULL：`pk &gt; NULL` 三值逻辑恒为 UNKNOWN），
     * 后续页绑定 lastPk 走 {@link Dialect#keysetPageSql}。
     * 注：dispatch 裁定的 5 参签名带 static 与简报实现备注「用实例字段 chunkSize 拼 SQL」不可并存，
     * 参数表与可见性按裁定逐字保留，方法体落地为实例方法以取 chunkSize。
     */
    List<RowData> fetchPage(Connection c, Dialect d, TableSpec spec,
                            Object lastPk, Semaphore connLimit) throws SQLException {
        return lastPk == null
                ? readPage(c, d.firstPageSql(spec, chunkSize), new Object[0], spec, connLimit)
                : readPage(c, d.keysetPageSql(spec, chunkSize), new Object[]{lastPk}, spec, connLimit);
    }

    /** 执行一条分页 SQL（按位置绑定参数）并读出全列值；连接许可只在这一次查询期间持有。 */
    private List<RowData> readPage(Connection c, String sql, Object[] params, TableSpec spec,
                                   Semaphore connLimit) throws SQLException {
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
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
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