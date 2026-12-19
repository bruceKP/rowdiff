package io.github.brucekp.rowdiff.report;

import io.github.brucekp.rowdiff.engine.Support.TableResult;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RunInfo;
import io.github.brucekp.rowdiff.model.TableReport;

import java.util.List;

/** TableResult（引擎视角）→ 报告模型（渲染视角）。detailsCount 取截断前全量差异行数，截断只影响 details 列表。 */
public final class ReportModelBuilder {

    public ReportModel build(RunInfo runInfo, List<TableResult> results) {
        List<TableReport> tables = results.stream()
                .map(r -> new TableReport(r.table(), r.status(), r.sourceRows(), r.targetRows(),
                        r.mismatchedChunks(), (int) r.totalDiffRows(), r.error(), r.details(),
                        r.detailsTruncated(), r.elapsedMillis()))
                .toList();
        return new ReportModel(runInfo, tables);
    }
}