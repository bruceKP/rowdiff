# rowdiff 设计文档

- 日期：2026-11-29
- 状态：设计已逐节评审通过（brainstorming 对话确认），待出实施计划
- 项目性质：作品集/简历加分向开源项目；"能写进 README 的设计决策与基准数字"为一等优先级
- 仓库：`D:\ZcodeWork\rowdiff`（GitHub 主仓 + Gitee 镜像）

## 1. 一句话定位

一条命令核对两个数据库的数据一致性，输出交付级 HTML 差异报告。

## 2. 目标用户与差异化

- 目标用户：信创迁移团队、DBA、测试/交付人员（迁移完成后需要向甲方证明"数据搬对了"）。
- 差异化：
  - 云厂商 DTS 数据校验：绑定云、按量付费；
  - flyway / liquibase：只管 schema 版本，不管数据；
  - 网上散落的一次性校验脚本：无并发、无交付级报告；
  - rowdiff 的位子：开源 CLI + 达梦一等公民 + 交付级报告。

## 3. 目标与非目标

目标（v0.1）：

1. CLI 一条命令完成 MySQL ↔ 达梦 表数据一致性核对；
2. 三级比对：行数 → 分块哈希 → 行级/列级差异明细；
3. Markdown + 自包含单文件 HTML 双报告；
4. 虚拟线程表级并行 + 信号量块级限流；
5. 方言 SPI：MySQL、达梦两个实现，Oracle/PG 留扩展点。

非目标（明确写进 README，也是卖点）：

- 常驻服务、定时调度、告警（v1.0 后评估）；
- Web 管理界面；
- schema 结构深度比对（列集差异仅提示进报告，不做逐列结构 diff）；
- 复合主键、无主键表（MVP 明确拒绝并提示 roadmap）。

## 4. 产品形态与里程碑

形态：CLI（`java -jar rowdiff.jar`）。退出码 0 = 全一致 / 1 = 有差异 / 2 = 执行错误，CI 可直接使用。

- M1（约 2 个周末）：比对引擎 L1 + L2 + Markdown 报告，MySQL ↔ 达梦跑通；
- M2（约 1-2 个周末）：L3 行级/列级明细 + 交互式 HTML 报告；
- M3（约 1-2 个周末）：并行与限流打磨、基准测试、README 与文档，发 v0.1；
- v0.2（roadmap）：GraalVM native-image、Oracle/PG 方言；
- v0.3（roadmap）：断点续跑、复合主键、无主键表。

## 5. 架构与模块

```
rowdiff
├── cli        Picocli 入口、参数解析、退出码
├── engine     编排：表级并行（虚拟线程）→ 块级并行（信号量限流）
├── dialect    JDBC 方言 SPI（JDK ServiceLoader）：mysql、dm
├── report     ReportModel → Markdown 拼接 + Freemarker HTML
└── model      TableSpec / ChunkDiff / RowDiff 领域对象
```

- dialect SPI 职责：标识符 quoting、keyset 分页取数 SQL、列元数据映射。**只管取数，不管哈希。**
- 关键设计决策 D1——行哈希在 Java 端算，不在数据库端算：跨库哈希/字符串化函数语义不齐（MySQL `CRC32`、达梦函数集、Decimal/时间转字符串规则各自为政），规范化规则必须收敛在一处，"不一致"这个结论才可信。此决策写入 README。
- 数据流：参数解析 → 双端连接探测与元数据核对（两边列交集为比对范围，列不一致直接进报告）→ 生成比对计划 → 三级比对 → ReportModel → 渲染报告 + 控制台摘要。
- 依赖清单（全部）：Picocli、Jackson、Freemarker、JDBC 驱动（mysql-connector-j、达梦驱动）。不引 Spring Boot（一次性 CLI 启动快、native-image 友好，决策理由写进 README）、不引连接池（一次性运行 DriverManager 够用）、不引前端框架。

## 6. 比对引擎

### 6.1 三级比对

- L1 行数快筛：两边各一次 `COUNT(*)`；不一致只标记不中断；行数相等仍必须跑 L2（内容不同行数可能恰好相等）。
- L2 分块哈希：主键 keyset 分块（默认 5000 行/块，`--chunk-size` 可配）；每块两边拉数，Java 端逐行规范化→行哈希→按主键序聚合成块摘要；块哈希不等进 L3；块内主键集合差异直接标记。
- L3 归并明细：差异块两边数据按主键排序双指针归并——匹配行逐列比对产出列级差异，单侧独有行标 ONLY_SOURCE / ONLY_TARGET。

### 6.2 规范化与哈希规则（可信性根基，README 完整列出）

- NULL 与空串严格区分；
- Decimal：`stripTrailingZeros().toPlainString()`；
- 时间：固定 pattern，达梦/MySQL 默认精度差异可配置截断；
- 二进制列：字节哈希；BLOB/CLOB 默认跳过，`--include-lob` 开启全量比对；
- 浮点：按 `Double.toString` 语义比对，文档声明跨库二进制表示局限，提供 `--ignore-columns`；
- 行哈希：每列按 `列名=规范化值` 拼接喂同一个 SHA-256（列名前缀防拼接歧义与列错位）；块摘要 = 行哈希按主键序续喂同一个 SHA-256；
- 性能不足时换 xxHash 为优化项（基准测试素材），MVP 用 JDK 自带 SHA-256 零依赖。

### 6.3 分块与主键

- keyset pagination：`WHERE pk > ? ORDER BY pk FETCH FIRST n ROWS ONLY`，方言各自翻译（MySQL `LIMIT n`、达梦 `LIMIT n`），无 OFFSET 深翻页问题；
- MVP 仅支持单列主键表；复合主键/无主键表明确报错并提示 roadmap。

### 6.4 并发模型

- 表级：`Executors.newVirtualThreadPerTaskExecutor()`，默认并行 4 表（`--parallel`）；
- 块级：`Semaphore` 限并发查询（`--max-connections` 默认 8），防止压垮源库；
- 阻塞式 JDBC + 虚拟线程挂起是该场景主场；控制台进度：每表 x/y 块 + 最终汇总表。

### 6.5 失败隔离

- 单表/单块异常标 FAILED，不拖垮整体；表在另一侧缺失标 MISSING_TABLE；
- 达梦大小写敏感：标识符按元数据返回原样 quoting（方言实现要点，经典坑）。

## 7. 报告

- Markdown：表级汇总 + 差异明细，CI 里可贴、可进 git；
- HTML：Freemarker 渲染自包含单文件（内联 CSS/JS），可直接邮件交付；三层下钻：摘要仪表（表数/状态分布/耗时/扫描行数）→ 表级状态列表（CONSISTENT / MISMATCH / MISSING_TABLE / FAILED，附差异行数与耗时）→ 行级差异 → 列级左右对照、差异列高亮；vanilla JS + 嵌入 JSON，不引前端框架；
- 明细截断：每表默认最多展示 1000 行（`--max-detail`），统计数字始终全量。

## 8. 测试与基准

- 单测：规范化、块哈希、归并 diff 纯函数（JUnit 5）；
- 集成：Testcontainers 起 MySQL；达梦用 docker-compose 起 DM8（无官方 testcontainers 模块）；
- 数据生成器：随机 N 行 + 按注入率制造差异（0.1%、5%），集成测试与基准复用；
- 基准（README 素材）：100 万行 × 3 表，差异率 0% / 0.1% / 5% 三档，记录耗时与内存；
- demo 一键脚本：clone 后 5 分钟内跑出一份报告（作品集第一印象）。

## 9. 发布与文档

- fat jar `java -jar rowdiff.jar` 发 GitHub Release；GraalVM native-image 放 v0.2（JDBC 驱动反射配置不堵 MVP）；
- GitHub 主仓 + Gitee 镜像；MIT；GitHub Actions（build / test / release）；
- README 结构：一句话定位 → demo 截图/GIF → 3 行快速开始 → 为什么做 → 设计决策（D1 等）→ 基准数字 → roadmap。

## 10. 风险与开放问题

1. 达梦 JDBC 驱动的 Maven 坐标可达性（中央仓库非官方坐标 vs 本地 install），M1 首日验证；
2. DM8 Docker 镜像来源（官网 tar / 社区镜像），M1 首日验证；
3. 达梦实例大小写敏感初始化参数对标识符与字符串比较的影响，方言设计需覆盖两种初始化；
4. MySQL 连接时区参数（serverTimezone）对时间规范化的影响，集成测试固定配置；
5. 浮点列比对语义局限，文档明示。
