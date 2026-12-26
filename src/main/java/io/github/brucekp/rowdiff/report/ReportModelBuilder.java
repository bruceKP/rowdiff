package io.github.brucekp.rowdiff.report;

import io.github.brucekp.rowdiff.engine.Support.TableResult;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RunInfo;
import io.github.brucekp.rowdiff.model.TableReport;
import io.github.brucekp.rowdiff.model.UncomparedColumns;

import java.util.ArrayList;
import java.util.List;

/**
 * TableResult（引擎视角）→ 报告模型（渲染视角）。detailsCount 取截断前全量差异行数，截断只影响 details 列表。
 * uncompared 与 results 按位置对应，是每张表没有参与比对的列；没有比对过的表（缺表、加载元数据就失败）没有这样的列。
 */
public final class ReportModelBuilder {

    public ReportModel build(RunInfo runInfo, List<TableResult> results, List<UncomparedColumns> uncompared) {
        List<TableReport> tables = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            TableResult r = results.get(i);
            tables.add(new TableReport(r.table(), r.status(), r.sourceRows(), r.targetRows(),
                    r.mismatchedChunks(), (int) r.totalDiffRows(), r.error(), r.details(),
                    r.detailsTruncated(), r.elapsedMillis(), uncompared.get(i)));
        }
        return new ReportModel(runInfo, tables);
    }
}
