# rowdiff 基准测试（100 万行 × 3 表，MySQL → 达梦）

本文的数字都是在一台开发机上实测得到的，测量方法、原始值和局限都写在下面。它没有和任何其他工具做过比较。

## 1. 环境

| 项目 | 取值 |
|---|---|
| CPU | Intel Core i5-14400F，10 核 16 线程 |
| 内存 | 32 GB |
| 主板 / 机型 | 技嘉 B760M GAMING AC DDR4 GEN5（台式机） |
| 操作系统 | Windows 11 专业版 10.0.26300，时区 China Standard Time |
| Docker Desktop | 4.101.0（Engine 29.10.1，WSL2 内核 6.18.58.1） |
| 分配给 WSL2 的资源 | 16 个 CPU、约 15.5 GiB 内存（没有 `.wslconfig`，取默认值：物理内存的一半） |
| MySQL | 镜像 `mysql:8.0`，服务端 8.0.46；容器 `rowdiff-bench-mysql`，端口 3307，库 `demo`；启动参数 `--default-time-zone=+08:00`，其余默认（`innodb_buffer_pool_size` 128 MB） |
| 达梦 | 镜像 `laglangyue/dmdb8:latest`，服务端 DM8（`03134283890-20220304-158322-10045`），大小写不敏感实例（`CASE_SENSITIVE=0`），`BUFFER=1000`（MB）；容器 `dm8`，端口 5236 |
| JDK | Microsoft OpenJDK 21.0.13.1（21.0.13.1+2-LTS） |
| 运行方式 | rowdiff 直接跑在 Windows 宿主机上；两个数据库各在一个容器里，这两个容器都没有设置 CPU / 内存上限 |
| 同机其他容器 | 另一个达梦容器 `dm8-sensitive`（同一个镜像，端口 5237，大小写敏感实例）在测量期间一直在运行，没有参与本基准 |

## 2. 方法

**数据**：三张结构相同的表 `bench_orders`、`bench_orders2`、`bench_orders3`，各 1,000,000 行，主键 `id` 从 1 到 1,000,000 连续无空洞，其余 4 列是 `VARCHAR(100)`、`DECIMAL(12,2)`、`VARCHAR(20)`、`TIMESTAMP`。MySQL 是源端，达梦是目标端。数据用造数器 `DemoDataGenerator` 生成：固定随机种子（42），差异率为 0 时两端跑同样的参数得到同样的数据；每张表在 MySQL 里约占 60 MB。

**三档差异率**：源端始终是 0 差异。每一档都用造数器把目标端的三张表整体重建一次（`--diff-rate 0`、`0.001`、`0.05`），差异只出现在目标端：被选中的行改掉 4 个非主键列，主键和行数不变。种子固定，所以每档的差异行数是确定的：

| 差异率 | 每表差异行数 | 每表有差异的块数（共 200 块） |
|---|---|---|
| 0 | 0 | 0 |
| 0.1% | 1008 | 198 |
| 5% | 50012 | 200 |

被改的行是随机分布的，所以只要有一丁点差异，几乎每个块里都有几行不一致。

**运行参数**：`--chunk-size 5000 --parallel 3 --max-connections 8`；JVM 参数 `-Xms512m -Xmx512m`（堆固定 512 MB，G1）。

**测量协议**：每一档按「重建目标端 → 预热运行 1 次（不计入结果）→ 计时运行 3 次」进行，三次取中位数。计时运行期间，用于采集进程内存的监测进程已经停止；机器上其他进程的占用情况没有记录。耗时是脚本记录的墙钟时间，从启动进程到进程退出，包含 JVM 启动；rowdiff 自己在报告里记的耗时另列一栏，它的计时范围是从建好输出目录起到全部表比对完为止，不含参数校验、生成和写入报告文件，也不含 JVM 的启动和退出。

本文的数字全部来自按这个协议完整测过一遍的一批运行。在此之前还跑过第一批（三档各 3 次、没有预热，三档中位数是 11.9、14.2、14.4 秒），只留档、不作为结果。第一批运行时，后台有一个用于采集进程内存的监测进程在定时轮询；之后的对照（0 差异数据，监测进程同样开着，三次是 9.4、10.8、9.8 秒，中位数 9.8 秒）并没有显示它拖慢计时，正式批次（监测进程已停，中位数 10.3 秒）比这组对照还慢。所以第一批偏慢属于宿主机状态带来的波动（见「局限」），不能归到监测进程上；采用后面这一批，是因为它按完整协议（含预热）测得。

**内存**：每次运行都带 `-Xlog:gc*` 写 GC 日志。本文的「峰值堆占用」取 GC 日志里各次 GC 发生前堆占用的最大值（每行形如 `332M->40M(512M)`，取箭头前的最大值）；「GC 后存活堆」取箭头后的最大值。进程级的峰值工作集和峰值提交内存，是在另外的单独运行中由一个外部小进程每 200 毫秒读一次操作系统记录的峰值得到的（这些运行只用来量内存，不取耗时），所以它不是 `scripts\benchmark.cmd` 的一部分。这个采样脚本（memsample.ps1）和计数代理一样，只保存在测量机器的证据目录里，仓库中没有，第三方无法只凭仓库复现这两个数。

## 3. 结果

### 3.1 每档的耗时与吞吐

墙钟耗时，单位秒；吞吐 = 3,000,000 行 ÷ 墙钟中位数。

| 差异率 | 第 1 次 | 第 2 次 | 第 3 次 | 墙钟中位数 | 吞吐（行/秒） | rowdiff 自报耗时（中位数） |
|---|---|---|---|---|---|---|
| 0 | 10.259 | 10.428 | 10.251 | **10.259** | 约 292,000 | 9.257 |
| 0.1% | 12.125 | 12.181 | 12.025 | **12.125** | 约 247,000 | 10.991 |
| 5% | 13.661 | 13.151 | 13.293 | **13.293** | 约 226,000 | 12.093 |

墙钟时间比 rowdiff 自报耗时多出 1.0–1.2 秒，这部分是自报耗时没有覆盖的环节（进程启动与退出、参数校验、生成并写出 Markdown 和 HTML 报告等），没有逐项拆分。

### 3.2 每张表的耗时与内存

三张表是并行比对的，每张表的耗时取自 HTML 报告里的表级耗时，下面是三次计时运行的中位数，单位秒。三张表数据相同，彼此之间的差别是运行噪声。

| 差异率 | `bench_orders` | `bench_orders2` | `bench_orders3` | 峰值堆占用（堆固定 512 MB） | GC 后存活堆（最大） | GC 停顿合计 | 进程峰值工作集 | 进程峰值提交内存 |
|---|---|---|---|---|---|---|---|---|
| 0 | 8.771 | 8.779 | 8.758 | 321–332 MB | 40 MB | 0.30–0.31 秒 | 479 MB | 710 MB |
| 0.1% | 10.376 | 10.489 | 10.403 | 335 MB | 43 MB | 0.41–0.43 秒 | 493 MB | 721 MB |
| 5% | 11.567 | 11.492 | 11.426 | 323–335 MB | 53 MB | 0.41–0.42 秒 | 473 MB | 719 MB |

内存说明：

- 9 次计时运行都没有发生 Full GC，每次运行 89–121 次 Young GC，全部停顿加起来不到半秒，占总耗时的 3%–4%。
- 峰值堆占用主要是还没回收的新生代对象，它反映的是 G1 在 512 MB 堆里允许新生代长到多大，不是 rowdiff 必须要多少内存；真正存活的数据在 GC 后不超过 53 MB。
- 进程级的两个数来自每档的预热运行（各 1 次）；在全部 18 次带采样的运行里（其中 3 次是空查询计数代理的试跑），峰值工作集在 467–493 MB 之间，峰值提交内存在 700–726 MB 之间。采样脚本只在证据目录里（见第 2 节）。

### 3.3 两个补充观察

**耗时主要取决于有差异的块数，而不是差异行数。** 补充实验：在重建成 0 差异的目标端上（这份数据此前还被带计数代理比对过一次），用一条 UPDATE 语句把 `id` 1 到 1008 这 1008 行各改掉 4 个非主键列（不是造数器随机选中的那 1008 行），使差异全部落在第一个块里，然后同样预热 1 次（不计入）、计时 3 次，三次耗时是 10.963、11.018、10.963 秒（中位数 10.963 秒）；造数器随机选中的 1008 行分散在 198 个块里时，同一批的中位数是 12.125 秒。这两组数字不在同一个时段测得，差值里包含宿主机波动。这和行级比对（L3）按块触发的做法一致：一个块只要有 1 行不一致，整块的 5000 行都要逐行比对。所以「0.1% 差异」在随机分布下已经接近行级比对的最重情形。

**查询里约三分之一是空结果。** 用一个 JDBC 计数代理跑了一次 0 差异的运行（1,000,000 行 × 3 表）：rowdiff 一共发出 1812 条查询（不含驱动内部为读取元数据发出的查询），每张表 604 条（源端 202 条，目标端 402 条），其中 606 条返回 0 行，占 33.4%。它们是：目标端每取满一块（5000 行）后，为确认这一段已经取完而多发的一条查询，每表 200 条；目标端取完源端的所有块后的一条尾部查询，每表 1 条；源端翻到末尾后的一条空页查询，每表 1 条。这 606 条空查询合计耗时约 0.88 秒（三个表的线程加在一起），摊到每个表约 0.29 秒。按带计数代理的那次运行（13.6 秒）算约占 2%，按不带代理的墙钟中位数（10.26 秒）算约占 3%，所以估计在总耗时的 1%–3% 之间；下限来自数据已经焐热的另一次计数，它的口径只计执行和读取，不含创建语句。计数代理的程序只保存在测量机器的证据目录里，仓库中没有，第三方无法只凭仓库复现这组数字。

## 4. 结论

在这台开发机上，rowdiff 核对 3 张各 100 万行的表（MySQL → 达梦，共 300 万行）全一致约需 10 秒（约 29 万行/秒），堆固定 512 MB 时峰值堆占用不超过 335 MB；目标端只要有零星差异，几乎每个块都要做行级比对，耗时增加约两到三成（0.1% 档两批都测得约 +18%；5% 档两批分别测得 +21% 和 +30%）。

## 5. 复现步骤

以下命令在仓库根目录的 cmd 里执行。前提：JDK 21、Maven 3.9、Docker Desktop，本机有一个达梦实例（5236 端口，大小写不敏感，账号 SYSDBA），达梦 JDBC 驱动已经放进本地 Maven 仓库（`%USERPROFILE%\.m2\repository\com\dameng\DmJdbcDriver18\8.1.3.140\`）。复现脚本 `scripts\benchmark.cmd` 的 MySQL 源端地址里带有 `serverTimezone=Asia/Shanghai`（`connectionTimeZone` 的旧写法）：这组数字是在 JVM 默认时区为 UTC+8 的机器上测的；在 JVM 时区不是 UTC+8 的机器上复现时去掉这个参数，否则时间列会被全部报成不一致（与 README「已知局限」里「时间列的比较和时区有关」那条一致）。同一个地址里还有 `allowPublicKeyRetrieval=true`：地址里写了 `useSSL=false` 时，连接一个还没有成功登录过的 MySQL 8（或者新建的账号）需要它，否则会报 `Public Key Retrieval is not allowed`。这个参数只影响建立连接，不影响比对过程，本文的数字不因它而变。

1. 启动 MySQL 容器并打包：

   ```bat
   docker run -d --name rowdiff-bench-mysql -p 3307:3306 -e MYSQL_ROOT_PASSWORD=rowdiff -e MYSQL_DATABASE=demo mysql:8.0 --default-time-zone=+08:00
   mvn -q package -DskipTests
   set CP=target\rowdiff.jar;%USERPROFILE%\.m2\repository\com\dameng\DmJdbcDriver18\8.1.3.140\DmJdbcDriver18-8.1.3.140.jar
   ```

2. 生成源端数据（三张表，0 差异）：

   ```bat
   java -cp "%CP%" io.github.brucekp.rowdiff.demo.DemoDataGenerator --url jdbc:mysql://localhost:3307/demo --user root --pass rowdiff --table bench_orders --rows 1000000 --diff-rate 0
   java -cp "%CP%" io.github.brucekp.rowdiff.demo.DemoDataGenerator --url jdbc:mysql://localhost:3307/demo --user root --pass rowdiff --table bench_orders2 --rows 1000000 --diff-rate 0
   java -cp "%CP%" io.github.brucekp.rowdiff.demo.DemoDataGenerator --url jdbc:mysql://localhost:3307/demo --user root --pass rowdiff --table bench_orders3 --rows 1000000 --diff-rate 0
   ```

3. 对每一档（`R` 取 `0`、`0.001`、`0.05`）：先用同样的 `--diff-rate R` 重建目标端的三张表，再预热 1 次，最后计时 3 次：

   ```bat
   java -cp "%CP%" io.github.brucekp.rowdiff.demo.DemoDataGenerator --url jdbc:dm://localhost:5236 --user SYSDBA --pass SYSDBA --table bench_orders --rows 1000000 --diff-rate R
   java -cp "%CP%" io.github.brucekp.rowdiff.demo.DemoDataGenerator --url jdbc:dm://localhost:5236 --user SYSDBA --pass SYSDBA --table bench_orders2 --rows 1000000 --diff-rate R
   java -cp "%CP%" io.github.brucekp.rowdiff.demo.DemoDataGenerator --url jdbc:dm://localhost:5236 --user SYSDBA --pass SYSDBA --table bench_orders3 --rows 1000000 --diff-rate R
   set REPEAT=1
   set BENCH_OUT=target\benchmark-warmup
   scripts\benchmark.cmd R
   set REPEAT=
   set BENCH_OUT=
   scripts\benchmark.cmd R
   ```

4. 读数：`target\benchmark\times.csv` 是每次运行的毫秒数（`rate,run,elapsed_ms,exit_code`），每次运行的输出在 `target\benchmark\rate-R\run-N\`：`report\report.md` 是报告，`console.log` 是控制台输出，`gc.log` 是 GC 日志。峰值堆占用取 `gc.log` 里形如 `Pause Young (Normal) (G1 Evacuation Pause) 332M->40M(512M)` 的各行中箭头前的最大值。`times.csv` 的 `elapsed_ms` 可能为空，这时 `exit_code` 一栏记为 `NO-TIMING`；有运行失败时脚本以退出码 2 结束（`elapsed_ms` 为空的运行同样算失败）。

本文的原始输出（报告、控制台日志、GC 日志、计时、计数代理的明细）仅保存在测量机器本地的证据目录里，没有入库。

## 6. 局限

- **同一台机器、没有真实网络。** 两个数据库和 rowdiff 都在同一台开发机上，数据库之间的往返延迟在 1–2 毫秒。真实环境里跨网络的每条查询延迟更高，耗时和第 3.3 节提到的空查询占比都会跟着变大。
- **容器里的达梦不代表生产环境。** 达梦跑在容器里，用的是镜像自带的实例配置（`BUFFER=1000` MB），没有做任何调优，也没有设置容器资源上限；MySQL 同样是默认配置（缓冲池 128 MB）。
- **宿主机状态会带来一成以上的波动。** 同样的「0 差异」负载，在其他时刻另测的几组（各 3 次）的中位数从约 9.8 秒到约 11.9 秒不等，单次最短 9.4 秒、最长 12.5 秒；连续三次运行之间的偏差多在 1%–4%，另有一组达到 10%、一组达到 15%。本文的三档是在同一个 5 分钟窗口里连续测的，档位之间的相对差别可以参考，但绝对数字在其他时间复测可能相差两成，小于 10% 的档位差别不要当成规律。
- **数据形态比较单一。** 单列整数主键、连续无空洞、两端主键范围完全一致、5 列的窄行、没有大对象列。主键有空洞、两端行数不同、宽表或大字段都会改变耗时，本文没有测。
- **差异的分布偏重。** 被改的行是随机分布的，几乎每个块都有差异，所以 0.1% 和 5% 两档都接近行级比对的最重情形；差异集中在一部分块里时会快一些（见 3.3）。
- **只测了一组参数和一个方向。** MySQL → 达梦、`--chunk-size 5000 --parallel 3 --max-connections 8`、堆固定 512 MB；其他参数组合、达梦作源端的方向都没有测。
- **没有和其他工具比较。** 本文只有 rowdiff 自己的数字。
