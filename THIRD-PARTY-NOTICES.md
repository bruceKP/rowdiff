# 第三方声明

rowdiff 自身的代码以 MIT 许可发布，见 [LICENSE](LICENSE)。`rowdiff.jar` 是把下列第三方组件一并打包的可执行文件，
这些组件的许可证与 MIT 不同，在此逐个列出。达梦的 JDBC 驱动不在此列：它是专有二进制，不在 `rowdiff.jar` 里，也不随本仓库分发。

下表中的版本号与许可证名称取自各组件发布包里的 `pom.xml`（`<licenses>` 一节）和组件 jar 自带的许可文件，逐项核对过。
许可证的全文以各项目官方发布的文本为准。

| 组件 | Maven 坐标 | 版本 | 许可证 | 项目地址 |
|---|---|---|---|---|
| Picocli | `info.picocli:picocli` | 4.7.6 | The Apache Software License, version 2.0 | <https://picocli.info> |
| Jackson：`jackson-core`、`jackson-databind`、`jackson-annotations` | `com.fasterxml.jackson.core:jackson-core` 等三个 | 2.17.2 | The Apache Software License, Version 2.0 | <https://github.com/FasterXML/jackson> |
| FreeMarker | `org.freemarker:freemarker` | 2.3.33 | Apache License, Version 2.0 | <https://freemarker.apache.org> |
| MySQL Connector/J | `com.mysql:mysql-connector-j` | 8.4.0 | The GNU General Public License, v2 with Universal FOSS Exception, v1.0 | <https://dev.mysql.com/doc/connector-j/en/> |
| Protocol Buffers（Java 运行库） | `com.google.protobuf:protobuf-java` | 3.25.1 | BSD-3-Clause | <https://github.com/protocolbuffers/protobuf> |

## 说明

- **Apache License 2.0**（Picocli、Jackson、FreeMarker）：全文见 <https://www.apache.org/licenses/LICENSE-2.0>。
  `rowdiff.jar` 里保留着一份 Apache License 2.0 的全文（`META-INF/LICENSE`）和 Jackson 的 `NOTICE` 文件。
- **MySQL Connector/J**：GNU 通用公共许可证第 2 版，并附带 Oracle 的 Universal FOSS Exception 1.0（通用自由软件例外）。
  驱动自带的 `LICENSE` 文件（Oracle 的 Licensing Information User Manual）里收录了 GPLv2 全文、这项例外的全文，以及它所用到的
  第三方软件的许可文本；这个文件原样留在 `rowdiff.jar` 的根目录下。分发包含这个驱动的 `rowdiff.jar` 时需要遵守这份许可证。
- **Protocol Buffers**：BSD 3-Clause 许可。`protobuf-java` 自己的 `pom.xml` 没有 `<licenses>` 一节，许可证声明在它的父项目
  `com.google.protobuf:protobuf-parent:3.25.1` 的 `pom.xml` 里；MySQL 驱动自带的 `LICENSE` 文件里也收录了同一份 BSD 许可文本。
  它随 MySQL 驱动一起被打进 `rowdiff.jar`（驱动在它的 `pom.xml` 里把 `protobuf-java` 声明为依赖）。
- **Jackson 内另外打包的代码**：`jackson-core` 里带有 FastDoubleParser 的一个副本（数值解析）。原项目以 MIT 许可发布
  （Copyright © 2023 Werner Randelshofer），这个副本又用到了 fast_float（MIT）与 bigint（BSD 2-Clause）中的部分代码；
  jackson-core 为它附带的许可文件 `META-INF/FastDoubleParser-LICENSE` 是 Apache License 2.0 的全文。
  这些说明原样留在 `rowdiff.jar` 的 `META-INF/FastDoubleParser-NOTICE` 和 `META-INF/thirdparty-LICENSE` 里。

## 更新这份文件

升级依赖或在 `pom.xml` 里新增依赖时，同步更新这张表。核对办法：`mvn package` 之后解开 `target/rowdiff.jar`，
按包名找出所有非 `io.github.brucekp` 的组件，再看本地 Maven 仓库里各自 `pom.xml` 的 `<licenses>` 一节和 jar 自带的许可文件。
