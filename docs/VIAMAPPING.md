# ViaMapping — 跨版本映射基础设施

## 第三阶段复核

受信任清单和实际包校验使用 `java -jar build/release/ViaMapping.jar manifest --pack build/release/mapping-data --validate build/release/installer-manifest-26.1.2.json`。检查安装目录的运行时信任链后重新计算完整清单，不依据清单提供的任意相对路径打开文件。支持的启动器 SHA-256、转换修订和规则版本写入清单。错误退出码非零。

[第三阶段记录](STAGE3.md) 给出了 SHA 绑定、候选审核和回滚。缺口报告按插件、类、行、符号种类、owner、名称和描述符去重。同一行的相同引用合并，缺行号时精度降低。

ViaMapping 是 ViaPlugin 的一部分（**不新建独立项目/仓库、不引入独立运行服务**），为 ViaPlugin 运行时、ViaDev 开发期版本/源码迁移分析、ViaInstaller 安装/版本包选择共享同一套版本目录、资源缓存、映射生成器、映射数据模型与验证层。所有路径相对于 ViaPlugin 项目根目录。

## 1. 当前交付范围（2026-12-15）

| 优先级 | 内容 | 状态 |
|---|---|---|
| P0 | 1.21.9 / 1.21.10 独立映射生成（`v1_21_R6` 别名，1 个真实冲突成员 `EntityItemFrame.y()I`） | **已生成并验证**（真实 Paper 服务端 C 组加载/功能探针 PASS；A/B 组对照 PASS） |
| P0 | 版本探测、CraftBukkit token/plugin.yml api-version 解析、冲突检测与 fail-closed | 已实现并测试（`MappingMultiVersionTest`、`ViaMappingAnalysisTest`） |
| P0 | 1.21.8 / 1.21.11 无回归 | 已测试（`gradlew test verifyBytecode agentTest`；真实服务端 C 组探针 PASS） |
| P1 | 统一映射模型、资源管理器、缺失符号候选/置信度/证据、覆盖率、校验层、真实 CLI | 已实现；候选仅为诊断，不进入运行时映射包 |
| P2 | 26.1/26.2/26.3 资源分析与可扩展多目标架构 | 目录与资源管理器支持全部官方存在版本；26.1.2、26.2、26.3 均已缓存并完成真实差异/资源分析（`update` 26.1.2→26.2 6,609 变更、26.1.2→26.3 11,404 变更）；**运行时 vpm-3 映射包目前仍只针对 26.1.2** |
| P3 | 1.20.x/1.21 早期旧版本 | 版本目录已记录官方存在/缺失；**未下载、未生成、未验证** |
| P4 | ViaPlugin/ViaDev/ViaInstaller 集成与打包 | 运行时 vpm-3 集成、ViaDev 共享版本缓存/差异、`ViaMapping.jar`、安装清单接口已实现；ViaInstaller 项目当前不存在，提供 manifest/查询接口与文档 |

## 2. 组件

- `src/main/java/viaplugin/viamapping/MappingGenerator.java`：离线、确定性的 vpm-3 生成器（目标索引 + 多源映射 + 冲突 + provenance）。
- `src/main/java/viaplugin/viamapping/MappingPack.java`：公共只读模型（vpm-3 及 legacy vpm-2），供分析/CLI/ViaDev/安装器使用。
- `src/main/java/viaplugin/viamapping/MappingAnalyzer.java`：覆盖率、缺失符号候选（A–F 分类、`VERIFIED/HIGH/MEDIUM/LOW/AMBIGUOUS/UNSUPPORTED`）、证据、冲突汇总、真实插件引用缺口扫描。
- `src/main/java/viaplugin/viamapping/PaperResources.java`：版本目录、资源状态、可恢复 HTTP 下载 + SHA-256 校验、离线复用、隔离 Paperclip bootstrap。
- `src/main/java/viaplugin/viamapping/ViaMappingVerifier.java`：6 层验证框架（数据完整性、符号校验、字节码、隔离 JVM、真实 Paper、真实插件功能）。
- `src/main/java/viaplugin/viamapping/ViaMappingCli.java`：真实 CLI（`versions/fetch/generate/diff/verify/coverage/diagnose/update/manifest`）。
- `src/main/java/viaplugin/viamapping/InstallerManifest.java`：供 ViaInstaller 使用的确定性安装清单/校验接口。
- 运行时：`viaplugin.mapping.MappingData`（vpm-3 + legacy vpm-2）、`MappingResolver`（多源候选一致性）、`MappingEngine`、`PluginClassTransformer`。
- 测试：`MappingMultiVersionTest`、`ViaMappingAnalysisTest`、`MappingEngineFastTest`、`MappingExternalDataTest`、`ReflectionMappingTest` 等。

## 3. vpm-3 映射包

位于 `src/main/resources/mappings/`（打包产物 `build/viamapping/pack/`，许可分离的 zip 也可通过 `gradlew release` 生成）：

| 文件 | 内容 | SHA-256（前 16 位） |
|---|---|---|
| `metadata.json` | 版本/计数/输入/provenance/冲突摘要；**无时间戳** | `88E0BB66BE75A035...` |
| `target-index.bin.gz` | 12,729 类 / 116,066 方法 / 61,108 字段（26.1.2） | `982FB2E01056B49A...` |
| `source-1.21.8.bin.gz` | 7,332 类 / 46,221 方法 / 30,182 字段；`v1_21_R5` | `79B695B4A677F1DD...` |
| `source-1.21.9.bin.gz` | 7,555 类 / 47,800 方法 / 31,113 字段；`v1_21_R6` | `8ECA92F96FCBEC2E...` |
| `source-1.21.10.bin.gz` | 7,555 类 / 47,801 方法 / 31,118 字段；`v1_21_R6` | `04639229196AE8F1...` |
| `source-1.21.11.bin.gz` | 7,732 类 / 48,886 方法 / 31,939 字段；`v1_21_R7` | `E3DF22272FB700EB...` |
| `conflicts.json` | 8,980 条冲突（70 `CLASS_TARGET_CONFLICT` + 8,910 `MEMBER_TARGET_CONFLICT`） | `72A1322D6E1A403D...` |

确定性：相同输入/工具/参数两次 `generate --no-plugins` 生成到不同目录，7 个文件 SHA-256 全部一致（metadata `88E0BB66BE75A035...`、target `982FB2E01056B49A...` 等；两次耗时 7,666ms / 7,750ms，包大小 13,952,417 字节）。`metadata.json` 不含 `timestamp/generatedAt/createdAt` 字段；资源缓存中的抓取时间只存在于 `.cache/viamapping/resources/<version>.json`，不进入映射包。

运行时规则：
- 类/成员按版本化 CraftBukkit token 锁定候选源；`v1_21_R6` 对应 `[1.21.9, 1.21.10]`。
- 候选源必须对所有被映射符号给出一致的目标；不一致 → `AMBIGUOUS_MAPPING` 并整类 `UNSUPPORTED`（fail-closed）。即使其中一个候选目标存在，也不会默认采用。
- 不从 api-version、其他适配器或日志字符串推断来源。明确的类级绑定优先于同一 JAR 的版本提示。
- `EntityItemFrame.y()I` 是 `v1_21_R6` 两个版本唯一分歧：1.21.9 → `ItemFrame.getAnalogOutput()`；1.21.10 → `ItemFrame.getRotation()`。无精确证据时拒绝，带 `1.21.9`/`1.21.10` 提示时分别正确映射。

## 4. 版本资源与目录

`src/main/resources/viamapping/versions.json` 由 PaperMC Fill API v3 查询结果生成：20 个官方存在版本（1.20.1–26.3 中选择项），并记录 `absent`：`1.20.3`、`1.21.2`、`26.1`（官方 Paper 无该版本号；26.1 系列真实版本为 26.1.1/26.1.2）。1.21.9 最新构建为 **ALPHA** 59，1.21.10 为 STABLE 130；1.21.8 STABLE 60；1.21.11 STABLE 133；26.1.2 STABLE 74；26.2 STABLE 135；26.3 STABLE 277。

缓存：`.cache/paper-bootstrap-<version>/`（paper.jar、patched `versions/<v>/paper-<v>.jar`、`paper-api-*.jar`、`META-INF/mappings/reobf.tiny`〔源版本〕）与 `.cache/viamapping/resources/<version>.json`（来源 URL、build/channel、大小、SHA-256、抓取时间、EULA 说明）。`fetch` 只在资源不完整时下载；离线模式仅接受已完整缓存资源，并明确报错。Paperclip bootstrap 始终将隔离 `eula.txt` 保持为 `false`，仅完成打补丁/依赖下载，不启动游戏服务器；真实服务器测试只在已有授权的 `test-fixtures/servers/` 隔离目录进行。

## 5. CLI

```powershell
# 在 ViaPlugin 根目录；--workspace 默认当前目录
java -jar build/libs/ViaMapping.jar versions [--json] [--workspace DIR]
java -jar build/libs/ViaMapping.jar fetch --version 1.21.10 [--offline] [--json]
java -jar build/libs/ViaMapping.jar generate --from 1.21.8,1.21.9,1.21.10,1.21.11 --to 26.1.2 --offline --output src/main/resources/mappings --report-dir build/viamapping/analysis/26.1.2 [--plugins DIR]
java -jar build/libs/ViaMapping.jar coverage --from 1.21.11 --to 26.1.2 [--pack DIR] [--json|--md] [--output FILE] [--plugins DIR]
java -jar build/libs/ViaMapping.jar verify --from 1.21.9 --to 26.1.2 [--pack DIR] [--fixture JAR] [--integration-summary FILE] [--json] [--output FILE]
java -jar build/libs/ViaMapping.jar diagnose --plugin <jar> [--source V] [--from V] [--to 26.1.2] [--json] [--output FILE]
java -jar build/libs/ViaMapping.jar diff --from 26.1.2 --to 26.3 [--offline] [--json] [--output FILE]
java -jar build/libs/ViaMapping.jar update --target 26.3 [--previous 26.1.2] [--offline] [--json]
java -jar build/libs/ViaMapping.jar manifest --pack src/main/resources/mappings --to 26.1.2 --output build/viamapping/installer-manifest-26.1.2.json
```

Gradle 包装：`gradlew viaMappingJar`、`gradlew viaMapping -PviaMappingArgs="coverage --from 1.21.11 --to 26.1.2"`、`tools/mapping/regenerate.ps1 -Offline`。退出码：`0` 成功，`1` 错误/验证失败，`2` 参数错误。`--json` 输出严格 JSON 到 stdout（人类日志不混入），便于 Agent/脚本消费。

默认 `--pack` 解析顺序：`build/viamapping/pack`（若存在）→ `src/main/resources/mappings`。注意：命令行在哪个目录运行，`--workspace` 默认就是该目录；在项目根之外调用时请显式传 `--workspace <ViaPlugin>`。

## 6. 分析模型与统计口径

- **统一条目**：`sourceVersion, kind(CLASS/METHOD/FIELD), sourceOwner/Name/Descriptor, mappedTarget..., access, confidence, evidence, validationStatus`（JSON 中的 candidates/unsupported/pluginUsage）。
- **分类 A–F**：A 仅名称变化；B 包/所属类变化；C 签名变化；D 行为/结构变化；E 目标删除；F 证据不足。
- **置信度**：`VERIFIED` 表示“目标符号在目标索引中存在（符号校验层）”，**不代表字节码/JVM/服务端/功能兼容**；`HIGH/MEDIUM/LOW/AMBIGUOUS/UNSUPPORTED` 是证据强度/候选状态，候选永远不写入运行时二进制。
- **缺失统计口径（务必区分）**：
  - `renamedClassesMissingTarget`：官方 reobf 中发生重命名且目标类不存在的数量（历史文档口径）：1.21.8=538，1.21.9=509，1.21.10=507，1.21.11=93。
  - `classesMissingTarget`：所有映射类（含 spigot==mojang 的非重命名类）中目标类不存在的总数：1.21.8=674，1.21.9=619，1.21.10=617，1.21.11=118。
  - `methodsMissingTarget` / `fieldsMissingTarget`：owner 类存在但目标成员不存在的数量：1.21.8=6,648/1,264；1.21.9=6,345/1,119；1.21.10=6,317/1,119；1.21.11=5,733/645（与历史一致）。
  - `methodsOwnerClassMissing` / `fieldsOwnerClassMissing`：owner 类本身缺失时其成员数，单独报告、不计入上面的成员缺失：1.21.8=4,706/2,353；1.21.9=4,462/2,209；1.21.10=4,462/2,209；1.21.11=420/331。
  - `symbolMappingCoverage` 是符号级比例（已验证目标符号/总映射条目），**不是插件兼容率**；未解析符号保守计为未覆盖。
- **冲突**：8,980 条跨版本目标冲突；同 token 别名冲突（1.21.9 与 1.21.10 都存在且取值不同）= **1** 条（`EntityItemFrame.y()I`）。
- 26,340 个候选与 4,878 个不支持项均未启用。历史 2,529 混有样本、重复版本和缺失维度。新统计限定十款第三方插件，4,750 个来源投影对应 1,593 个独立位置。
- `diagnose` 对旧命名空间（`net/minecraft/*`、`org/bukkit/craftbukkit/*`）引用单独计数，Bukkit API/JDK/插件引用放在 `otherNamespaceReferences`，避免把不相关引用算作映射失败。

## 7. 验证层（`verify` 命令与测试套件）

| 层 | 内容 | 当前实测（2026-12-15） |
|---|---|---|
| 1 数据完整性 | vpm-3 头部/metadata/SHA-256/二进制格式/目标与源版本 | PASS（4 个源） |
| 2 符号校验 | 目标索引存在性、缺失分类、候选/不支持统计 | PASS（所有已解析映射目标有效；缺失保守 fail-closed） |
| 3 字节码 | 用真实 fixture JAR（真实 reobf 后的 1.21.9/1.21.10/1.21.8/1.21.11 NMS 插件）做 MappingEngine 转换 + ASM `CheckClassAdapter` | PASS：每个 fixture 1 个类 transformed=1，unsupported=0，asmCheckErrors=0 |
| 4 隔离 JVM | agentTest 生成与 Agent、包摘要绑定的证据 | 共享对照，缺失或旧摘要 SKIPPED |
| 5 真实 Paper | `integrationTest -PviaGroup=C`（含新 1.21.9/1.21.10 fixture），读取 `build/test-results/integration/summary.json` | PASS：C 组含 `legacy-1.21.9-nms=ok`、`legacy-1.21.10-nms=ok` 等全部探针；A/B 组对照 PASS |
| 6 真实插件功能 | 匹配摘要、目标、TC 启动退出及全部 12 个检查 | 目标回归，不能推导来源插件修复 |

实际命令结果：
- `gradlew test`：BUILD SUCCESSFUL（含 `MappingMultiVersionTest`、`ViaMappingAnalysisTest`）。
- `gradlew test verifyBytecode agentTest`：BUILD SUCCESSFUL。
- `integrationTest -PviaGroup=A/B/C`：均 PASS；C 组使用真实 Paper 26.1.2 + ViaPlugin 字节码转换加载并执行 1.21.8/1.21.9/1.21.10/1.21.11 四个 NMS fixture。
- 四个来源的六层结果见本轮 `build/release/evidence/verify/`。层 5 只采纳匹配 C 组探针与 fixture 摘要的记录。
- 最终复核：`integrationTest -PviaGroup=ALL` 50,288ms（B/C/A 全 PASS，summary 含完整三组）；`thirdPartyTest -PtpGroup=TC` 45,228ms，12/12 functionalChecks PASS（既有 UNSUPPORTED/版本门禁告警仍存在，不是本轮新增失败）；`gradlew release` BUILD SUCCESSFUL（含 `ViaMapping.jar`、`installer-manifest-26.1.2.json`、vpm-3 `mapping-data/`）。**本轮未重跑** `e2eTest`、`thirdPartyTest TA/TB` 与 `fullTest`。
- 确定性：两次生成 SHA-256 全等（见第 3 节）。
- 性能（实测，Windows/JDK25，4 源）：生成 + 包写入约 4.2s（无分析）；CLI generate（含分析、无插件）约 7.7s；带真实插件扫描约 10.2s；target-index 映射包 13.95MB。

## 8. ViaDev / ViaInstaller 集成

- ViaDev：`ViaDevEngine.resolvePaperInput` 现支持直接传版本标签（如 `26.3`），优先复用 `.cache/paper-bootstrap-<v>`，因此 ViaDev CLI/MCP 与 ViaMapping 共用同一版本缓存与目录；`ViaMapping diff` 直接调用 `ViaDevEngine.analyze`，`ViaMapping update` 调 ViaDev 差异 + 目标资源确保；`ViaMapping diagnose/coverage` 产出 JSON 可供 ViaDev/MCP 消费。
- ViaInstaller：当前仓库不存在 ViaInstaller 项目，因此实现为**接口约定 + 可执行清单**：`manifest` 生成 `via-installer-manifest/v1`（目标版本/构建、dataVersion/formatVersion、支持源版本列表（含 token/资源/SHA-256/计数）、包文件 SHA-256/大小、冲突数/哈希、安装路径 `plugins/ViaPlugin/mappings`、代码兼容性、离线安装/回滚说明）。`InstallerManifest.validateInstalled(dir, manifest)` 提供已安装目录校验；`versions --json` 提供版本/构建/Java 要求/本地状态查询。未实现真实 ViaInstaller 安装动作，需在 ViaInstaller 项目中接入该清单接口。

## 9. 未完成与限制（诚实记录）

- **P3 旧版本**：1.20.x/1.21 早期版本仅纳入目录查询与资源管理接口，未下载 bootstrap、未生成源映射、未验证。历史 `tools/mapping/GenerateMappings.java` 是旧 vpm-2 参考实现（固定 1.21.8/1.21.11），当前管线使用 `MappingGenerator`。
- **P2 多目标**：26.1.2、26.2、26.3 的**目标资源分析与 ViaDev 差异**已支持并实际执行（26.2 已缓存/boostrap 完成，`update --target 26.2 --previous 26.1.2` = 6,609 变更/244 移除类/457 添加类；26.3 = 11,404 变更）；但运行时源→新目标映射包需要新的源映射证据，当前 vpm-3 包只验证 26.1.2；`update` 不会凭空生成新目标映射。
- 26.2 资源抓取记录：Paper 26.2 build 135 paper.jar（64,525,370 字节，SHA-256 `ef3dbc68...`）由 curl 下载（Java HttpClient 在准备环境对 fill-data 流式下载曾停在 0 字节），再经 `ViaMapping fetch --version 26.2` 跳过已校验 paper.jar 并在 34.6s 内完成隔离 Paperclip bootstrap（`eula=false`，无 reobf.tiny；26.2 不作为 vpm-3 源）。`PaperResources.download` 现已加入较短 Java 尝试 + 系统 curl 回退并保留 SHA-256 校验。26.2 仅完成目标资源/差异分析，**未生成/未验证 26.2 运行时映射包**。P3 旧版本仍只有目录。
- 候选搜索基于目标符号名称/描述符证据，只是诊断建议，可能误报；不会自动写入运行时映射。D 类（行为/内部结构变化）未实现自动语义推断。
- `diagnose`/`coverage` 的静态引用统计受 ASM 扫描范围（常量池/方法/字段引用）限制，不覆盖反射动态字符串、MethodHandles 动态名字、跨插件调用、服务端/代理注入；`unmapped` 可能是插件自引用或目标命名空间符号，需人工复核。
- CLI `verify` 的层 4（隔离 JVM）与层 6（真实插件功能）为 `SKIPPED`：层 4 由 `verifyBytecode/agentTest` 承担，层 6 的真实第三方功能仍只由已有 `thirdPartyTest/e2eTest` 结果与 `COMPATIBILITY.md` 支撑；层 4/6 只采纳匹配当前构建的证据，缺失或过期须标 SKIPPED；不把 SKIPPED 当 PASS。
- 真实服务端验证覆盖目标 26.1.2（A/B/C）与 1.21.11 基线；1.21.9/1.21.10 插件作为**源**编译/reobf 后在 26.1.2 目标上验证；没有在 1.21.9/1.21.10 服务端上运行目标插件（目标固定 26.1.2 的设计决定）。
- 许可：代码 Apache-2.0；映射数据为 GPL-3.0 来源，分发分离；正式公开发布前仍需人工法律复核（非法律意见）。
- 兼容性结论：符号/字节码层 PASS 不等于所有插件运行时兼容；未解析符号一律 fail-closed，不支持/未覆盖插件需按 `COMPATIBILITY.md` 与诊断报告处理。

## 10. 复现

```powershell
$env:JAVA_HOME = "<path-to-jdk-25>"
$root = "<path-to-ViaPlugin>"
$env:TEMP = "$root/../.cache/tmp"; $env:TMP = "$root/../.cache/tmp"; $env:GRADLE_USER_HOME = "$root/../.cache/gradle-home"
Set-Location $root
.\gradlew.bat --offline --no-daemon viaMappingJar
.\gradlew.bat --offline --no-daemon test verifyBytecode agentTest
.\gradlew.bat --offline --no-daemon integrationTest -PviaGroup=C
java -jar build\libs\ViaMapping.jar verify --from 1.21.9 --to 26.1.2 --pack src\main\resources\mappings --workspace $root
```
