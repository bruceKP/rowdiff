<#--
  自包含的单文件 HTML 报告。渲染器把输出格式设成了 HTML：这里所有 ${...} 写出的文字都会做 HTML 转义，
  唯一的例外是下面嵌入的 JSON 数据块（?no_esc），它的 < > & 已在 Java 侧换成 \u003c 等写法。
  页面文字（概览、表级状态）由本模板直接写出；差异明细由页内脚本从 JSON 渲染，只用 textContent 写入。
  写法保持 XHTML 兼容（空元素自闭合，样式与脚本用 CDATA 注释包起来），测试用 XML 解析器严格检查文档结构。
-->
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>rowdiff 校验报告</title>
<style>
/*<![CDATA[*/
  /* 背景和文字颜色写死：不写的话页面背景是透明的，在深色主题的宿主里字看不清 */
  body{font-family:system-ui,"Segoe UI","Microsoft YaHei",sans-serif;margin:24px;color:#222;background:#fff;color-scheme:light}
  code{word-break:break-all}
  table{border-collapse:collapse;width:100%}
  th,td{border:1px solid #ddd;padding:6px 10px;text-align:left;font-size:13px;vertical-align:top}
  th{background:#f6f8fa;white-space:nowrap}
  td.num{text-align:right;white-space:nowrap}
  .CONSISTENT{color:#0a7d33}.MISMATCH{color:#c0392b}.MISSING_TABLE{color:#b9770e}.FAILED{color:#8e44ad}
  .hint{color:#8a6d3b}
  tr.detail>td{background:#fafafa}
  tr.detail table td:first-child{white-space:nowrap}
  td.value{white-space:pre-wrap;word-break:break-all;font-family:ui-monospace,Consolas,monospace}
  td.source{background:#fff0f0}td.target{background:#eef8ec}
  [hidden]{display:none}
/*]]>*/
</style>
</head>
<body>
<h1>rowdiff 校验报告</h1>
<#assign statuses = [["CONSISTENT", "一致"], ["MISMATCH", "不一致"], ["MISSING_TABLE", "表缺失"], ["FAILED", "失败"]]>
<#assign scanned = 0>
<#list report.tables as table>
  <#if table.sourceRows gte 0><#assign scanned += table.sourceRows + table.targetRows></#if>
</#list>
<p id="summary">共 ${report.tables?size} 张表：<#list statuses as status>${status[1]} ${report.tables?filter(t -> t.status == status[0])?size}<#if status_has_next>，<#else>。</#if></#list>扫描行数 ${scanned?c}（源端与目标端合计）。</p>
<ul id="runInfo">
  <li>源库：<code>${report.runInfo.sourceUrl}</code></li>
  <li>目标库：<code>${report.runInfo.targetUrl}</code></li>
  <li>开始时间：${report.runInfo.startedAtMillis?number_to_datetime?iso_local}</li>
  <li>耗时：${report.runInfo.elapsedMillis?c} ms / 分块大小：${report.runInfo.chunkSize?c}</li>
  <li>Markdown 报告：<code>${report.runInfo.reportPath}</code></li>
</ul>
<#macro count number><#if number gte 0>${number?c}<#else>—</#if></#macro>
<table id="tables">
<thead><tr><th>表</th><th>状态</th><th>源行数</th><th>目标行数</th><th>不一致块</th><th>差异行数</th><th>耗时</th><th>明细</th></tr></thead>
<tbody>
<#list report.tables as table>
<tr>
  <td>${table.table}</td>
  <td class="${table.status}"><#switch table.status><#case "CONSISTENT">一致<#break><#case "MISMATCH">不一致<#break><#case "MISSING_TABLE">表缺失<#if table.error??>（${table.error}）</#if><#break><#case "FAILED">失败<#if table.error??>：${table.error}</#if><#break><#default>${table.status}</#switch></td>
  <td class="num"><@count table.sourceRows/></td>
  <td class="num"><@count table.targetRows/></td>
  <td class="num"><@count table.mismatchedChunks/></td>
  <td class="num">${table.detailsCount?c}<#if table.detailsTruncated><span class="hint">（明细已截断，只保留前 ${(table.details![])?size} 行）</span></#if></td>
  <td class="num"><#if table.elapsedMillis gt 0>${table.elapsedMillis?c} ms<#else>—</#if></td>
  <td><#if (table.details![])?size gt 0><button type="button" class="toggle" data-index="${table?index}" aria-expanded="false" aria-controls="details-${table?index}">展开明细</button><#else>—</#if></td>
</tr>
</#list>
</tbody>
</table>
<#if (report.tables?filter(t -> (t.uncompared!{})?has_content))?has_content>
<h2>未比对的列</h2>
<p>上面的状态只针对参与比对的列。下面这些列没有参与比对：</p>
<table id="uncompared">
<thead><tr><th>表</th><th>仅源端有的列</th><th>仅目标端有的列</th><th>默认跳过的大对象列</th><th>被 --ignore-columns 排除的列</th></tr></thead>
<tbody>
<#list report.tables as table>
<#if (table.uncompared!{})?has_content>
<tr>
  <td>${table.table}</td>
  <td>${(table.uncompared.onlySource![])?join("、")}</td>
  <td>${(table.uncompared.onlyTarget![])?join("、")}</td>
  <td>${(table.uncompared.lobSkipped![])?join("、")}</td>
  <td>${(table.uncompared.ignored![])?join("、")}</td>
</tr>
</#if>
</#list>
</tbody>
</table>
</#if>
<noscript><p class="hint">差异明细需要启用 JavaScript 才能展开；完整明细见同目录下的 Markdown 报告。</p></noscript>
<script type="application/json" id="reportData">${reportJson?no_esc}</script>
<script>
/*<![CDATA[*/
// 改完这段脚本后：运行 HtmlReportRendererTest，再用浏览器打开 target/html-report-sample.html，核对三件事——
// 展开和收起是否正常、截断提示是否显示、恶意数据是否按文字原样显示（测试里没有脚本引擎，这三件只能人工看）。
(function () {
  'use strict';
  var TYPE_TEXT = { ONLY_SOURCE: '仅源端有', ONLY_TARGET: '仅目标端有', MISMATCH: '两端不同' };
  var tables = JSON.parse(document.getElementById('reportData').textContent).tables || [];

  // 数据只经 textContent 写入，不拼 HTML：表名、列名、取值里的标记都按文字显示
  function element(tag, className, text) {
    var node = document.createElement(tag);
    if (className) { node.className = className; }
    node.textContent = text;
    return node;
  }

  function buildDetails(table) {
    var box = document.createElement('div');
    if (table.detailsTruncated) {
      box.appendChild(element('p', 'hint', '明细已截断：共 ' + table.detailsCount + ' 行差异，这里只列出前 '
          + table.details.length + ' 行。'));
    }
    var detail = document.createElement('table');
    var head = detail.createTHead().insertRow();
    ['类型', '主键', '列', '源值', '目标值'].forEach(function (label) {
      head.appendChild(element('th', '', label));
    });
    var body = detail.createTBody();
    table.details.forEach(function (row) {
      var type = TYPE_TEXT[row.type] || row.type;
      if (!row.columns.length) {
        // 整行只在一端存在，没有逐列的对照
        var whole = body.insertRow();
        whole.appendChild(element('td', '', type));
        whole.appendChild(element('td', '', row.pkDisplay));
        var rest = element('td', '', '');
        rest.colSpan = 3;
        whole.appendChild(rest);
        return;
      }
      row.columns.forEach(function (column) {
        var line = body.insertRow();
        line.appendChild(element('td', '', type));
        line.appendChild(element('td', '', row.pkDisplay));
        line.appendChild(element('td', '', column.column));
        line.appendChild(element('td', 'value source', column.sourceDisplay));
        line.appendChild(element('td', 'value target', column.targetDisplay));
      });
    });
    box.appendChild(detail);
    return box;
  }

  // 点「展开明细」时才为这张表生成明细行（明细最多上千行，不必在打开页面时全部生成）
  document.querySelector('#tables tbody').addEventListener('click', function (event) {
    var button = event.target.closest('button.toggle');
    if (!button) { return; }
    var index = button.getAttribute('data-index');
    var panel = document.getElementById('details-' + index);
    if (!panel) {
      panel = document.createElement('tr');
      panel.id = 'details-' + index;
      panel.className = 'detail';
      var holder = document.createElement('td');
      holder.colSpan = 8;
      holder.appendChild(buildDetails(tables[index]));
      panel.appendChild(holder);
      button.closest('tr').after(panel);
      // 新建的明细行先藏起来，下面和再次点击时一样按「切换」处理
      panel.hidden = true;
    }
    panel.hidden = !panel.hidden;
    var open = !panel.hidden;
    button.setAttribute('aria-expanded', String(open));
    button.textContent = open ? '收起明细' : '展开明细';
  });
})();
/*]]>*/
</script>
</body>
</html>
