# rowdiff

[![build](https://github.com/bruceKP/rowdiff/actions/workflows/build.yml/badge.svg)](https://github.com/bruceKP/rowdiff/actions/workflows/build.yml)

**一条命令核对两个数据库之间的表数据是否一致，输出 Markdown 与自包含的 HTML 差异报告。**
目前支持 MySQL 与达梦（DM8）：可以是 MySQL 对达梦（两个方向都行），也可以是两个 MySQL 之间。

**English summary.** rowdiff is a JDK 21 command-line tool that checks whether the same tables hold
the same rows in two databases, MySQL and Dameng (DM8). It compares row counts first, then a hash per
block of rows ordered by primary key, and finally the individual rows and columns that differ. It
writes a Markdown report and a self-contained HTML report. Its exit code tells a pipeline what
happened: 0 when every table matches, 1 when a table differs or is missing (even if other tables
failed), 2 when tables failed and nothing differs or is missing, or when the run itself failed.

## 报告与快速开始

下图是 HTML 报告，已经点开「展开明细」。演示数据是 MySQL 与达梦里各 10 万行相同的订单表，
目标端有 101 行被改过（约 0.1%），每行改了 4 个非主键列：

![rowdiff 的 HTML 报告：汇总、表级状态和展开后的列级差异](docs/images/report.png)

报告分三层：顶部是汇总和运行信息；中间每张表一行，写着状态、两端行数、不一致的块数、差异行数和耗时；
点「展开明细」之后是行级和列级的对照，左边源值、右边目标值。差异明细需要浏览器开启 JavaScript，
没开时看同目录的 Markdown 报告，内容相同。

Windows 上在仓库根目录执行一条命令：

```bat
scripts\demo.cmd
```

它会启动 MySQL 8 和 DM8 两个容器、`target\rowdiff.jar` 不存在时先构建、等两个数据库可以登录、往两端各造
10 万行数据、运行 rowdiff，最后用默认浏览器打开报告。前提是 JDK 21、Maven 3.9+、带 Compose v2 的 Docker，
并且本机的 3306 和 5236 端口空闲。演示数据带着差异，所以脚本最后打印 `Exit code 1` 是正常结果；
打印 `Exit code 2` 说明运行本身出了问题，原因在它上面的输出里。在一台 i5-14400F 的开发机上，
两个容器从零启动一次约 20 秒，容器已经在运行时约 11 秒。

脚本做的就是下面这几步（Windows cmd，在仓库根目录）：

```bat
docker compose up -d
mvn package
timeout /t 20 /nobreak
set DM=%USERPROFILE%\.m2\repository\com\dameng\DmJdbcDriver18\8.1.3.140\DmJdbcDriver18-8.1.3.140.jar
java -cp "target\rowdiff.jar;%DM%" io.github.brucekp.rowdiff.demo.DemoDataGenerator --url "jdbc:mysql://localhost:3306/demo?useServerPrepStmts=false&rewriteBatchedStatements=true" --user root --pass rowdiff --table orders --rows 100000 --diff-rate 0
java -cp "target\rowdiff.jar;%DM%" io.github.brucekp.rowdiff.demo.DemoDataGenerator --url jdbc:dm://localhost:5236 --user SYSDBA --pass SYSDBA --table orders --rows 100000 --diff-rate 0.001
java -cp "target\rowdiff.jar;%DM%" io.github.brucekp.rowdiff.CliMain --source-url jdbc:mysql://localhost:3306/demo --source-user root --source-pass rowdiff --target-url jdbc:dm://localhost:5236 --target-user SYSDBA --target-pass SYSDBA -t orders --out target\demo-report
start target\demo-report\report.html
```

`timeout` 那一行是在等 MySQL 完成第一次启动的初始化（本机实测约 8 秒）。如果造数那一步报
`Communications link failure`，是 MySQL 还没就绪：等一会儿，把造数和后面的命令重跑一遍即可。`scripts\demo.cmd`
没有这个问题，它只等到两个数据库能登录为止。报告写在 `target\demo-report\`，`report.html` 和 `report.md` 各一份。

上面这段是 Windows cmd 的写法，只在 Windows 上运行过。Linux 和 macOS 上做法相同，但有几处不一样：类路径的
分隔符用 `:` 而不是 `;`；路径用 `/` 而不是 `\`；驱动路径写成
`DM="$HOME/.m2/repository/com/dameng/DmJdbcDriver18/8.1.3.140/DmJdbcDriver18-8.1.3.140.jar"`，引用时写 `$DM`；
等待用 `sleep 20`；打开报告用 `open`（macOS）或 `xdg-open`（Linux）。这些系统上的写法没有运行过。

比对结束时控制台打出每张表的结果：

```text
[1/1] 表 orders 开始比对
[1/1] 表 orders 已比对 10/20 块（50%）
[1/1] 表 orders 已比对 20/20 块（100%）
[1/1] 表 orders：不一致（源 100000 行 / 目标 100000 行，不一致块 20）
表级汇总：
  orders：不一致（源 100000 行 / 目标 100000 行，不一致块 20）
共 1 张表，一致 0 张。
```

Markdown 报告可以直接贴进工单或合并请求：

```markdown
| 表 | 状态 | 源行数 | 目标行数 | 不一致块 | 差异行数 |
|---|---|---|---|---|---|
| orders | 不一致 | 100000 | 100000 | 20 | 101 |

## orders 差异明细（共 101 行）

| 类型 | 主键 | 列 | 源值 | 目标值 |
|---|---|---|---|---|
| MISMATCH | 947 | customer | customer-635 | mutated-10 |
| MISMATCH | 947 | amount | 9977.7 | 9977.71 |
| MISMATCH | 947 | status | ACTIVE | corrupted10 |
| MISMATCH | 947 | created_at | 2026-05-19 16:04:12.000 | 2026-05-19 16:04:13.010 |
```

只比 MySQL 时可以不带达梦驱动，直接 `java -jar target\rowdiff.jar ...`（MySQL 驱动在 jar 里）。
只要有一端是达梦，就必须用上面这种 `-cp` 的写法把达梦驱动带上，否则程序启动后立刻以退出码 2 结束，
错误输出会提示把它放进 `-cp` 的写法。

## 为什么做

把 MySQL 迁移到达梦，是信创改造里很常见的一类数据迁移。迁移完成后，迁移团队和验收方要回答同一个问题：
数据搬对了吗？行数对得上只能说明两边的行一样多，说明不了每一行的内容都对；而验收需要的通常不是一句
口头结论，而是一份能留档、能发出去的证据——哪张表不一致、差在哪几行、哪一列、两边的值各是什么。

手头常见的工具解决不了它：Flyway、Liquibase 管的是表结构的版本，不比对数据；迁移时顺手写的校验脚本
往往只比行数或整表的校验和，定位不到行和列，也不方便在多张表上并行。rowdiff 为这个场景而做：
一条命令跑完，结论进退出码，证据进报告。

## 它怎么比

1. **行数。** 两端各 `COUNT(*)` 一次。行数不等直接记为不一致，但后面的比对照常进行，把差异定位到具体的行。
2. **分块哈希。** 源端按主键每 5000 行（`--chunk-size`）分成一块。每一行的各列先规范化，再算一个 SHA-256 行哈希；
   一块里的行哈希按主键顺序再算成一个块摘要。两端块摘要相同的块不必再细看。
3. **行级明细。** 块摘要不同的块，两端数据按主键配对、逐列比较，给出三类明细：两端不同、仅源端有、仅目标端有，
   并列出两边的值。

每张表有四种状态：一致、不一致、表缺失、失败。一张表出的问题只影响这一张表：没有主键、主键对不上、读不到这张表的元数据、
查询中途出错，都只把这张表记为失败，其余的表照常比对。差异行数始终全量统计；明细默认每张表最多保留
1000 行（`--max-detail`），超出时报告里会注明。

## 设计决策

**行哈希在 Java 端算，不在数据库里算。** 让两个数据库各自在 SQL 里算校验和看起来省事，但两边的哈希函数、
数值和时间转字符串的规则互不相同，同一条数据会算出两个结果。rowdiff 把取回的值先规范化（去掉尾零的
Decimal、固定格式的时间、十六进制的二进制、严格区分的 NULL 与空串），再算 SHA-256，规则只存在于一份代码里，
「不一致」这个结论才可信。方言层只负责取数。

**主键 keyset 分页，不用 OFFSET。** 每一块都是 `WHERE pk > ? ORDER BY pk LIMIT n`，起点是上一块的最后一个主键，
翻到第几块代价都一样；`OFFSET` 越往后要跳过的行越多。目标端不按块号取数，而是按源端这一块的主键范围取
（大于上一块的末主键、不大于这一块的末主键），两端因此总是覆盖同一批主键，一端多出来的行不会让后面的行错位。

**表级并行用虚拟线程，查询级限流用信号量。** 每张表一个任务，跑在虚拟线程上，各自持有两端的连接。JDBC 是
阻塞调用，虚拟线程等待时不占操作系统线程。所有表的查询共用一个信号量（`--max-connections`）：一条查询执行前
取许可，结果集关闭后归还，同时压向数据库的查询数就有了上限。

**行哈希的帧编码防止歧义，并区分 NULL。** 每一列贡献一帧 `列名长度:列名:是否有值:值的十六进制`。列名带长度
前缀，各列拼接不会有歧义；值先规范化再转成十六进制，字符集里没有冒号，值吞不掉下一帧的前缀；「是否有值」
这一位把 NULL 和字符串 `"null"` 分开。

**不用 Spring、连接池和前端框架。** 依赖只有 Picocli、Jackson、Freemarker 和 JDBC 驱动。rowdiff 是跑完就退出的
一次性命令，启动要快，以后做 native-image 要省事；连接用 `DriverManager` 随用随开就够了；HTML 报告由一个
Freemarker 模板加七十来行原生 JS 渲染，样式、脚本和数据都在同一个文件里，可以当作附件直接发出去。

## 基准

3 张各 100 万行的表，MySQL → 达梦，共 300 万行，堆固定 512 MB：

| 目标端差异率 | 墙钟中位数 | 吞吐 |
|---|---|---|
| 0 | 10.259 秒 | 约 292,000 行/秒 |

这组数字有两个限定。它是在一台开发机上的容器环境里测的：数据库和 rowdiff 在同一台机器上，不含真实网络。
宿主机的状态会让复测的耗时相差约两成，小于 10% 的差别不要当成规律。环境、方法、三档差异率的完整结果和
其余局限见 [docs/benchmark.md](docs/benchmark.md)。

## 达梦驱动

达梦的 JDBC 驱动是专有二进制，不在源码仓库里，也没有打进 `rowdiff.jar`，运行时由使用者提供，和 jar 一起放进
classpath。拿到它有三条路：

1. **构建 rowdiff 时顺带下载。** `pom.xml` 以 `provided` 作用域声明了 `com.dameng:DmJdbcDriver18:8.1.3.140`，
   `mvn package` 会把它下载到本地 Maven 仓库：
   `%USERPROFILE%\.m2\repository\com\dameng\DmJdbcDriver18\8.1.3.140\DmJdbcDriver18-8.1.3.140.jar`。
2. **只下载驱动。** `mvn dependency:get -Dartifact=com.dameng:DmJdbcDriver18:8.1.3.140`，落在本机 Maven 仓库的同一个位置。
   这个坐标在 Maven 中央仓库上可以直接解析。
3. **用达梦安装介质里自带的。** 安装目录下的 `drivers/jdbc/DmJdbcDriver18.jar`（`laglangyue/dmdb8` 镜像里是
   `/opt/dmdbms/drivers/jdbc/`），把它的路径放进 classpath 即可。

本项目的测试用的是 8.1.3.140。

## 命令行参数

| 参数 | 说明（与 `--help` 逐项一致） | 默认值 |
|---|---|---|
| `--source-url` | 源库 JDBC URL | 必填 |
| `--source-user` | 源库用户名 | `root` |
| `--source-pass` | 源库密码 | 空 |
| `--target-url` | 目标库 JDBC URL | 必填 |
| `--target-user` | 目标库用户名 | `root` |
| `--target-pass` | 目标库密码 | 空 |
| `-t`, `--tables` | 待比对表，逗号分隔 | 必填 |
| `--chunk-size` | keyset 分块大小 | `5000` |
| `--max-detail` | 每表最多保留的差异明细行数 | `1000` |
| `--parallel` | 同时比对的表数（每张表使用各自的数据库连接） | `4` |
| `--max-connections` | 同时执行的数据库查询数上限 | `8` |
| `--out` | 报告输出目录 | `./rowdiff-report` |
| `--ignore-columns` | 不参与比对的列，逗号分隔，列名不区分大小写（不能包含主键列） | 空 |
| `--include-lob` | 比对大对象列（BLOB/CLOB/TEXT 等）；默认跳过，两端视为相同 | 关 |
| `-h`, `--help` | Show this help message and exit. | |
| `-V`, `--version` | Print version information and exit. | |

`-t` 和 `--ignore-columns` 可以重复给出，也都可以用逗号一次写多个。程序实际的 `--help` 输出如下：

```text
Usage: rowdiff [-hV] [--include-lob] [--chunk-size=<chunkSize>]
               [--max-connections=<maxConnections>] [--max-detail=<maxDetail>]
               [--out=<outDir>] [--parallel=<parallel>]
               [--source-pass=<sourcePass>] --source-url=<sourceUrl>
               [--source-user=<sourceUser>] [--target-pass=<targetPass>]
               --target-url=<targetUrl> [--target-user=<targetUser>]
               [--ignore-columns=<ignoreColumns>[,<ignoreColumns>...]]...
               -t=<tables>[,<tables>...] [-t=<tables>[,<tables>...]]...
核对两个数据库的数据一致性（MySQL/达梦）
      --chunk-size=<chunkSize>
                       keyset 分块大小
  -h, --help           Show this help message and exit.
      --ignore-columns=<ignoreColumns>[,<ignoreColumns>...]
                       不参与比对的列，逗号分隔，列名不区分大小写（不能包含主键
                         列）
      --include-lob    比对大对象列（BLOB/CLOB/TEXT 等）；默认跳过，两端视为相同
      --max-connections=<maxConnections>
                       同时执行的数据库查询数上限
      --max-detail=<maxDetail>
                       每表最多保留的差异明细行数
      --out=<outDir>   报告输出目录
      --parallel=<parallel>
                       同时比对的表数（每张表使用各自的数据库连接）
      --source-pass=<sourcePass>
                       源库密码
      --source-url=<sourceUrl>
                       源库 JDBC URL
      --source-user=<sourceUser>
                       源库用户名
  -t, --tables=<tables>[,<tables>...]
                       待比对表，逗号分隔
      --target-pass=<targetPass>
                       目标库密码
      --target-url=<targetUrl>
                       目标库 JDBC URL
      --target-user=<targetUser>
                       目标库用户名
  -V, --version        Print version information and exit.
```

连接地址以 `jdbc:mysql://` 或 `jdbc:dm://` 开头（`jdbc:mariadb://` 也按 MySQL 处理），其他前缀会被拒绝。
密码建议用 `--source-pass`、`--target-pass` 传，不要写进地址。地址里写了 `useSSL=false` 时，还要加上
`allowPublicKeyRetrieval=true`。这是建立连接时的限制，与比对的方向无关，造数和比对都一样：用这样的地址连接一个
还没有连接成功登录过的 MySQL 8，或者连接一个新建的、还没有登录过的账号时，会报 `Public Key Retrieval is not allowed`。
`-t` 只写表名，不支持 `库.表`（MySQL）或 `模式.表`（达梦）的写法：给的名字会被原样当成表名去找，写成 `demo.orders`
的结果是「表缺失」，哪怕这个表就在当前的库里。要比对哪个库、哪个模式里的表，由连接地址（MySQL 的库写在地址里）
和登录用户（达梦按登录用户的模式）决定。

## 退出码

| 退出码 | 含义 |
|---|---|
| 0 | 全部表一致 |
| 1 | 有表不一致，或有表缺失。同时还有比对失败的表时，仍是 1 |
| 2 | 有表比对失败，且没有任何表不一致或缺失；或者运行本身出错：参数错误、连不上数据库、读写文件失败、内存溢出这一类严重错误 |

记为「失败」的表，报告里会写明原因，例如没有主键、主键由多列组成、两端的主键列名不同、读取这张表的元数据出错。
退出码 2 的运行不一定有报告：参数错误和连不上数据库发生在比对之前，这时什么都不会写。

## 开发与测试

```bat
mvn test
mvn test "-Dtest=*Test,TableComparatorIT,CliEndToEndIT,CliParallelIT"
mvn -Pdm test
```

- `mvn test` 跑单元测试，共 122 个。
- 第二条加上三个基于 Testcontainers 的集成测试类，共 175 个，需要本机有 Docker。Maven 默认只选名字以 `Test`
  结尾的类，以 `IT` 结尾的集成测试类必须像这样显式列出。
- 第三条是达梦跨库测试，共 28 个，需要本机有达梦驱动和两个达梦实例（5236 端口大小写不敏感、5237 端口大小写敏感，
  账号都是 `SYSDBA` / `SYSDBA`，启动方式见 `docker-compose.yml` 和 `scripts/dm8-sensitive.sh`）。它不在 CI 里：
  GitHub Actions 跑的是第二条命令，见 `.github/workflows/build.yml`；打包发布前跑的也是这条命令，见
  `.github/workflows/release.yml`。

推送 `v*` 标签时，`.github/workflows/release.yml` 先跑一遍回归测试，通过后构建 `rowdiff.jar` 并附到对应的 Release 上。

## Roadmap

- **v0.2**：GraalVM native-image；Oracle、PostgreSQL 方言；方言改为通过 ServiceLoader 注册（现在按 JDBC URL 前缀选取）。
- **v0.3**：断点续跑；复合主键与无主键表。

不做的事：常驻服务、定时调度、告警，Web 管理界面，表结构的比对。

## 已知局限

- **只支持 MySQL 与达梦，只支持单列主键的表。** `jdbc:mariadb:` 开头的地址按 MySQL 方言处理，但没有在 MariaDB
  上测试过。没有主键或主键由多列组成的表记为失败，不参与比对。
- **两端的主键列名必须相同**（不区分大小写），否则这张表记为失败。
- **字符串主键在两端排序规则不同时会误报。** 分块按数据库自己的排序取数，两端的顺序不同，块摘要就对不上。
  已复现的例子：MySQL 对 MySQL，源端主键列是 `utf8mb4_bin`、目标端是 `utf8mb4_0900_ai_ci`，两边 4 行数据完全相同，
  rowdiff 报「不一致」，主键为 `D` 的那一行同时被记成仅源端有和仅目标端有；同一张表两端都用 `utf8mb4_bin` 时结果
  是一致。MySQL 对达梦的组合没有实测。
- **浮点列没有容差。** `FLOAT`、`REAL`、`DOUBLE` 列取回后转成 double，按 `Double.toString` 的文本逐字比较。实测
  （MySQL 8.0.46 → 达梦 8.1.2.114，两端写入同一个字面量）：MySQL 的 `FLOAT` 是 4 字节、达梦的 `FLOAT` 是 8 字节，
  `0.1` 一边是 `0.10000000149011612`、一边是 `0.1`；连两端都是 `DOUBLE` 时，`3.14159` 在达梦取回的是
  `3.1415900000000003`。这样的列用 `--ignore-columns` 排除，或者在迁移前改成 DECIMAL。
- **CHAR 列比较时忽略尾部的空格。** 达梦把 `CHAR(n)` 取成定长补空格的串，MySQL 取出时去掉了尾部空格。不去掉的话，
  短于声明长度的值每行都会报不一致，而尾部的空格在报告里看不见；CHAR 主键更严重，两端的键对不上，所有行都被报成
  「仅源端有」和「仅目标端有」。所以 CHAR 列的值和主键都去掉尾部的空格再比较。只去空格：中间的空格照比，VARCHAR 的
  尾部空格有意义、不去掉。是否按 CHAR 处理看源端的列定义：源端是 VARCHAR、目标端是 CHAR 的列，目标端取回的补位空格
  不会被去掉，两端数据相同也会报不一致。
- **时间列的比较和时区有关。** TIMESTAMP 列按 JVM 默认时区下的墙钟文本比较，精确到毫秒。不要在 MySQL 的地址里写与 JVM
  时区不同的 `connectionTimeZone`（旧名 `serverTimezone`）：实测 JVM 时区为 UTC 而地址里写 `Asia/Shanghai` 时，
  10 万行的时间列全部被报成相差 8 小时；地址里不写这个参数时，造数和比对在 UTC+8 或 UTC 下运行，结果相同。
- **`TINYINT(1)` 里存了 0、1 之外的值时会报不一致。** MySQL 驱动把 `TINYINT(1)` 取回成布尔值，非 0 都算真；达梦取回的是数字。
  实测（MySQL 8.0.46 的 `TINYINT(1)` 对达梦 8.1.2.114 的 `TINYINT`）：MySQL 作源端时，存了 2 或 -1 的行报不一致（`1` 对 `2`、
  `1` 对 `-1`）；达梦作源端时 0 和 1 也报不一致（`0` 对 `false`）。这样的列用 `--ignore-columns` 排除。
- **MySQL 的 `YEAR` 列取回的是日期。** `2025` 取成 `2025-01-01`。达梦没有 `YEAR` 类型（建表时会被拒绝），这一列迁移到另一端后
  如果是整数，两端数据相同也报不一致（实测 `2025-01-01` 对 `2025`）。这样的列用 `--ignore-columns` 排除。
- **`BIT(n)`（n 大于 1）与达梦的带时区偏移的时间类型比对不了。** MySQL 的 `BIT(n)`（n 大于 1）取回的是字节数组，rowdiff 把它
  当数字处理会出错，这张表记为失败。达梦的 `TIME WITH TIME ZONE`、`TIMESTAMP WITH TIME ZONE` 列：达梦作源端时按取值的字符串
  原样比较，字符串里带着时区偏移（如 `12:34:56 +08:00`），与 MySQL 取回的时间对不上，两端数据相同也报不一致；MySQL 作源端、
  而这一列在 MySQL 里是 `TIME` 时，达梦取回的值转不成时间，这张表记为失败。这样的列用 `--ignore-columns` 排除。
- **时间值的比较精度固定为毫秒。** 时间列只比较到毫秒，`DATETIME(6)`、`TIMESTAMP(6)` 这类列在微秒上的差异会被判为一致。
- **大对象列默认不比。** BLOB、CLOB、NCLOB、LONGVARCHAR、LONGVARBINARY 类型的列（按源端的列定义判断）默认跳过，
  两端视为相同；加 `--include-lob` 才参与比对。MySQL 的 `TEXT` 属于这一类。
- **只比两端都有的列。** 列按名称匹配，不区分大小写；只在一端存在的列不比对（rowdiff 不比对表结构），但会在报告的
  「未比对的列」一节里列出来：表的状态是「一致」，只说明参与比对的列一致。默认跳过的大对象列和被 `--ignore-columns`
  排除的列同样列在这一节；所有列都参与了比对时没有这一节。
- **比对期间两端不要有写入。** rowdiff 不提供一致性快照：一张表的行数、分块摘要和差异明细是先后取出来的，比对期间某一端
  有写入时，同一行可能在两次取数之间变了，报告里会出现实际上并不存在的差异。建议在停止写入或低峰时运行。
- **只测试过普通表。** 视图在元数据里没有主键，会按「无主键」记为失败（实测 MySQL 8.0.46 与达梦 8.1.2.114）；
  同义词没有测试过。
- **`--max-connections` 限制的是同时执行的查询数，不是连接数。** 每张正在比对的表占两个连接（源端、目标端各一个），
  所以比对期间的连接数约为并行表数的 2 倍；比对前读元数据时两端各用一个连接。
- **密码遮盖有边界。** 连接地址里的密码写进报告和控制台之前会换成 `****`，包括 `password=` 参数的值和
  `://用户:密码@主机` 里的密码。遮不到的情况比如下面这些：`://用户:密码@主机` 里的密码含未经 URL 编码的 `/`、`?`、
  `#`；`://用户名:密码@主机` 里的用户名含未经编码的 `@`（这时整段用户信息都不遮，密码原样留下）；地址里没有 `://`
  （这时用户信息里的密码不遮）；`password=` 的值里含未经编码的 `&`，`&` 后面的部分会原样留下；MySQL 的
  `address=(host=…)(password=…)` 写法。所以请用 `--source-pass`、`--target-pass` 传密码。
- **主键列不能写进 `--ignore-columns`。** 写进去会让整次运行报参数错误并返回 2。

## 许可

rowdiff 自身的代码以 [MIT](LICENSE) 许可发布。`rowdiff.jar` 里还打包了若干第三方组件（Picocli、Jackson、FreeMarker、
MySQL Connector/J、Protocol Buffers），它们的许可证各不相同，见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。
