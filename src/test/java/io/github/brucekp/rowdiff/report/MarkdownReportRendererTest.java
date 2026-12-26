package io.github.brucekp.rowdiff.report;

import io.github.brucekp.rowdiff.engine.Support.TableResult;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import io.github.brucekp.rowdiff.model.ColumnDiff;
import io.github.brucekp.rowdiff.model.DiffType;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RowDiff;
import io.github.brucekp.rowdiff.model.RunInfo;
import io.github.brucekp.rowdiff.model.TableReport;
import io.github.brucekp.rowdiff.model.UncomparedColumns;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Markdown 报告渲染（纯函数）：表级汇总 + 差异明细节 + 中文状态 + 报告路径。 */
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
                5000, 5000, 0, 0, null, List.of(), false, 0);
        TableReport mismatch = new TableReport("users", TableStatus.MISMATCH,
                5000, 4999, 2, 250, null, details, true, 100);

        String md = new MarkdownReportRenderer()
                .render(new ReportModel(RUN_INFO, List.of(consistent, mismatch)));

        assertTrue(md.startsWith("# rowdiff 校验报告"), md);
        assertTrue(md.contains("- 报告文件：/tmp/out/report.md"), md);
        assertTrue(md.contains("jdbc:mysql://src:3306/demo"), md);
        assertTrue(md.contains("jdbc:mysql://tgt:3306/demo"), md);
        assertTrue(md.contains("| orders | 一致 | 5000 | 5000 | 0 | 0 |"), md);
        // 「差异行数」展示截断前全量差异行数（250），实际明细列表只有 3 条。
        // 这个数字是完整的，所以汇总行不带截断标记；截断只由明细表的标题和表尾提示来说明
        assertTrue(md.contains("| users | 不一致 | 5000 | 4999 | 2 | 250 |"), md);
        assertFalse(md.contains("（已截断）"), md);
        assertTrue(md.contains("共 2 表，一致 1 表。"), md);
    }

    @Test
    void failedTableCarriesErrorText() {
        TableReport failed = new TableReport("broken", TableStatus.FAILED,
                -1, -1, -1, 0, "连接超时", List.of(), false, 0);
        String md = new MarkdownReportRenderer()
                .render(new ReportModel(RUN_INFO, List.of(failed)));
        assertTrue(md.contains("| broken | 失败：连接超时 |"), md);
        assertTrue(md.contains("共 1 表，一致 0 表。"), md);
    }

    /** 报告模型由引擎结果投影而来：差异行数取截断前全量，单表耗时与未比对的列原样带过去。 */
    @Test
    void builderUsesTotalDiffRowsForDetailsCount() {
        RowDiff detail = new RowDiff(DiffType.MISMATCH, "id=7", List.of());
        TableResult result = new TableResult("orders", TableStatus.MISMATCH,
                10, 10, 1, List.of(detail), true, null, 5, 42);
        UncomparedColumns uncompared = new UncomparedColumns(List.of("memo"), List.of(), List.of(), List.of());

        ReportModel model = new ReportModelBuilder().build(RUN_INFO, List.of(result), List.of(uncompared));

        assertEquals(1, model.tables().size());
        TableReport table = model.tables().get(0);
        assertEquals("orders", table.table());
        // 统计数字取截断前全量（42），不是实际保留的明细条数（1）
        assertEquals(42, table.detailsCount());
        assertTrue(table.detailsTruncated());
        assertEquals(List.of(detail), table.details());
        // 单表耗时（HTML 报告的表级列表要显示它）
        assertEquals(5, table.elapsedMillis());
        // 没有参与比对的列按位置带到对应的表上
        assertEquals(uncompared, table.uncompared());
    }

    @Test
    void rendersDiffDetailTablePerTable() {
        List<RowDiff> details = List.of(
                new RowDiff(DiffType.MISMATCH, "42", List.of(
                        new ColumnDiff("amount", "100.5", "99.5"),
                        new ColumnDiff("status", "ACTIVE", "INACTIVE"))),
                new RowDiff(DiffType.ONLY_SOURCE, "43", List.of()),
                new RowDiff(DiffType.ONLY_TARGET, "44", List.of()));
        TableReport mismatch = new TableReport("orders", TableStatus.MISMATCH,
                5000, 5000, 1, 3, null, details, false, 0);

        String md = new MarkdownReportRenderer()
                .render(new ReportModel(RUN_INFO, List.of(mismatch)));

        // 表头与取值口径一致：这一列是全量差异行数
        assertTrue(md.contains("| 表 | 状态 | 源行数 | 目标行数 | 不一致块 | 差异行数 |"), md);
        // 明细表在表级汇总之后；每个列级差异占一行，单侧独有的行列留空
        assertTrue(md.contains("## orders 差异明细（共 3 行）\n\n"
                + "| 类型 | 主键 | 列 | 源值 | 目标值 |\n"
                + "|---|---|---|---|---|\n"
                + "| MISMATCH | 42 | amount | 100.5 | 99.5 |\n"
                + "| MISMATCH | 42 | status | ACTIVE | INACTIVE |\n"
                + "| ONLY_SOURCE | 43 | | | |\n"
                + "| ONLY_TARGET | 44 | | | |\n"), md);
        assertFalse(md.contains("明细已截断"), md);
    }

    @Test
    void rendersTruncationHintAfterDetailTable() {
        RowDiff detail = new RowDiff(DiffType.MISMATCH, "42", List.of(new ColumnDiff("amount", "100.5", "99.5")));
        TableReport truncated = new TableReport("orders", TableStatus.MISMATCH,
                5000, 5000, 2, 2500, null, Collections.nCopies(1000, detail), true, 0);

        String md = new MarkdownReportRenderer()
                .render(new ReportModel(RUN_INFO, List.of(truncated)));

        assertTrue(md.contains("## orders 差异明细（前 1000 行）\n"), md);
        assertTrue(md.contains("| MISMATCH | 42 | amount | 100.5 | 99.5 |\n"
                + "\n（明细已截断，完整差异行数统计见上表）\n"), md);
        // 明细被截断时，汇总行的差异行数仍是完整的数字，不带后缀
        assertTrue(md.contains("| orders | 不一致 | 5000 | 5000 | 2 | 2500 |"), md);
    }

    @Test
    void detailCellsEscapePipeBackslashAndLineBreak() {
        // 主键、列名、两端的值都来自数据：竖线会让列错位，换行会把这一行截断
        RowDiff detail = new RowDiff(DiffType.MISMATCH, "a|b\\c\nd", List.of(
                new ColumnDiff("col|name", "line1\r\nline2", "x\\y|z")));
        TableReport mismatch = new TableReport("orders", TableStatus.MISMATCH,
                1, 1, 1, 1, null, List.of(detail), false, 0);

        String md = new MarkdownReportRenderer()
                .render(new ReportModel(RUN_INFO, List.of(mismatch)));

        // 反斜杠和竖线前加反斜杠，换行换成字面量 \n
        assertTrue(md.contains("| MISMATCH | a\\|b\\\\c\\nd | col\\|name | line1\\nline2 | x\\\\y\\|z |\n"), md);
        // 一条明细在报告里仍然只占一行
        assertEquals(1, md.lines().filter(l -> l.startsWith("| MISMATCH | ")).count());
    }

    @Test
    void tableWithoutDiffRowsHasNoDetailSection() {
        TableReport consistent = new TableReport("orders", TableStatus.CONSISTENT,
                5000, 5000, 0, 0, null, List.of(), false, 0);
        TableReport failed = new TableReport("broken", TableStatus.FAILED,
                -1, -1, -1, 0, "连接超时", List.of(), false, 0);

        String md = new MarkdownReportRenderer()
                .render(new ReportModel(RUN_INFO, List.of(consistent, failed)));

        assertFalse(md.contains("差异明细"), md);
    }

    /** 没有比对过的表（缺表、失败）：行数与不一致块显示破折号，不显示 -1 占位值（与 HTML 报告一致）。 */
    @Test
    void uncomparedTablesShowDashInsteadOfPlaceholderValues() {
        TableReport missing = new TableReport("gone", TableStatus.MISSING_TABLE,
                -1, -1, -1, 0, "源端不存在", List.of(), false, 0);
        TableReport failed = new TableReport("broken", TableStatus.FAILED,
                -1, -1, -1, 0, "连接超时", List.of(), false, 0);

        String md = new MarkdownReportRenderer()
                .render(new ReportModel(RUN_INFO, List.of(missing, failed)));

        assertTrue(md.contains("| gone | 表缺失 | — | — | — | 0 |\n"), md);
        assertTrue(md.contains("| broken | 失败：连接超时 | — | — | — | 0 |\n"), md);
    }

    /**
     * 连接地址里可能带着密码，写出前遮掉：password= 参数的值，以及 //用户名:密码@主机 里的密码。
     * 失败原因里带着的连接地址同样要遮，报告里不能出现密码。
     */
    @Test
    void masksPasswordsInConnectionUrlsAndErrorMessages() {
        RunInfo info = new RunInfo(1_760_000_000_000L, 1234L, 5000,
                "jdbc:mysql://root:pw-s3cret@src:3306/demo?useSSL=false&password=param-s3cret",
                "jdbc:dm://tgt:5236?user=SYSDBA&Password=dm-s3cret&schema=DEMO", "/tmp/out/report.md");
        TableReport failed = new TableReport("broken", TableStatus.FAILED, -1, -1, -1, 0,
                "连接失败：jdbc:mysql://app:app-pw@replica:3307/orders?password=app-param-pw", List.of(), false, 0);

        String md = new MarkdownReportRenderer().render(new ReportModel(info, List.of(failed)));

        for (String secret : List.of("pw-s3cret", "param-s3cret", "dm-s3cret", "app-pw", "app-param-pw")) {
            assertFalse(md.contains(secret), "密码 " + secret + " 出现在报告里：" + md);
        }
        // 两端的连接地址写在同一行
        assertTrue(md.contains("- 源库：jdbc:mysql://root:****@src:3306/demo?useSSL=false&password=****"
                + " / 目标库：jdbc:dm://tgt:5236?user=SYSDBA&Password=****&schema=DEMO\n"), md);
        assertTrue(md.contains("| broken | 失败：连接失败：jdbc:mysql://app:****@replica:3307/orders?password=**** |"), md);
    }

    /** 没有参与比对的列：只给有这种列的表各输出一行（四类各一列），放在表级汇总之后、差异明细之前；列名过单元格转义。 */
    @Test
    void rendersUncomparedColumnsAfterTheSummary() {
        TableReport partial = new TableReport("orders", TableStatus.CONSISTENT, 5, 5, 0, 0, null, List.of(), false, 3,
                new UncomparedColumns(List.of("memo", "old|col"), List.of("REMARK"), List.of(), List.of("note")));
        TableReport complete = new TableReport("users", TableStatus.CONSISTENT, 1, 1, 0, 0, null, List.of(), false, 4);

        String md = new MarkdownReportRenderer().render(new ReportModel(RUN_INFO, List.of(partial, complete)));

        assertTrue(md.contains("共 2 表，一致 2 表。\n\n## 未比对的列\n\n"), md);
        assertTrue(md.contains("| 表 | 仅源端有的列 | 仅目标端有的列 | 默认跳过的大对象列 | 被 --ignore-columns 排除的列 |\n"
                + "|---|---|---|---|---|\n"
                + "| orders | memo、old\\|col | REMARK | | note |\n"), md);
    }

    /** 所有的列都参与了比对时没有「未比对的列」一节，整个文档就是这个样子。 */
    @Test
    void rendersExactlyThisDocumentWhenEveryColumnIsCompared() {
        TableReport consistent = new TableReport("orders", TableStatus.CONSISTENT,
                5000, 5000, 0, 0, null, List.of(), false, 0);

        String md = new MarkdownReportRenderer().render(new ReportModel(RUN_INFO, List.of(consistent)));

        assertEquals("""
                # rowdiff 校验报告

                - 生成时间：2025-10-09T08:53:20Z
                - 报告文件：/tmp/out/report.md
                - 源库：jdbc:mysql://src:3306/demo / 目标库：jdbc:mysql://tgt:3306/demo
                - 耗时：1234 ms / 分块大小：5000

                | 表 | 状态 | 源行数 | 目标行数 | 不一致块 | 差异行数 |
                |---|---|---|---|---|---|
                | orders | 一致 | 5000 | 5000 | 0 | 0 |

                共 1 表，一致 1 表。
                """, md);
    }
}