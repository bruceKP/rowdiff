package io.github.brucekp.rowdiff.report;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

/**
 * 测试用：用 JDK 自带的 XML 解析器严格读取报告文件，不新增依赖。
 * 报告按 XHTML 兼容的写法生成（标签都闭合、空元素自闭合、脚本与样式用 CDATA 注释包起来），
 * 结构完好时才能读成文档；有配不上的标签、数据里的标记成了真标签，解析直接失败。
 */
public final class HtmlReportParsing {

    private HtmlReportParsing() {}

    /** 严格解析报告；结构被破坏时断言失败并带上出错位置。 */
    public static Document parse(String html) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // 报告不引用外部文件，解析时也不允许访问外部 DTD 或 schema
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            DocumentBuilder builder = factory.newDocumentBuilder();
            // 默认的错误处理只在控制台打印，解析还会继续；这里把错误原样抛出
            builder.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException e) {}

                @Override
                public void error(SAXParseException e) throws SAXException {
                    throw e;
                }

                @Override
                public void fatalError(SAXParseException e) throws SAXException {
                    throw e;
                }
            });
            return builder.parse(new InputSource(new StringReader(html)));
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw new AssertionError("报告不是结构完好的文档：" + e + "\n" + html);
        }
    }

    /** 文档里所有元素名，按出现顺序。 */
    public static List<String> elementNames(Document report) {
        List<String> names = new ArrayList<>();
        for (Element element : elements(report.getElementsByTagName("*"))) {
            names.add(element.getTagName());
        }
        return names;
    }

    /** 文档里所有属性名，按出现顺序。 */
    public static List<String> attributeNames(Document report) {
        List<String> names = new ArrayList<>();
        for (Element element : elements(report.getElementsByTagName("*"))) {
            NamedNodeMap attributes = element.getAttributes();
            for (int i = 0; i < attributes.getLength(); i++) {
                names.add(attributes.item(i).getNodeName());
            }
        }
        return names;
    }

    /** 所有 script 元素里的文字，按出现顺序：第一个是数据块，第二个是页内脚本。 */
    public static List<String> scriptTexts(Document report) {
        List<String> texts = new ArrayList<>();
        for (Element script : elements(report.getElementsByTagName("script"))) {
            texts.add(script.getTextContent());
        }
        return texts;
    }

    /** 嵌入的 JSON：id 为 reportData 的 script 元素里的文字。 */
    public static String embeddedJson(Document report) {
        return byId(report, "reportData").getTextContent();
    }

    /** id 为 runInfo 的元素里的文字（HTML 实体已还原）。 */
    public static String runInfoText(Document report) {
        return byId(report, "runInfo").getTextContent();
    }

    /**
     * 表级汇总里某张表所在行各单元格的文字（HTML 实体已还原），第一项是表名。
     * 找不到这张表的行时断言失败。
     */
    public static List<String> rowCells(Document report, String table) {
        for (Element row : elements(report.getElementsByTagName("tr"))) {
            List<String> cells = new ArrayList<>();
            for (Element cell : elements(row.getElementsByTagName("td"))) {
                cells.add(cell.getTextContent().trim());
            }
            if (!cells.isEmpty() && cells.get(0).equals(table)) {
                return cells;
            }
        }
        throw new AssertionError("报告的表级汇总里找不到表 " + table + " 的行");
    }

    /** id 为 tableId 的表里各行各单元格的文字（HTML 实体已还原），按出现顺序；报告里没有这个表时是空列表。 */
    public static List<List<String>> rows(Document report, String tableId) {
        List<List<String>> rows = new ArrayList<>();
        for (Element table : elements(report.getElementsByTagName("table"))) {
            if (!table.getAttribute("id").equals(tableId)) {
                continue;
            }
            for (Element row : elements(table.getElementsByTagName("tr"))) {
                List<String> cells = new ArrayList<>();
                for (Element cell : elements(row.getElementsByTagName("td"))) {
                    cells.add(cell.getTextContent().trim());
                }
                if (!cells.isEmpty()) {
                    rows.add(cells);
                }
            }
        }
        return rows;
    }

    /** id 为 tableId 的表里第一格为 firstCell 的那一行各单元格的文字；找不到时断言失败。 */
    public static List<String> rowCells(Document report, String tableId, String firstCell) {
        for (List<String> cells : rows(report, tableId)) {
            if (cells.get(0).equals(firstCell)) {
                return cells;
            }
        }
        throw new AssertionError("报告里 id 为 " + tableId + " 的表中找不到第一格为 " + firstCell + " 的行");
    }

    private static Element byId(Document report, String id) {
        for (Element element : elements(report.getElementsByTagName("*"))) {
            if (element.getAttribute("id").equals(id)) {
                return element;
            }
        }
        throw new AssertionError("报告里找不到 id 为 " + id + " 的元素");
    }

    private static List<Element> elements(NodeList nodes) {
        List<Element> elements = new ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            elements.add((Element) nodes.item(i));
        }
        return elements;
    }
}
