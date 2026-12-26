package io.github.brucekp.rowdiff.report;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import freemarker.core.HTMLOutputFormat;
import freemarker.template.Configuration;
import freemarker.template.Template;
import io.github.brucekp.rowdiff.core.PasswordMasker;
import io.github.brucekp.rowdiff.model.ReportModel;

import java.io.StringWriter;
import java.util.Map;

/**
 * 自包含的单文件 HTML 报告（spec §7）：样式与脚本都写在这一份文件里，不引用任何外部资源。
 * 模板写出概览与表级状态；差异明细以 JSON 嵌入页面，由页内脚本展开。
 * 报告内容来自被核对的数据库，所以有三条约束：模板写出的文字全部做 HTML 转义（输出格式设为 HTML）；
 * 嵌入的 JSON 里的 < > & 换成 \\u003c 等写法，数据里的结束 script 标签字样结束不了数据块；
 * 连接地址与错误信息里的密码由 {@link PasswordMasker} 遮掉（与 Markdown 报告共用）。
 */
public final class HtmlReportRenderer {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};

    public String render(ReportModel report) throws Exception {
        // 连接地址与错误信息里可能带着密码，先遮掉再显示、再嵌入
        String json = JSON.writeValueAsString(PasswordMasker.mask(report))
                .replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026");
        Configuration configuration = new Configuration(Configuration.VERSION_2_3_33);
        configuration.setClassLoaderForTemplateLoading(HtmlReportRenderer.class.getClassLoader(), "");
        configuration.setOutputFormat(HTMLOutputFormat.INSTANCE);
        Template template = configuration.getTemplate("report.html.ftl", "UTF-8");
        StringWriter out = new StringWriter();
        // 模板显示的表与状态取自同一段 JSON：页面和数据块不会对不上；开始时间与 Markdown 报告取同一段文字
        template.process(Map.of("report", JSON.readValue(json, OBJECT), "reportJson", json,
                "startTime", MarkdownReportRenderer.startTime(report.runInfo().startedAtMillis())), out);
        return out.toString();
    }
}
