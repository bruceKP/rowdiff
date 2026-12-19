package io.github.brucekp.rowdiff.report;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import freemarker.core.HTMLOutputFormat;
import freemarker.template.Configuration;
import freemarker.template.Template;
import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RunInfo;

import java.io.StringWriter;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 自包含的单文件 HTML 报告（spec §7）：样式与脚本都写在这一份文件里，不引用任何外部资源。
 * 模板写出概览与表级状态；差异明细以 JSON 嵌入页面，由页内脚本展开。
 * 报告内容来自被核对的数据库，所以有三条约束：模板写出的文字全部做 HTML 转义（输出格式设为 HTML）；
 * 嵌入的 JSON 里的 < > & 换成 \\u003c 等写法，数据里的结束 script 标签字样结束不了数据块；
 * 连接地址里的密码先遮掉，再显示、再嵌入。
 */
public final class HtmlReportRenderer {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};

    /** 连接地址里 password= 参数的值：参数名不区分大小写，值到下一个 & 为止。 */
    private static final Pattern PASSWORD_PROPERTY = Pattern.compile("(?i)([?&;]password=)[^&]*");
    /** 连接地址里 //用户名:密码@主机 写法的密码：从用户名后的第一个冒号，到最后一个 @。 */
    private static final Pattern PASSWORD_IN_USER_INFO = Pattern.compile("(?<=://)([^/?#:@]*):([^/?#]*@)");

    public String render(ReportModel report) throws Exception {
        RunInfo info = report.runInfo();
        RunInfo masked = new RunInfo(info.startedAtMillis(), info.elapsedMillis(), info.chunkSize(),
                maskPasswords(info.sourceUrl()), maskPasswords(info.targetUrl()), info.reportPath());
        String json = JSON.writeValueAsString(new ReportModel(masked, report.tables()))
                .replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026");
        Configuration configuration = new Configuration(Configuration.VERSION_2_3_33);
        configuration.setClassLoaderForTemplateLoading(HtmlReportRenderer.class.getClassLoader(), "");
        configuration.setOutputFormat(HTMLOutputFormat.INSTANCE);
        Template template = configuration.getTemplate("report.html.ftl", "UTF-8");
        StringWriter out = new StringWriter();
        // 模板显示的表与状态取自同一段 JSON：页面和数据块不会对不上
        template.process(Map.of("report", JSON.readValue(json, OBJECT), "reportJson", json), out);
        return out.toString();
    }

    /** 连接地址里可能带着密码，显示前遮掉：password= 参数的值，以及 //用户名:密码@主机 里的密码。 */
    static String maskPasswords(String jdbcUrl) {
        return PASSWORD_IN_USER_INFO.matcher(PASSWORD_PROPERTY.matcher(jdbcUrl).replaceAll("$1****"))
                .replaceAll("$1:****@");
    }
}
