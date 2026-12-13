package io.github.brucekp.rowdiff.engine;

import io.github.brucekp.rowdiff.core.ValueNormalizer;
import io.github.brucekp.rowdiff.engine.Support.RowData;
import io.github.brucekp.rowdiff.model.ColumnDiff;
import io.github.brucekp.rowdiff.model.ColumnSpec;
import io.github.brucekp.rowdiff.model.DiffType;
import io.github.brucekp.rowdiff.model.NormalizeOptions;
import io.github.brucekp.rowdiff.model.RowDiff;
import io.github.brucekp.rowdiff.model.TableSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L3：差异块两端页面按主键配对归并（spec §6.1）。键为主键的规范化展示串；配对行逐列比较，
 * 判等口径与 {@link io.github.brucekp.rowdiff.core.RowHasher} 一致（是否为 NULL 相同，且规范化串相同），
 * 所以两端页面覆盖同一个主键范围时，块摘要里不一致的行都会出现在结果里。
 * 未配对的两端行分别标 ONLY_SOURCE / ONLY_TARGET；调用方保证两页覆盖同一个主键范围
 * （{@link TableComparator} 让目标端按源端这一块的主键范围取数），单侧行才是真实的单侧独有行。
 * {@link TableComparator} 取目标端数据时已经把配不上对的行（仅目标端有）逐页另行计入，
 * 块内归并只传入能配对的目标端行；ONLY_TARGET 只会出现在源端取完后的尾部取数里。
 *
 * <p>输出顺序固定：源端差异按源端主键序，其后是仅目标端行按目标端主键序。限量由调用方负责。
 */
public final class RowDiffer {

    private final ValueNormalizer normalizer = new ValueNormalizer();

    public List<RowDiff> diff(TableSpec spec, List<RowData> sourceRows,
                              List<RowData> targetRows, NormalizeOptions opts) {
        // LinkedHashMap：未配对的目标端行保持目标端主键序输出，同一份数据每次产出相同的明细
        Map<String, RowData> unmatchedTarget = new LinkedHashMap<>();
        for (RowData r : targetRows) {
            unmatchedTarget.put(key(spec, r, opts), r);
        }
        List<RowDiff> diffs = new ArrayList<>();
        for (RowData s : sourceRows) {
            String pk = key(spec, s, opts);
            RowData t = unmatchedTarget.remove(pk);
            if (t == null) {
                diffs.add(new RowDiff(DiffType.ONLY_SOURCE, pk, List.of()));
                continue;
            }
            List<ColumnDiff> cols = diffColumns(spec, s, t, opts);
            if (!cols.isEmpty()) {
                diffs.add(new RowDiff(DiffType.MISMATCH, pk, cols));
            }
        }
        for (RowData t : unmatchedTarget.values()) {
            diffs.add(new RowDiff(DiffType.ONLY_TARGET, key(spec, t, opts), List.of()));
        }
        return diffs;
    }

    private List<ColumnDiff> diffColumns(TableSpec spec, RowData s, RowData t, NormalizeOptions opts) {
        List<ColumnDiff> diffs = new ArrayList<>();
        for (int i = 0; i < spec.columns().size(); i++) {
            ColumnSpec col = spec.columns().get(i);
            if (opts.ignoredColumns().contains(col.name().toLowerCase())) continue;
            Object sv = s.values().get(i), tv = t.values().get(i);
            String sn = normalizer.normalize(sv, col, opts);
            String tn = normalizer.normalize(tv, col, opts);
            // 先比是否为 NULL：ValueNormalizer 把 NULL 与字符串 "null" 都输出成 "null"，靠 null 判定区分（同 RowHasher 的 present 位）
            if ((sv == null) != (tv == null) || !sn.equals(tn)) {
                diffs.add(new ColumnDiff(col.name(), display(sv, sn), display(tv, tn)));
            }
        }
        return diffs;
    }

    private static String display(Object value, String normalized) {
        return value == null ? "NULL" : normalized;
    }

    /**
     * 主键配对键与展示值：走与主键列哈希相同的规范化（二进制主键为十六进制，不用 byte[] 的 toString）。
     * 包内可见：TableComparator 取目标端数据时用它逐页判断哪些行能与源端的主键配对。
     */
    String key(TableSpec spec, RowData r, NormalizeOptions opts) {
        return normalizer.normalize(r.pk(), spec.pk(), opts);
    }
}
