package io.github.brucekp.rowdiff.core;

import io.github.brucekp.rowdiff.model.ReportModel;
import io.github.brucekp.rowdiff.model.RunInfo;
import io.github.brucekp.rowdiff.model.TableReport;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 连接地址里的密码遮盖，放在 core 是因为报告（report）与控制台（engine、入口）都要用同一份。
 * 连接地址可能带着密码（MySQL 的 //用户名:密码@主机，以及 password= 参数），
 * 失败原因与参数解析的报错里也可能原样带着连接地址，所以这些文字写到报告或控制台之前都先经过这里。
 * 写法有两种：password= 参数的值，以及 //用户名:密码@主机 里用户名后的密码。
 */
public final class PasswordMasker {

    /** 连接地址里 password= 参数的值：参数名不区分大小写，值到下一个 & 为止。 */
    private static final Pattern PASSWORD_PROPERTY = Pattern.compile("(?i)([?&;]password=)[^&]*");
    /** 连接地址里 //用户名:密码@主机 写法的密码：从用户名后的第一个冒号，到最后一个 @。 */
    private static final Pattern PASSWORD_IN_USER_INFO = Pattern.compile("(?<=://)([^/?#:@]*):([^/?#]*@)");

    private PasswordMasker() {}

    /** 遮掉一段文字里连接地址中的密码：password= 参数的值，以及 //用户名:密码@主机 里的密码。 */
    public static String mask(String text) {
        if (text == null) {
            return null;
        }
        return PASSWORD_IN_USER_INFO.matcher(PASSWORD_PROPERTY.matcher(text).replaceAll("$1****"))
                .replaceAll("$1:****@");
    }

    /** 报告模型里的连接地址与错误信息全部遮掉密码，返回遮盖后的副本（入参不动）。 */
    public static ReportModel mask(ReportModel report) {
        RunInfo info = report.runInfo();
        RunInfo maskedInfo = new RunInfo(info.startedAtMillis(), info.elapsedMillis(), info.chunkSize(),
                mask(info.sourceUrl()), mask(info.targetUrl()), info.reportPath());
        List<TableReport> tables = report.tables().stream()
                .map(t -> new TableReport(t.table(), t.status(), t.sourceRows(), t.targetRows(),
                        t.mismatchedChunks(), t.detailsCount(), mask(t.error()), t.details(), t.detailsTruncated(),
                        t.elapsedMillis(), t.uncompared()))
                .toList();
        return new ReportModel(maskedInfo, tables);
    }
}
