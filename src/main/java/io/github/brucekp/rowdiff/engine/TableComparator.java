package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.core.ChunkHasher;
import io.github.brucekp.rowdiff.core.RowHasher;
import io.github.brucekp.rowdiff.dialect.Dialect;
import io.github.brucekp.rowdiff.engine.Support.TablePair;
import io.github.brucekp.rowdiff.model.DiffType;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.RowDiff;
import io.github.brucekp.rowdiff.model.TableSpec;

import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

import static io.github.brucekp.rowdiff.engine.ProgressSink.emit;
import static io.github.brucekp.rowdiff.engine.Support.CompareOptions;
import static io.github.brucekp.rowdiff.engine.Support.RowData;
import static io.github.brucekp.rowdiff.engine.Support.TableResult;
import static io.github.brucekp.rowdiff.engine.Support.TableStatus;

/**
 * L1 行数 + L2 keyset 分块哈希 + L3 差异块行级归并（spec §6.1）。失败隔离到本表（§6.5）。
 * 两端各用自己的规格生成 SQL（{@link TablePair}）；取值一律按源端的列定义规范化和哈希，
 * 所以两端相同的一行算出相同的行哈希，差异明细里的列名也是源端的名称。
 * 源端按 keyset 取数（WHERE pk &gt; ?，边界行不入下一块），起点是上一块源端的末主键。
 * 目标端按源端这一块的主键范围取数（上一块的末主键，本块源端的末主键]，两端因此覆盖同一批主键；
 * 源端取完后，目标端剩下的行全部记为仅目标端有。
 * L3 只在块摘要不一致时触发：差异行数全量累计，明细按 maxDetail 封顶（spec §7）。
 * 目标端的数据逐页处理，不在内存里累积整段——一个范围或尾部里多出的行可能非常多。
 * 同时执行的查询数由 connLimit 约束：每条查询（含行数统计）执行前取一个许可，结果集关闭后归还。
 */
public final class TableComparator {

    private final int chunkSize;
    private final RowHasher rowHasher = new RowHasher();
    private final ChunkHasher chunkHasher = new ChunkHasher();
    private final RowDiffer rowDiffer = new RowDiffer();

    public TableComparator(int chunkSize) {
        this.chunkSize = chunkSize;
    }

    public TableResult compare(TablePair pair, Dialect sourceDialect, Connection source,
                               Dialect targetDialect, Connection target,
                               CompareOptions opts, ProgressSink sink, Semaphore connLimit) {
        long started = System.currentTimeMillis();
        String table = pair.table();
        // spec 是源端规格，也是比对用的列定义；targetSpec 只用来生成目标端的 SQL
        TableSpec spec = pair.source();
        TableSpec targetSpec = pair.target();
        NormalizeOptions normalize = opts.normalize();
        // 开关关着时大对象列不参与比对（按源端的列定义算）：取数时留着驱动给的原始对象即可，不必把 LOB 内容取出来
        boolean[] lobSkipped = new boolean[spec.columns().size()];
        for (int i = 0; i < lobSkipped.length; i++) {
            lobSkipped[i] = !normalize.includeLob() && spec.columns().get(i).isLob();
        }
        try {
            emit(sink, s -> s.began(table));
            long sourceRows = count(source, sourceDialect, spec.name(), connLimit);
            long targetRows = count(target, targetDialect, targetSpec.name(), connLimit);
            emit(sink, s -> s.planned(table, (sourceRows + chunkSize - 1) / chunkSize));
            long chunks = 0;
            long mismatched = 0;
            DiffCollector diffs = new DiffCollector(opts.maxDetail());
            Object lastPk = null;
            while (true) {
                List<RowData> src = fetchPage(source, sourceDialect, spec, lastPk, lobSkipped, connLimit);
                if (src.isEmpty()) break;
                // 两端的块要覆盖同一个主键范围：目标端取 (上一块的末主键, 本块源端的末主键] 内的全部行，
                // 否则两端各取固定行数只对齐了起点，单侧独有的行会让后面的行错位
                Object upperPk = src.get(src.size() - 1).pk();
                chunks++;
                TargetRange range = readTargetRange(target, targetDialect, spec, targetSpec, src, lastPk, upperPk,
                        normalize, lobSkipped, opts.maxDetail(), connLimit);
                if (!digest(spec, src, normalize).equals(range.digest())) {
                    mismatched++;
                    // 配对的行里只会出现两端值不同和仅源端有；仅目标端有的行在取数时已经逐页计入
                    diffs.addAll(rowDiffer.diff(spec, src, range.paired(), normalize));
                    diffs.addExtras(range.extraSample(), range.extraRows());
                }
                lastPk = upperPk;
                long chunksDone = chunks;
                emit(sink, s -> s.chunkDone(table, chunksDone));
            }
            // 源端已取完：主键比源端最大主键还大的目标端行不属于任何一块，分页取完，全部是仅目标端有
            if (drainTargetTail(target, targetDialect, spec, targetSpec, lastPk, normalize, lobSkipped, diffs,
                    connLimit) > 0) {
                // 按裁定计入不一致块：否则会出现状态是不一致、不一致块却是 0 的报告
                chunks++;
                mismatched++;
                long chunksDone = chunks;
                emit(sink, s -> s.chunkDone(table, chunksDone));
            }
            TableStatus status = (sourceRows == targetRows && mismatched == 0)
                    ? TableStatus.CONSISTENT : TableStatus.MISMATCH;
            TableResult result = new TableResult(table, status, sourceRows, targetRows, mismatched,
                    diffs.details(), diffs.truncated(), null, System.currentTimeMillis() - started, diffs.total());
            emit(sink, s -> s.finished(table, result));
            return result;
        } catch (SQLException e) {
            return failResult(table, sink, e, started);
        } catch (RuntimeException e) {
            // 运行时异常同样隔离到本表；若中断标志已置位则显式保留，避免上游丢失中断语义
            if (Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
            }
            return failResult(table, sink, e, started);
        }
    }

    /** 失败隔离统一出口（spec §6.5）：-1 占位、elapsed 照算、sink.finished 照调。没有错误信息时用异常本身当原因。 */
    private static TableResult failResult(String table, ProgressSink sink, Exception e, long started) {
        TableResult failed = new TableResult(table, TableStatus.FAILED, -1, -1, -1,
                List.of(), false, e.getMessage() == null ? e.toString() : e.getMessage(),
                System.currentTimeMillis() - started, 0);
        emit(sink, s -> s.finished(table, failed));
        return failed;
    }

    private long count(Connection c, Dialect d, String table, Semaphore connLimit) throws SQLException {
        return inConnectionSlot(connLimit, () -> {
            try (var st = c.createStatement(); var rs = st.executeQuery(d.countSql(table))) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    /**
     * 目标端在源端一个块的主键范围内取到的数据。
     * paired 是主键能和源端这一块配对的行（至多一个块的大小）；
     * 其余的行配不上对，一定是仅目标端有：只记行数，明细按上限留一份样本。
     */
    private record TargetRange(String digest, List<RowData> paired, List<RowDiff> extraSample, long extraRows) {}

    /**
     * 目标端按源端这一块的主键范围取数：(lowerPk, upperPk] 内的全部行，lowerPk 为空表示没有下限。
     * 取满一页说明范围内可能还有行，以本页末主键为新的下限接着取，直到取到不满的一页。
     * 每一页读完立即处理，不在内存里累积整段数据：行哈希边取边喂进块摘要；
     * 主键能和源端这一块配对的行留下，配不上的当场计入差异行数，明细只按上限保留。
     */
    private TargetRange readTargetRange(Connection c, Dialect d, TableSpec spec, TableSpec targetSpec,
                                        List<RowData> src, Object lowerPk, Object upperPk,
                                        NormalizeOptions opts, boolean[] lobSkipped, int maxDetail,
                                        Semaphore connLimit) throws SQLException {
        Set<String> sourceKeys = new HashSet<>();
        for (RowData row : src) {
            sourceKeys.add(rowDiffer.key(spec, row, opts));
        }
        ChunkHasher.Updater digest = chunkHasher.updater();
        List<RowData> paired = new ArrayList<>();
        List<RowDiff> extraSample = new ArrayList<>();
        long extraRows = 0;
        Object lower = lowerPk;
        while (true) {
            // 第一块的第一页没有下限（不能绑定 NULL）；翻页后下限是上一页的末主键
            boolean hasLower = lower != null;
            List<RowData> page = readPage(c, d.boundedPageSql(targetSpec, chunkSize, hasLower),
                    hasLower ? new Object[]{lower, upperPk} : new Object[]{upperPk}, targetSpec, lobSkipped, connLimit);
            for (RowData row : page) {
                // 目标端的值按源端的列定义哈希（列名参与行哈希），才与源端的行哈希可比
                digest.update(rowHasher.hash(spec.columns(), row.values(), opts));
                String key = rowDiffer.key(spec, row, opts);
                if (sourceKeys.contains(key)) {
                    paired.add(row);
                } else {
                    // 源端这一块里没有这个主键：这一行配不上对，即仅目标端有
                    extraRows++;
                    if (extraSample.size() < maxDetail) {
                        extraSample.add(new RowDiff(DiffType.ONLY_TARGET, key, List.of()));
                    }
                }
            }
            if (page.size() < chunkSize) {
                return new TargetRange(digest.digest(), paired, extraSample, extraRows);
            }
            lower = page.get(page.size() - 1).pk();
        }
    }

    /**
     * 源端取完后，把目标端主键大于 lowerPk 的行分页取完，全部作为仅目标端有，返回这样的行数。
     * lowerPk 为空表示源表没有行，此时取目标端的全部行。分页沿用 {@link #fetchPage} 的 keyset 路径。
     * 每取一页就计入差异明细，不在内存里累积全部行。
     */
    private long drainTargetTail(Connection c, Dialect d, TableSpec spec, TableSpec targetSpec, Object lowerPk,
                                 NormalizeOptions opts, boolean[] lobSkipped, DiffCollector diffs, Semaphore connLimit)
            throws SQLException {
        long rows = 0;
        Object cursor = lowerPk;
        while (true) {
            List<RowData> page = fetchPage(c, d, targetSpec, cursor, lobSkipped, connLimit);
            // 源端已经没有行了：这一页的每一行都配不上，即仅目标端有
            List<RowDiff> pageDiffs = rowDiffer.diff(spec, List.of(), page, opts);
            rows += pageDiffs.size();
            diffs.addAll(pageDiffs);
            if (page.size() < chunkSize) {
                return rows;
            }
            cursor = page.get(page.size() - 1).pk();
        }
    }

    /** 一张表的差异明细：差异行数全量累计，明细按 maxDetail 封顶（装不下的丢弃并打标记）。 */
    private static final class DiffCollector {
        private final int maxDetail;
        private final List<RowDiff> details = new ArrayList<>();
        private boolean truncated;
        private long total;

        private DiffCollector(int maxDetail) {
            this.maxDetail = maxDetail;
        }

        /** 一批差异：全部计入差异行数，明细按上限保留。 */
        private void addAll(List<RowDiff> diffs) {
            total += diffs.size();
            retain(diffs);
        }

        /**
         * 取目标端数据时发现的仅目标端有的行：rows 是这一段的全部行数，
         * sample 只是按上限留存的明细样本（样本之外的行在取数时就丢了），所以行数按 rows 计，样本只进明细。
         */
        private void addExtras(List<RowDiff> sample, long rows) {
            total += rows;
            truncated |= rows > sample.size();
            retain(sample);
        }

        private void retain(List<RowDiff> diffs) {
            for (RowDiff diff : diffs) {
                if (details.size() < maxDetail) {
                    details.add(diff);
                } else {
                    truncated = true;
                }
            }
        }

        private List<RowDiff> details() {
            return List.copyOf(details);
        }

        private boolean truncated() {
            return truncated;
        }

        private long total() {
            return total;
        }
    }

    /**
     * 拉一个 keyset 页（不带上限）。显式列清单与分页 SQL 由方言 SPI 生成（不用 *）；
     * values 按 spec.columns() 顺序取值（驱动给的 LOB 对象取成内容），主键值取 rs.getObject(pkIndex+1)。
     * 首页无起点走 {@link Dialect#firstPageSql}（不能绑定 NULL：`pk &gt; NULL` 三值逻辑恒为 UNKNOWN），
     * 后续页绑定 lastPk 走 {@link Dialect#keysetPageSql}。
     * 注：dispatch 裁定的 5 参签名带 static 与简报实现备注「用实例字段 chunkSize 拼 SQL」不可并存，
     * 可见性与实例方法按裁定保留；lobSkipped 是 T10 为大对象列开关加的参数（见 {@link #readPage}）。
     */
    List<RowData> fetchPage(Connection c, Dialect d, TableSpec spec, Object lastPk, boolean[] lobSkipped,
                            Semaphore connLimit) throws SQLException {
        return lastPk == null
                ? readPage(c, d.firstPageSql(spec, chunkSize), new Object[0], spec, lobSkipped, connLimit)
                : readPage(c, d.keysetPageSql(spec, chunkSize), new Object[]{lastPk}, spec, lobSkipped, connLimit);
    }

    /**
     * 执行一条分页 SQL（按位置绑定参数）并读出全列值；连接许可只在这一次查询期间持有。
     * 驱动以 LOB 对象返回的值取成内容；lobSkipped[i] 为 true 的列不参与比对，留着原始对象即可，不必把内容取出来。
     */
    private List<RowData> readPage(Connection c, String sql, Object[] params, TableSpec spec, boolean[] lobSkipped,
                                   Semaphore connLimit) throws SQLException {
        return inConnectionSlot(connLimit, () -> {
            List<RowData> rows = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    int n = spec.columns().size();
                    while (rs.next()) {
                        List<Object> values = new ArrayList<>(n);
                        for (int i = 0; i < n; i++) {
                            Object value = rs.getObject(i + 1);
                            values.add(lobSkipped[i] ? value : content(value));
                        }
                        rows.add(new RowData(rs.getObject(spec.pkIndex() + 1), values));
                    }
                }
            }
            return rows;
        });
    }

    /**
     * 把驱动以 LOB 对象返回的值取成内容。规范化只认 byte[] 和 String：MySQL 驱动直接给出这两种，
     * 达梦驱动对 BLOB/CLOB 列给出的是 java.sql.Blob/Clob 对象。结果集关闭后 LOB 对象就失效了，所以读出的当时就取。
     */
    private static Object content(Object value) throws SQLException {
        if (value instanceof Blob blob) {
            return blob.getBytes(1, (int) blob.length());
        }
        if (value instanceof Clob clob) {
            return clob.getSubString(1, (int) clob.length());
        }
        return value;
    }

    /**
     * 在一个连接许可内执行一条查询：执行前获取许可，结果集关闭（查询返回）后归还。
     * connLimit 为空表示不限流。等许可时被中断则保留中断标志，按本表失败处理。
     */
    private static <T> T inConnectionSlot(Semaphore connLimit, Query<T> query) throws SQLException {
        if (connLimit != null) {
            try {
                connLimit.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("等待连接许可被中断", e);
            }
        }
        try {
            return query.run();
        } finally {
            if (connLimit != null) {
                connLimit.release();
            }
        }
    }

    @FunctionalInterface
    private interface Query<T> {
        T run() throws SQLException;
    }

    private String digest(TableSpec spec, List<RowData> page, NormalizeOptions opts) {
        List<String> rowHashes = page.stream()
                .map(r -> rowHasher.hash(spec.columns(), r.values(), opts))
                .collect(Collectors.toList());
        return chunkHasher.digest(rowHashes);
    }
}
