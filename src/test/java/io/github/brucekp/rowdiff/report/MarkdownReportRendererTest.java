package io.github.brucekp.rowdiff.report;

import io.github.brucekp.rowdiff.engine.Support.TableResult;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import io.github.brucekp.rowdiff.model.ColumnDiff;
import io.github.brucekp.rowdiff.model.DiffType;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RowDiff;
import io.github.brucekp.rowdiff.model.RunInfo;
import io.github.brucekp.rowdiff.model.TableReport;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Markdown 报告渲染（纯函数）：表级汇总 + 中文状态 + 报告路径。 */
class MarkdownReportRendererTest {

    private static final RunInfo RUN_INFO = new RunInfo(1_760_000_000_000L, 1234L, 5000,
            "jdbc:mysql://src:3306/demo", "jdbc:mysql://tgt:3306/demo", "/tmp/out/report.md");

    @Test
    void rendersTableSummaryWithChineseStatusAndReportPath() {
        List<RowDiff> details = List.of(
                new RowDiff(DiffType.MISMATCH, "id=7",
                        List.of(new ColumnDiff("amount", "1.00", "2.00"))),
                new RowDiff(DiffType.ONLY_SOURCE, "id=8", List.of()),
                new RowDiff(DiffType.ONLY_TARGET, "id=9", List.of()));
        TableReport consistent = new TableReport("orders", TableStatus.CONSISTENT,
                5000, 5000, 0, 0, null, List.of(), false);
        TableReport mismatch = new TableReport("users", TableStatus.MISMATCH,
                5000, 4999, 2, 250, null, details, true);

        String md = new MarkdownReportRenderer()
                .render(new ReportModel(RUN_INFO, List.of(consistent, mismatch)));

        assertTrue(md.startsWith("# rowdiff 校验报告"), md);
        assertTrue(md.contains("- 报告文件：/tmp/out/report.md"), md);
        assertTrue(md.contains("jdbc:mysql://src:3306/demo"), md);
        assertTrue(md.contains("jdbc:mysql://tgt:3306/demo"), md);
        assertTrue(md.contains("| orders | 一致 | 5000 | 5000 | 0 | 0 |"), md);
        // 明细数展示截断前全量差异行数（250），实际明细列表只有 3 条
        assertTrue(md.contains("| users | 不一致 | 5000 | 4999 | 2 | 250（已截断） |"), md);
        assertTrue(md.contains("共 2 表，一致 1 表。"), md);
    }

    @Test
    void failedTableCarriesErrorText() {
        TableReport failed = new TableReport("broken", TableStatus.FAILED,
                -1, -1, -1, 0, "连接超时", List.of(), false);
        String md = new MarkdownReportRenderer()
                .render(new ReportModel(RUN_INFO, List.of(failed)));
        assertTrue(md.contains("| broken | 失败：连接超时 |"), md);
        assertTrue(md.contains("共 1 表，一致 0 表。"), md);
    }

    @Test
    void builderUsesTotalDiffRowsForDetailsCount() {
        RowDiff detail = new RowDiff(DiffType.MISMATCH, "id=7", List.of());
        TableResult result = new TableResult("orders", TableStatus.MISMATCH,
                10, 10, 1, List.of(detail), true, null, 5, 42);

        ReportModel model = new ReportModelBuilder().build(RUN_INFO, List.of(result));

        assertEquals(1, model.tables().size());
        TableReport table = model.tables().get(0);
        assertEquals("orders", table.table());
        // 统计数字取截断前全量（42），不是实际保留的明细条数（1）
        assertEquals(42, table.detailsCount());
        assertTrue(table.detailsTruncated());
        assertEquals(List.of(detail), table.details());
    }
}