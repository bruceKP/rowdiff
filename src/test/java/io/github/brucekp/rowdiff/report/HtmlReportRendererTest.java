package io.github.brucekp.rowdiff.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.brucekp.rowdiff.engine.Support.TableStatus;
import io.github.brucekp.rowdiff.model.ColumnDiff;
import io.github.brucekp.rowdiff.model.DiffType;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RowDiff;
import io.github.brucekp.rowdiff.model.RunInfo;
import io.github.brucekp.rowdiff.model.TableReport;
import io.github.brucekp.rowdiff.model.UncomparedColumns;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HTML 报告渲染（不依赖数据库）：单文件结构、嵌入的 JSON、四种状态、明细与截断提示，
 * 以及来自数据的文本的转义、JSON 不能被提前结束、连接地址里的密码遮盖。
 */
class HtmlReportRendererTest {

    private static final RunInfo RUN_INFO = new RunInfo(1_760_000_000_000L, 1234L, 5000,
            "jdbc:mysql://src:3306/demo", "jdbc:mysql://tgt:3306/demo", "/tmp/out/report.md");

    /**
     * 四种状态各一张表；不一致的那张有 3 条明细，但全量差异行数是 250（明细被截断）。
     * 比对过的两张表耗时分别是 3210 ms 和 45678 ms；没比对过的两张表（缺表、失败）耗时是 0。
     */
    private static ReportModel sample() {
        List<RowDiff> details = List.of(
                new RowDiff(DiffType.MISMATCH, "id=7", List.of(
                        new ColumnDiff("amount", "1.00", "2.00"),
                        new ColumnDiff("status", "ACTIVE", "INACTIVE"))),
                new RowDiff(DiffType.ONLY_SOURCE, "id=8", List.of()),
                new RowDiff(DiffType.ONLY_TARGET, "id=9", List.of()));
        return new ReportModel(RUN_INFO, List.of(
                new TableReport("orders_ok", TableStatus.CONSISTENT, 1_234_567, 1_234_567, 0, 0, null, List.of(), false,
                        3_210),
                new TableReport("orders_diff", TableStatus.MISMATCH, 5000, 4999, 2, 250, null, details, true, 45_678),
                new TableReport("gone", TableStatus.MISSING_TABLE, -1, -1, -1, 0, "源端不存在", List.of(), false, 0),
                new TableReport("broken", TableStatus.FAILED, -1, -1, -1, 0, "连接超时", List.of(), false, 0)));
    }

    private static String render(ReportModel model) throws Exception {
        return new HtmlReportRenderer().render(model);
    }

    @Test
    void rendersCompleteSingleFileHtml() throws Exception {
        String html = render(new ReportModel(RUN_INFO, List.of()));

        // 严格解析成功本身就说明文档结构完好；下面确认标题、运行信息这些内容都在
        Document report = HtmlReportParsing.parse(html);
        assertTrue(html.startsWith("<!DOCTYPE html>"), html);
        assertTrue(html.contains("<title>rowdiff 校验报告</title>"), html);
        assertTrue(html.contains("<h1>rowdiff 校验报告</h1>"), html);
        assertTrue(html.trim().endsWith("</html>"), html);
        List<String> elements = HtmlReportParsing.elementNames(report);
        for (String tag : List.of("html", "head", "title", "style", "body", "h1", "table", "thead", "tbody", "script")) {
            assertTrue(elements.contains(tag), "缺少元素 " + tag + "：" + html);
        }
        // 运行信息：两端连接地址、开始时间、耗时、分块大小、报告输出路径
        String runInfo = HtmlReportParsing.runInfoText(report);
        assertTrue(runInfo.contains("源库：jdbc:mysql://src:3306/demo"), runInfo);
        assertTrue(runInfo.contains("目标库：jdbc:mysql://tgt:3306/demo"), runInfo);
        // 开始时间按本地时区显示并带时区偏移（与 Markdown 报告里的 UTC 时刻是同一个时间）
        assertTrue(runInfo.matches("(?s).*开始时间：\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?[+-]\\d{2}:\\d{2}.*"), runInfo);
        assertTrue(runInfo.contains("耗时：1234 ms"), runInfo);
        assertTrue(runInfo.contains("分块大小：5000"), runInfo);
        assertTrue(runInfo.contains("Markdown 报告：/tmp/out/report.md"), runInfo);
    }

    @Test
    void embeddedJsonParsesBackToTheInputModel() throws Exception {
        String json = HtmlReportParsing.embeddedJson(HtmlReportParsing.parse(render(sample())));

        assertEquals(sample(), new ObjectMapper().readValue(json, ReportModel.class), json);
    }

    @Test
    void referencesNoExternalResources() throws Exception {
        String html = render(sample());

        assertFalse(html.contains("http://"), html);
        assertFalse(html.contains("https://"), html);
        // 没有引用外部文件的标签和属性：脚本不带 src，没有 link / img / iframe，样式里不引用文件
        Document report = HtmlReportParsing.parse(html);
        List<String> elements = HtmlReportParsing.elementNames(report);
        assertEquals(2, Collections.frequency(elements, "script"), "只有数据块与脚本两个内联 script：" + html);
        for (String tag : List.of("link", "img", "iframe", "object", "embed")) {
            assertFalse(elements.contains(tag), "不能出现元素 " + tag + "：" + html);
        }
        for (String attribute : List.of("href", "src", "srcset", "poster", "background", "action", "formaction", "data")) {
            assertFalse(HtmlReportParsing.attributeNames(report).contains(attribute), "不能出现属性 " + attribute + "：" + html);
        }
        assertFalse(html.contains("@import"), html);
        assertFalse(html.contains("url("), html);
    }

    /**
     * 四种状态都显示成中文；没比对过的表行数、块数与耗时显示破折号而不是 -1 或 0；数字不带千位分隔符。
     * 每张表的耗时单列一格（spec §7 表级列表附差异行数与耗时）。
     */
    @Test
    void showsAllFourStatuses() throws Exception {
        String html = render(sample());

        Document report = HtmlReportParsing.parse(html);
        assertTrue(html.contains("<th>耗时</th>"), html);
        assertEquals(List.of("orders_ok", "一致", "1234567", "1234567", "0", "0", "3210 ms", "—"),
                HtmlReportParsing.rowCells(report, "orders_ok"));
        assertEquals(List.of("orders_diff", "不一致", "5000", "4999", "2", "250（明细已截断，只保留前 3 行）", "45678 ms",
                "展开明细"), HtmlReportParsing.rowCells(report, "orders_diff"));
        // 缺表的表写明是哪一端缺，失败的表带上原因；没有比对过的表耗时是 0，显示破折号
        assertEquals(List.of("gone", "表缺失（源端不存在）", "—", "—", "—", "0", "—", "—"),
                HtmlReportParsing.rowCells(report, "gone"));
        assertEquals(List.of("broken", "失败：连接超时", "—", "—", "—", "0", "—", "—"),
                HtmlReportParsing.rowCells(report, "broken"));
        // 概览：表数、各状态的表数、两端合计的行数
        assertTrue(html.contains("共 4 张表：一致 1，不一致 1，表缺失 1，失败 1"), html);
        assertTrue(html.contains("扫描行数 2479133"), html);
    }

    /** 差异行数是截断前的全量数字；明细被截断时有提示并写明只保留了几行，没被截断时没有这条提示。 */
    @Test
    void showsDiffRowCountAndTruncationHint() throws Exception {
        assertEquals("250（明细已截断，只保留前 3 行）",
                HtmlReportParsing.rowCells(HtmlReportParsing.parse(render(sample())), "orders_diff").get(5));

        ReportModel complete = new ReportModel(RUN_INFO, List.of(new TableReport("full", TableStatus.MISMATCH,
                3, 3, 1, 3, null, sample().tables().get(1).details(), false, 12)));
        Document report = HtmlReportParsing.parse(render(complete));
        assertEquals(List.of("full", "不一致", "3", "3", "1", "3", "12 ms", "展开明细"),
                HtmlReportParsing.rowCells(report, "full"));
    }

    /**
     * 生成一份带恶意数据的样例报告，供人工在浏览器里核对页内脚本（测试里没有脚本引擎）。
     * 样例包含四种表状态、被截断的明细，以及含脚本标签、带事件属性的图片标签、结束 script 标签字样的取值；
     * 写出来的文件同时要能被严格解析，说明这些数据没有破坏文档结构。
     */
    @Test
    void writesSampleReportForManualBrowserCheck() throws Exception {
        String payload = "<img src=x onerror=alert(1)>";
        TableReport hostile = new TableReport("</td><script>alert(1)</script>", TableStatus.MISMATCH, 2, 2, 1, 2, null,
                List.of(new RowDiff(DiffType.MISMATCH, payload, List.of(new ColumnDiff(payload, "<script>alert(1)</script>",
                        "</script><script>alert(1)</script>"))),
                        new RowDiff(DiffType.ONLY_TARGET, "<b>pk</b>", List.of())),
                false, 7);
        List<TableReport> tables = new ArrayList<>(sample().tables());
        tables.add(2, hostile);

        String html = render(new ReportModel(RUN_INFO, tables));
        Path file = Path.of("target", "html-report-sample.html");
        Files.writeString(file, html, StandardCharsets.UTF_8);

        Document report = HtmlReportParsing.parse(html);
        // 脚本开头的注释要指向这个文件：改脚本的人靠它知道打开哪个文件核对
        assertTrue(HtmlReportParsing.scriptTexts(report).get(1).contains("target/html-report-sample.html"), html);
    }

    /**
     * 差异明细由页内脚本从嵌入的 JSON 渲染。测试里没有脚本引擎，这里静态检查脚本：
     * 不能出现把字符串当成 HTML 写进页面的接口，数据只能经 textContent 写入。
     */
    @Test
    void detailScriptWritesDataAsTextOnly() throws Exception {
        List<String> scripts = HtmlReportParsing.scriptTexts(HtmlReportParsing.parse(render(sample())));

        assertEquals(2, scripts.size(), "模板只应发出两个 script 元素：数据块与脚本各一");
        String script = scripts.get(1);
        for (String sink : List.of("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval(")) {
            assertFalse(script.contains(sink), "脚本不能使用 " + sink + "：" + script);
        }
        assertTrue(script.contains("textContent"), script);
        assertTrue(script.contains("reportData"), script);
    }

    /** 模板直接写出的文字都来自数据（表名、错误信息、连接地址、报告路径）：读回来是原样的文字，没有成为标签。 */
    @Test
    void escapesEveryDisplayedField() throws Exception {
        String hostile = "<b>&\"'</b>";
        RunInfo info = new RunInfo(1L, 2L, 5000, "jdbc:mysql://src/" + hostile, "jdbc:mysql://tgt/" + hostile,
                "/tmp/out/<i>report</i>.md");
        ReportModel model = new ReportModel(info, List.of(
                new TableReport("<script>alert(1)</script>", TableStatus.FAILED, -1, -1, -1, 0,
                        "<img src=x onerror=alert(1)>", List.of(), false, 0),
                new TableReport("gone", TableStatus.MISSING_TABLE, -1, -1, -1, 0, "源端 <b>不存在</b>",
                        List.of(), false, 0)));

        String html = render(model);
        Document report = HtmlReportParsing.parse(html);

        assertEquals(List.of("<script>alert(1)</script>", "失败：<img src=x onerror=alert(1)>", "—", "—", "—", "0", "—", "—"),
                HtmlReportParsing.rowCells(report, "<script>alert(1)</script>"));
        assertEquals(List.of("gone", "表缺失（源端 <b>不存在</b>）", "—", "—", "—", "0", "—", "—"),
                HtmlReportParsing.rowCells(report, "gone"));
        String runInfo = HtmlReportParsing.runInfoText(report);
        assertTrue(runInfo.contains("源库：jdbc:mysql://src/" + hostile), runInfo);
        assertTrue(runInfo.contains("目标库：jdbc:mysql://tgt/" + hostile), runInfo);
        assertTrue(runInfo.contains("Markdown 报告：/tmp/out/<i>report</i>.md"), runInfo);
        // 数据里的标记没有成为标签或属性
        List<String> elements = HtmlReportParsing.elementNames(report);
        for (String tag : List.of("b", "i", "img")) {
            assertFalse(elements.contains(tag), "数据里的标记被当成了标签：" + tag);
        }
        assertEquals(2, Collections.frequency(elements, "script"), html);
        List<String> attributes = HtmlReportParsing.attributeNames(report);
        assertTrue(attributes.stream().noneMatch(a -> a.startsWith("on") || a.equals("src")), html);
        // 文件里也找不到原样的写法
        assertFalse(html.contains("<script>alert(1)</script>"), html);
        assertFalse(html.contains("<img src=x"), html);
        assertFalse(html.contains("<b>"), html);
        assertFalse(html.contains("<i>report</i>"), html);
    }

    /** 数据里带结束 script 标签的字样时，JSON 数据块不能在那里被结束：文档结构完好，JSON 仍能完整解析。 */
    @Test
    void closingScriptTagInDataCannotEndTheJsonBlock() throws Exception {
        String payload = "</script><script>alert(1)</script>";
        ReportModel model = new ReportModel(RUN_INFO, List.of(new TableReport("t", TableStatus.MISMATCH, 1, 1, 1, 1,
                null, List.of(new RowDiff(DiffType.MISMATCH, payload, List.of(
                        new ColumnDiff("</SCRIPT>", payload, "<!-- <script>")))), false, 1)));

        String html = render(model);
        Document report = HtmlReportParsing.parse(html);

        // 整个文件里只有模板自己发出的两个 script 标签，数据块后面照常是脚本和收尾
        assertEquals(2, countOf(html, "<script"), html);
        assertEquals(2, countOf(html, "</script>"), html);
        assertFalse(html.contains("</script><script>"), html);
        assertEquals(2, Collections.frequency(HtmlReportParsing.elementNames(report), "script"), html);
        assertEquals(2, HtmlReportParsing.scriptTexts(report).size(), html);
        // 结构没被破坏，数据也不能丢：JSON 仍然能还原出输入
        assertEquals(model, new ObjectMapper().readValue(HtmlReportParsing.embeddedJson(report), ReportModel.class), html);
    }

    /** 数据里带事件属性的图片标签：解析器见到的只有模板自己的标签，没有任何事件属性；这些字样按文字显示。 */
    @Test
    void markupInDataIsShownAsTextNotTags() throws Exception {
        String payload = "<img src=x onerror=alert(1)>";
        ReportModel model = new ReportModel(RUN_INFO, List.of(new TableReport(payload, TableStatus.MISMATCH, 1, 1, 1, 1,
                null, List.of(new RowDiff(DiffType.MISMATCH, payload, List.of(
                        new ColumnDiff(payload, "<a href=\"javascript:alert(1)\">x</a>", payload)))), false, 1)));

        String html = render(model);
        Document report = HtmlReportParsing.parse(html);

        List<String> elements = HtmlReportParsing.elementNames(report);
        for (String tag : List.of("img", "a", "b")) {
            assertFalse(elements.contains(tag), "数据里的标记被当成了标签：" + tag);
        }
        assertEquals(2, Collections.frequency(elements, "script"), html);
        List<String> attributes = HtmlReportParsing.attributeNames(report);
        assertTrue(attributes.stream().noneMatch(a -> a.startsWith("on")), html);
        assertTrue(attributes.stream().noneMatch(a -> a.equals("href") || a.equals("src")), html);
        // 表名在表级汇总里按文字显示；明细里的列名和取值在数据块里，其中 < 已换成 \u003c 写法
        assertEquals(payload, HtmlReportParsing.rowCells(report, payload).get(0), html);
        assertTrue(HtmlReportParsing.embeddedJson(report).contains("\\u003cimg src=x onerror=alert(1)\\u003e"), html);
        assertFalse(html.contains(payload), html);
    }

    /** 连接地址里的两种密码写法都遮掉：password= 参数，以及 //用户名:密码@主机 里的密码；页面显示与嵌入的 JSON 都一样。 */
    @Test
    void masksPasswordsInConnectionUrls() throws Exception {
        RunInfo info = new RunInfo(1L, 2L, 5000,
                "jdbc:mysql://root:pw-s3cret@src:3306/demo?useSSL=false&password=param-s3cret",
                "jdbc:dm://tgt:5236?user=SYSDBA&Password=dm-s3cret&schema=DEMO",
                "/tmp/out/report.md");

        String html = render(new ReportModel(info, List.of()));
        Document report = HtmlReportParsing.parse(html);

        for (String secret : List.of("pw-s3cret", "param-s3cret", "dm-s3cret")) {
            assertFalse(html.contains(secret), "密码 " + secret + " 出现在报告里：" + html);
        }
        String runInfo = HtmlReportParsing.runInfoText(report);
        assertTrue(runInfo.contains("源库：jdbc:mysql://root:****@src:3306/demo?useSSL=false&password=****"), runInfo);
        assertTrue(runInfo.contains("目标库：jdbc:dm://tgt:5236?user=SYSDBA&Password=****&schema=DEMO"), runInfo);
        // 嵌入的 JSON 里两端的连接地址也都遮掉了（JSON 里的 & 写成了 \u0026）
        String json = HtmlReportParsing.embeddedJson(report);
        assertTrue(json.contains("jdbc:mysql://root:****@src:3306/demo?useSSL=false\\u0026password=****"), json);
        assertTrue(json.contains("jdbc:dm://tgt:5236?user=SYSDBA\\u0026Password=****\\u0026schema=DEMO"), json);
        // 不带密码的地址原样显示：地址里只有用户名，或者查询参数里恰好有 @ 时，不能误当成密码去遮
        RunInfo plain = new RunInfo(1L, 2L, 5000, "jdbc:mysql://root@src:3306/demo", "jdbc:dm://tgt:5236?a=b@c.com",
                "/tmp/out/report.md");
        String plainRunInfo = HtmlReportParsing.runInfoText(HtmlReportParsing.parse(render(new ReportModel(plain, List.of()))));
        assertTrue(plainRunInfo.contains("源库：jdbc:mysql://root@src:3306/demo"), plainRunInfo);
        assertTrue(plainRunInfo.contains("目标库：jdbc:dm://tgt:5236?a=b@c.com"), plainRunInfo);
    }

    /** 错误信息里带着的连接地址同样遮掉密码：表级状态格里与嵌入的 JSON 里都看不到密码。 */
    @Test
    void masksPasswordsInErrorMessages() throws Exception {
        String url = "jdbc:mysql://root:pw-s3cret@src:3306/demo?password=param-s3cret";
        ReportModel model = new ReportModel(RUN_INFO, List.of(
                new TableReport("broken", TableStatus.FAILED, -1, -1, -1, 0, "连接失败：" + url, List.of(), false, 0),
                new TableReport("gone", TableStatus.MISSING_TABLE, -1, -1, -1, 0, "目标端 " + url + " 不存在",
                        List.of(), false, 0)));

        String html = render(model);

        for (String secret : List.of("pw-s3cret", "param-s3cret")) {
            assertFalse(html.contains(secret), "密码 " + secret + " 出现在报告里：" + html);
        }
        String masked = "jdbc:mysql://root:****@src:3306/demo?password=****";
        Document report = HtmlReportParsing.parse(html);
        assertEquals("失败：连接失败：" + masked, HtmlReportParsing.rowCells(report, "broken").get(1), html);
        // 地址在句子中间时，password= 的值一直取到串尾，后面的文字跟着一起被遮掉：宁多遮，不漏遮（括号是模板加的）
        assertEquals("表缺失（目标端 " + masked + "）", HtmlReportParsing.rowCells(report, "gone").get(1), html);
        // 页内脚本展开明细、显示状态用的也是这一段 JSON
        String json = HtmlReportParsing.embeddedJson(report);
        assertTrue(json.contains("连接失败：" + masked), json);
        assertTrue(json.contains("目标端 " + masked), json);
    }

    /**
     * 没有参与比对的列：有这种列的表各占一行（四类各一列），放在表级汇总之后；列名来自数据，按文字显示。
     * 嵌入的数据块里带着同样的内容，页面的表与数据块不会对不上。
     */
    @Test
    void listsUncomparedColumnsPerTable() throws Exception {
        ReportModel model = new ReportModel(RUN_INFO, List.of(
                new TableReport("orders", TableStatus.CONSISTENT, 5, 5, 0, 0, null, List.of(), false, 3,
                        new UncomparedColumns(List.of("<b>memo</b>"), List.of("REMARK"), List.of(), List.of("note"))),
                new TableReport("users", TableStatus.CONSISTENT, 1, 1, 0, 0, null, List.of(), false, 4)));

        String html = render(model);
        Document report = HtmlReportParsing.parse(html);

        assertTrue(html.contains("<h2>未比对的列</h2>"), html);
        assertEquals(List.of("orders", "<b>memo</b>", "REMARK", "", "note"),
                HtmlReportParsing.rowCells(report, "uncompared", "orders"), html);
        // 所有的列都比对过的表不在这一节里
        assertEquals(1, HtmlReportParsing.rows(report, "uncompared").size(), html);
        String json = HtmlReportParsing.embeddedJson(report);
        assertTrue(json.contains("\"uncompared\":{\"onlySource\":[\"\\u003cb\\u003ememo\\u003c/b\\u003e\"],"
                + "\"onlyTarget\":[\"REMARK\"],\"lobSkipped\":[],\"ignored\":[\"note\"]}"), json);
    }

    /** 所有的列都参与了比对时没有「未比对的列」一节：页面里没有这一节，数据块里也没有这一项。 */
    @Test
    void noUncomparedSectionWhenEveryColumnIsCompared() throws Exception {
        String html = render(sample());
        Document report = HtmlReportParsing.parse(html);

        assertFalse(html.contains("未比对的列"), html);
        assertFalse(HtmlReportParsing.elementNames(report).contains("h2"), html);
        assertFalse(HtmlReportParsing.embeddedJson(report).contains("uncompared"), html);
    }

    private static int countOf(String text, String part) {
        return text.split(Pattern.quote(part), -1).length - 1;
    }
}
