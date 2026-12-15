# ViaPlugin 测试指南（TESTING）

## 第三阶段验收（2026-12-15）

沿用 AGENTS.md 的 JDK 和 Gradle 环境。隔离目录必须由操作者预置 EULA。下列命令均已在离线缓存上执行，发布构建使用确定的 Paper 26.1.2-74。

```powershell
.\gradlew.bat --offline thirdPartyTest -PtpGroup=TA
.\gradlew.bat --offline thirdPartyTest -PtpGroup=TB
.\gradlew.bat --offline fullTest thirdPartyTest -PtpGroup=TC viaMappingJar release --rerun-tasks --continue
.\gradlew.bat --offline integrationTest -PviaGroup=C -PviaRelease=true
java -jar build/release/ViaMapping.jar manifest --pack build/release/mapping-data --validate build/release/installer-manifest-26.1.2.json
java -Xmx1550m -jar build/release/ViaMapping.jar verify --from 1.21.9 --to 26.1.2 --pack build/release/mapping-data
java -Xmx1600m -jar build/libs/ViaMapping.jar coverage --from 1.21.11 --to 26.1.2 --pack src/main/resources/mappings --plugins test-fixtures/plugins-thirdparty --json --output build/stage3/coverage.json
node tools/mapping/audit.mjs build/stage3/coverage.json build/stage3/review.json
```

- 基线 TA/TB 和 fullTest 退出 0。最终 test 88、verifyBytecode 13、agentTest 1，失败和跳过均为 0。fullTest 退出 0。integrationTest A/B/C PASS（B 为预期失败对照），C 共 16 个正向探针。分离包 C 独立记录在 integration-release，16 个探针通过。普通 e2eTest 15/15，benchmark PASS，compatibilityTest PARTIAL，静态报告的 runtime_verification 为 SKIPPED。三组普通 thirdPartyTest 各 12 个功能检查通过。未由此推断真实第三方修复。
- verify 同样执行了 1.21.8、1.21.10 和 1.21.11。四源各六层 PASS。层 4 使用独立 JVM 测试摘要，层 5 匹配对应 JAR 哈希与当前 C 组日志，层 6 仅证明 TC 目标回归。没有有效证据须保留 SKIPPED。安装清单校验通过，篡改与缺项负例通过。
- 额外专项在已有 TAB 配置的三个隔离目录运行 `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/tab-pair.ps1 -Group TA`，组名另取 TB、TC。测试期间勿启动同组其他实例。TA PASS，TB 和 TC 的页眉包断言 FAIL，未降低验收条件。专项原始记录与常规探针分开留存。详见 [专项证据](STAGE3.md)。
- build/release/evidence 收录本轮本地报告，build/stage3 保留中间失败和修复记录。后续普通测试会更新 build/test-results，不会自动发布或提交这些目录。

最后更新：2026-12-15（真实 Paper A/B/C、第三方插件、机器人 E2E、ViaDev、release 验证完成后）。

## 1. 测试层级

| 层级 | 任务 | 内容 |
|---|---|---|
| 单元 | `gradlew test` | 映射、扫描、缓存、补丁、Agent 逻辑、ViaDev 合成 jar、外部映射目录等 |
| Level 1 | `gradlew verifyBytecode` | ASM `CheckClassAdapter`、真实 fixture 字节码转换、离线 CLI |
| Level 2 | `gradlew agentTest` | 子 JVM 加载真实 shaded JAR 作为 `-javaagent` 的隔离测试 |
| Level 3 | `gradlew compatibilityTest` | 10 个真实第三方插件的静态扫描/重映射/校验（不启动服务端） |
| Level 4 | `gradlew integrationTest` | 真实 Paper 26.1.2/1.21.11 A/B/C 对照（需隔离 eula.txt） |
| 第三方真实运行 | `gradlew thirdPartyTest -PtpGroup=TA|TB|TC` | 10 个真实开源插件在真实服务端的加载 + 命令/API 功能探针 |
| Level 5 | `gradlew e2eTest` | mineflayer 真实机器人端到端（登录/聊天/命令/移动/放置/挖掘/退出/重启持久化） |
| 微基准 | `gradlew benchmark` | 内存重映射微基准（不是游戏 MSPT/TPS） |
| 迁移助手 | `gradlew viaDev` / `java -jar ViaDev.jar` | 真实两版本 diff、受影响符号、SARIF 等（需本地 Paper 输入） |
| 合规发布 | `gradlew release` | Apache-2.0 代码 JAR + 独立 GPL-3.0 映射数据包 |
| 汇总 | `gradlew fullTest` | 调用 test/verifyBytecode/agentTest/integrationTest/e2eTest/compatibilityTest/benchmark |

状态语义：**PASS** 已实测通过；**SKIPPED** 未执行/环境不满足，**绝不等于 PASS**；**UNSUPPORTED** 为 fail-closed 明确拒绝。

## 2. Minecraft EULA 门禁

用户于 2026-12-15 授权在本项目的**隔离测试环境**内预置 `eula=true` 并启动真实测试服务端。范围仅限
`test-fixtures/servers/` 下的隔离目录；`.cache/paper-bootstrap-*/eula.txt` 保持 `eula=false`。

- 测试 harness **从不创建或修改 `eula.txt`**；隔离目录的 `eula.txt` 由操作者在用户授权下预置。
- `integrationTest` / `thirdPartyTest` / `e2eTest` 仅当隔离目录已存在 `eula=true` 的 `eula.txt`（或显式
  `--eula-consent`、`-Dviaplugin.eulaConsent=true`、`VIAPLUGIN_EULA_CONSENT=true`）时才启动服务端；没有时写出
  `SKIPPED (NOT A PASS)` 汇总并退出 0。
- 当前隔离目录（均预置 `eula=true`，不提交到 Git）：`test-fixtures/servers/{paper-1.21.11-a,paper-26.1.2-b,
  paper-26.1.2-c,thirdparty-a,thirdparty-b,thirdparty-c,e2e-c,release-smoke}`。
- `.cache/paper-bootstrap-26.3/eula.txt` 保持 `eula=false`：26.3 仅用于下载/补丁生成供 ViaDev 读取
  `versions/26.3/paper-26.3.jar`，未进入游戏世界。

## 3. 环境与命令

```powershell
$root = "<path-to-ViaPlugin>"
$env:JAVA_HOME = "<path-to-jdk-25>"
$env:TEMP = "$root\.cache\tmp"; $env:TMP = "$root\.cache\tmp"; $env:GRADLE_USER_HOME = "$root\.cache\gradle-home"
Set-Location $root
.\gradlew.bat --offline --no-daemon test verifyBytecode agentTest
.\gradlew.bat --offline --no-daemon integrationTest -PviaGroup=C -PviaTimeout=180
.\gradlew.bat --offline --no-daemon thirdPartyTest -PtpGroup=TC -PtpTimeout=240
.\gradlew.bat --offline --no-daemon e2eTest
.\gradlew.bat --offline --no-daemon viaDev -PviadevJar=test-fixtures/plugins-thirdparty/worldedit-bukkit-7.4.2.jar
.\gradlew.bat --offline --no-daemon release
.\gradlew.bat --offline --no-daemon fullTest
```

脚本：`scripts/{check-offline,build-offline,test-offline,test-server,full-test}.{ps1,sh}`；PowerShell 执行策略用
`powershell -NoProfile -ExecutionPolicy Bypass -File scripts\<name>.ps1`。`TEMP/TMP`、`GRADLE_USER_HOME` 必须指向
`.cache` 下目录（沙箱内否则 native DLL 失败）。

## 4. 实际执行结果（2026-12-15）

| 任务 | 结果 | 产物/备注 |
|---|---|---|
| `test` | 75 tests / 0 failures / 0 skipped | `build/test-results/test/` |
| `verifyBytecode` | 13 tests PASS | `build/test-results/verifyBytecode/` |
| `agentTest` | 1 test PASS | `build/test-results/agentTest/` |
| `benchmark` | PASS（微基准；约 96MB 堆） | `build/test-results/benchmark/summary.json` |
| `compatibilityTest` | 10 个插件：5 个无 unsupported；5 个 PARTIAL（ViaVersion/TAB/Skript/SkinsRestorer/WorldEdit） | `build/test-results/compatibility/summary.json` |
| `integrationTest`（ALL） | **A/B/C 全部 PASS** | `build/test-results/integration/summary.json`、`logs/paper-*.log` |
| `thirdPartyTest` TA/TB/TC | 三组均 COMPLETED，12/12 功能检查 PASS；已知问题 TA=2、TB=5、TC=5 | `build/test-results/thirdparty/summary-{TA,TB,TC}.{json,md}`、`logs/thirdparty-{a,b,c}.log` |
| `e2eTest` | **PASS 15/15** | `build/test-results/e2e/summary.json`、`logs/run{1,2}-*.log` |
| `viaDev` | 真实 26.1.2→26.3：11,404 changes、60 affected refs、5 source findings、patch 预览 1 文件 | `build/viadev/26.1.2-to-26.3.{json,md,sarif,patch}` |
| `release` | PASS | `build/release/`（含 GPL-3.0 数据包） |
| `fullTest` | **PASS**（含 A/B/C、E2E；静态兼容性仍为 PARTIAL） | 各子目录汇总 |
| release smoke（手工隔离，vpm-2） | release JAR + 外部 mappings，10 项 ok，正常停止 | `test-fixtures/servers/release-smoke/p1/release-p1.log`（不提交） |

### 4.1 PaperIntegrationMain 分组

| 组 | 服务端 | 端口 | ViaPlugin | 预期 |
|---|---|---|---|---|
| B | Paper 26.1.2 无 ViaPlugin | 25575 | 否 | `modern-baseline=ok`、`legacy-api=ok`；`legacy-reflection`/NMS 失败；`incompatible-missing` 失败 |
| C | Paper 26.1.2 + ViaPlugin | 25576 | 是（javaagent + 插件） | 10 个应成功 probe 全 `ok`；`incompatible-missing` 被拒；0 主联动错误 |
| A | Paper 1.21.11 原生基线 | 25574 | 否 | 旧 NMS/反射 `=ok`；`incompatible-missing` 为 `unexpectedly-ok`（证明 26.1.2 破坏真实存在） |

C 组全流程：预检 → 隔离目录复制（不复制/不创建 eula.txt）→ 清理 `plugins/*.jar` 并部署 ViaPlugin + fixtures →
`-javaagent` 启动 → 等待 `Done (` → 发送 `viaplugin scan/list/report`、`version` → `stop` → 分析并写 summary。
真实测试发现并修复：legacy 插件实际由 `org.bukkit.plugin.java.PluginClassLoader` 加载；CodeSource 相对 URL；
1.21.8 `ItemStack.M()` 与 1.21.11 同名成员冲突（按类 token + 插件级 hint 锁定）；旧 `ViaPlugin.jar` 未刷新（测试依赖 `build`）；
缓存 key 加入 `TRANSFORMER_REVISION`（当前 4）。

#### P1 成员反射与 MethodHandles（2026-12-15）

- Gradle `memberProbe` 编译 `test-plugins/legacy-members`，输出 `build/fixtures/legacy-members.jar`，`verifyBytecode` 和 `integrationTest` 自动依赖它。原有六个 fixture JAR 保持不变。
- `gradlew --offline fullTest thirdPartyTest -PtpGroup=TC release --continue`，另以 `-PtpGroup=TA`、`TB` 运行 `thirdPartyTest`。A 组共 8 项 ok，另有原有的 unexpectedly-ok。B 组新增 2 个 NoSuchFieldException、3 个 NoSuchMethodException，必须逐项看到对应异常。C 组 10 项 ok、0 项失败、0 行非预期链接错误。汇总使用 `integration/summary.json`。A/B 未部署 ViaPlugin 的检查及 B 预期链接失败检查标为 SKIPPED。
- 首轮 C 组新探针 2/5，短路条件后的三处局部类变量漏识别。改为允许条件跳转的顺序执行路径，仍拒绝跳转汇合点，原样复跑 5/5。详见 [逐项结果和边界](REFLECTION.md)。
- `ReflectionMappingTest` 覆盖重载、动态/共享名称、版本冲突、访问限制、只读字段、错误签名、原字节回滚、开关及幂等。映射离线再生成两次 SHA-256 一致，见 [数据来源](MAPPING_PROVENANCE.md)。旧版外部数据包应拒绝。
- 静态报告 `test-fixtures/compatibility-report.json` 中 SkinsRestorer 4 类、ViaVersion 1 类、WorldEdit 189 类发生改写并通过 ASM 校验。静态结果不能证明插件版本门禁问题得到解决。

### 4.2 ThirdPartyIntegrationMain

`-PtpGroup=TA|TB|TC`（默认 TC）；部署 `test-fixtures/plugins-thirdparty/` 的 10 个真实插件 JAR +
`test-fixtures/thirdparty-probes/worldedit-probe.jar`（WorldEdit API 方块编辑探针）。每次运行重写
`plugins/Skript/scripts/viaprobe.sk`（真实脚本命令探针）；不部署 `ViaProbeBot`（仅 e2e 使用）。真实服务端
`server.properties` 使用 `pause-when-empty-seconds=-1`（避免空服暂停导致 Chunky/命令任务不推进）。

本轮 TC 初次出现 10/12，原始控制台含 ANSI 颜色码，拆开了 TAB 与 SkinsRestorer 的帮助文本。修复解析并保留原断言，新增回归测试。现在必须启动成功、正常退出且功能检查全通过才返回 COMPLETED 和退出码 0。隔离目录自动预置 SkinsRestorer 官方支持的 `noautoupdate.txt`，避免更新固定样本。首次日志有尝试下载更新的提示，隔离 JAR 与原件 SHA-256 一致。

功能检查：`viaversion-command`、`viaversion-list`、`viabackwards-protocols`、`viarewind-protocols`、
`placeholderapi-version`、`chunky-chunk-generation`（真实完成 `Processed: N chunks (100.00%)`）、`skript-script-command`、
`tab-command`、`vault-info`、`worldedit-version`、`worldedit-block-edit`（真实 EditSession 把方块改为 STONE 并读回）、
`skinsrestorer-command-help`。已知问题采集见 summary 的 `knownIssues`。

### 4.3 E2eTestMain（mineflayer 真实机器人）

前置：隔离目录 `test-fixtures/servers/e2e-c/eula.txt` 为 `eula=true`（由操作者自行预置）；Node.js（通过
`VIAPLUGIN_NODE` 指定，或在 PATH 中提供 `node`）；`.cache/tools/vitaminmcp/node_modules/mineflayer`
（4.39.1，MIT，来自项目本地 npm 安装；也可用 `VIAPLUGIN_MINEFLAYER_PATH` 指定）。缺失时写 `SKIPPED`（NOT A PASS）。

流程：部署 ViaPlugin.jar + 5 个 fixtures（不含 `incompatible-missing`）+ `bot-probe.jar` → 启动 → 运行
`node tools/e2e/bot-e2e.mjs --port 25580 --username ViaBot --remember e2e-persist-1`（真实协议 26.1.2 / 775，
mineflayer 4.39.1）→ 机器人登录、聊天 `bot-e2e-hello`、`/botprobe give|remember|ping`、物理向前行走、在安全候选点
放置泥土并挖掘、退出 → 服务器停止 → 重启 → 检查 `state.yml` 持久化标记 `bot-persist=e2e-persist-1` 与 ViaPlugin 重新启用。
检查项 15 个，日志 `build/test-results/e2e/logs/run1-server.log`、`run1-bot.log`、`run2-server.log`。
未覆盖：容器/GUI 点击、计分板渲染、协议降级翻译、渲染客户端。VitaminMCP 本体/MCP server 未使用。

### 4.4 ViaDev / 合规 release

- `viaDev` 输入必须显式给 `--from`/`--to`（bootstrap 目录或 server jar；可选 `--from-api`/`--to-api`），不硬编码版本。
  当前缓存：`.cache/paper-bootstrap-26.1.2`、`.cache/paper-bootstrap-26.3`（26.3 build 277，server jar
  SHA-256 `7b1ede07ecd07adea3b6fa1f6438a4e05c9ad7884306f9f91529e702be66c425`）。
- `release` 产物：`build/release/ViaPlugin.jar`（无 `mappings/**`，含 Premain/Agent/Main manifest）、`ViaDev.jar`（无映射数据）、
  `mapping-data/`、`ViaPlugin-mapping-data-0.1.0-alpha.1-gpl3.zip`、`README.md`/`THIRD_PARTY_NOTICES.md`/`MAPPING_PROVENANCE.md`。
  外部映射加载顺序：`-Dviaplugin.mappingsDir` > `VIAPLUGIN_MAPPINGS_DIR` > `plugins/ViaPlugin/mappings` >
  `mapping-data`；显式目录缺少 `metadata.json` 或文件不完整时 fail-closed。
- 本轮额外验证分离版：在已有 EULA 的 `release-smoke` 中新建 `p1/plugins`，放入 release ViaPlugin.jar、五个正向 fixture、legacy-members.jar 和外部数据。使用 `-Dviaplugin.pluginsDir=p1/plugins -Dviaplugin.mappingsDir=p1/plugins/ViaPlugin/mappings -javaagent:p1/plugins/ViaPlugin.jar -jar paper.jar --plugins p1/plugins nogui` 启动，10 项 ok 后正常 stop。独立 CLI 对 legacy-members.jar 改写 11 处，二次 remap-check 两类均 UNCHANGED。两个 release 代码 JAR 均无 mappings 条目。
- MCP：`java -cp build/libs/ViaDev.jar viaplugin.viadev.ViaDevMcpMain`（stdio newline-delimited JSON-RPC 2.0；
  `initialize`/`tools/list`/`tools/call`/`ping`；工具 `viadev_diff`、`viadev_matrix`）。

## 5. 产物路径

| 路径 | 内容 |
|---|---|
| `build/libs/ViaPlugin.jar` | 开发/测试构建（内嵌映射数据；**不是正式发行包**） |
| `build/libs/ViaDev.jar` | 独立 ViaDev CLI（无映射数据） |
| `build/release/` | 合规发行布局（Apache-2.0 代码 JAR + 独立 GPL-3.0 数据包） |
| `build/test-results/integration/summary.json` / `.md`、`logs/` | A/B/C 集成结果与日志 |
| `build/test-results/thirdparty/summary-{TA,TB,TC}.json` / `.md`、`logs/` | 第三方插件真实运行结果 |
| `build/test-results/e2e/summary.json` / `.md`、`logs/` | 机器人 E2E |
| `build/test-results/{test,verifyBytecode,agentTest}` | 单元/字节码/Agent 测试 XML 结果 |
| `build/viadev/26.1.2-to-26.3.{json,md,sarif,patch}` | ViaDev 真实差异报告 |
| `build/test-results/compatibility/summary.json` / `.md` | 静态兼容性汇总 |
| `build/test-results/benchmark/summary.json` / `.md` | 微基准汇总 |
| `test-fixtures/servers/<name>/` | 隔离服务器目录（不提交；eula.txt 由操作者按用户授权预置） |

## 6. 测试 harness 代码结构

- `TestSupport.java`：CLI 解析、只读 EULA 检查、JSON、时间戳、SHA-256、环境信息。
- `PaperIntegrationMain.java`：Level 4 A/B/C runner。
- `ThirdPartyIntegrationMain.java`：10 个真实第三方插件 runner（TB/TC/TA）。
- `E2eTestMain.java`：Level 5 mineflayer 机器人 E2E（启动服务端 + 运行 `tools/e2e/bot-e2e.mjs` + 重启验证）。
- `CompatibilityTestMain.java`、`BenchmarkMain.java`：Level 3 静态兼容性、微基准。
- `test-plugins/{worldedit-probe,bot-probe}/` 源码与 `test-fixtures/thirdparty-probes/`、`test-fixtures/e2e-probes/` 产物；
  `tools/e2e/bot-e2e.mjs` 机器人脚本。
- `src/main/java/viaplugin/viadev/`：`SignatureIndex`、`VersionDiff`、`ReferenceScanner`、`ViaDevEngine`、`ViaDevCli`、
  `ViaDevMcpMain`；测试 `src/test/java/viaplugin/viadev/ViaDevEngineTest.java`。
- `scripts/lib/common.{ps1,sh}` 与 `scripts/{setup-online,check-offline,build-offline,test-offline,test-server,full-test}.{ps1,sh}`。

## 7. ViaMapping（vpm-3）测试与验证（2026-12-15 实测）

### 7.1 新增/更新的测试

- `MappingMultiVersionTest`（单元）：vpm-3 四源加载、R6 共享符号一致时解析、`EntityItemFrame.y()I` 无证据 `AMBIGUOUS_MAPPING`、显式 `1.21.9`/`1.21.10` 分别映射到 `getAnalogOutput`/`getRotation`、六个源 token 表。
- `ViaMappingAnalysisTest`（单元）：包完整性与 SHA-256 篡改检测；8,980 冲突（ItemStack M 跨版本、EntityItemFrame R6 别名唯一分歧）；四个源的缺失/覆盖计数；WorldEdit 真实插件引用缺口统计；metadata 无时间戳、四源 inputs。
- `MappingEngineFastTest`（更新）：vpm-3/format 3、四源统计、无版本证据的冲突类 fail-closed；`MappingExternalDataTest`（更新）：外部 vpm-3 加载与格式错误信息。
- 测试 JVM 堆：`tasks.withType<Test>` maxHeapSize=1536m（四源 vpm-3 在 512m 下全量 test 会 OOM）。
- 新增真实 fixture：`legacy-1.21.9-nms.jar`、`legacy-1.21.10-nms.jar`（由 `scripts/build-test-plugins.ps1` 编译自真实 1.21.9/1.21.10 server jar 并用各自 reobf.tiny 重混淆）；`deploy-B/C.txt` 与 `PaperIntegrationMain` 期望清单已加入；`api-version` 保持 `1.21`（由类内 R6 token 锁定，R6 两源一致才转换）。

### 7.2 已执行命令与结果

```powershell
# 环境：JAVA_HOME=../tools/jdk-25.0.5+8; TEMP/TMP=ViaPlugin/.cache/tmp; GRADLE_USER_HOME=ViaPlugin/.cache/gradle-home
.\gradlew.bat --offline --no-daemon test                       # BUILD SUCCESSFUL
.\gradlew.bat --offline --no-daemon test verifyBytecode agentTest  # BUILD SUCCESSFUL
.\gradlew.bat --offline --no-daemon viaMappingJar
.\gradlew.bat --offline --no-daemon integrationTest -PviaGroup=A # PASS
.\gradlew.bat --offline --no-daemon integrationTest -PviaGroup=B # PASS（新 fixture 无 ViaPlugin 时按预期失败/联动错误）
.\gradlew.bat --offline --no-daemon integrationTest -PviaGroup=C # PASS（新 fixture 探针 ok）
java -jar build\libs\ViaMapping.jar verify --from 1.21.9 --to 26.1.2 --pack src\main\resources\mappings --workspace <root>  # PASS_WITH_SKIPPED（层 4/6 SKIPPED）
java -jar build\libs\ViaMapping.jar coverage --from 1.21.11 --to 26.1.2 --no-plugins
java -jar build\libs\ViaMapping.jar diagnose --plugin test-fixtures\plugins-thirdparty\worldedit-bukkit-7.4.2.jar --to 26.1.2 --json --output build\viamapping\analysis\diagnose-worldedit.json
java -jar build\libs\ViaMapping.jar diff --from 26.1.2 --to 26.3 --offline --json --output build\viamapping\diff-26.1.2-to-26.3.json
java -jar build\libs\ViaMapping.jar update --target 26.3 --previous 26.1.2 --offline --json --output build\viamapping\update-26.3.json
```

注意：`integrationTest -PviaGroup=...` 的 summary 是单次运行结果，后一次会覆盖前一次；最终提交前应运行 `integrationTest -PviaGroup=ALL` 或按需重跑。`verify` 层 4（隔离 JVM）由 `verifyBytecode/agentTest` 承担，层 6（真实第三方插件功能）由 `thirdPartyTest/e2eTest` 与 `COMPATIBILITY.md` 报告；CLI 对这两层如实输出 `SKIPPED`，不视作 PASS。

### 7.3 实测数据（供审查）

- 生成：4 源 online/offline 缓存复用；离线两次生成 7 个包文件 SHA-256 全等；耗时 7,666ms / 7,750ms（`--no-plugins`），包大小 13,952,417 字节。
- 真实 Paper 集成（2026-12-15 本轮）：A PASS、B PASS、C PASS；C 组 probe_expectations PASS，包含 `legacy-1.21.8-nms=ok`、`legacy-1.21.9-nms=ok`、`legacy-1.21.10-nms=ok`、`legacy-1.21.11-nms=ok`、`legacy-reflection=ok`、`legacy-api=ok`、`modern-baseline=ok`；`incompatible-missing` 仍被 UNSUPPORTED。
- `verify`：1.21.8 / 1.21.9 / 1.21.10 / 1.21.11 均 `PASS_WITH_SKIPPED`；层 3 对各自 fixture classes=1 transformed=1 unsupported=0 asmCheckErrors=0；层 5 从真实 integration summary 观察到对应 probe。
- 26.3 真实 diff：`update --target 26.3 --previous 26.1.2` 读取已缓存资源，11,404 变更（与既有 ViaDev 结果一致）。
- 26.2：资源目录记录 STABLE 135、SHA-256 `ef3dbc68...`；paper.jar（64,525,370 字节）由 curl 下载并校验 SHA-256，`ViaMapping fetch --version 26.2` 跳过已校验下载并在 34,582ms 内完成隔离 Paperclip bootstrap（`eula=false`）。`update --target 26.2 --previous 26.1.2 --offline` 实测 6,609 变更（398 继承变化、1,234 字段移除、198 字段类型变化、3,074 方法移除、1,461 方法签名变化、244 移除类；byCategory API 198/CRAFTBUKKIT 2,418/NMS 2,963/OTHER 1,030；removedClasses=244/addedClasses=457）。**26.2 仅完成目标资源/差异分析，尚未生成或验证 26.2 运行时映射包**；Java HttpClient 下载曾停在 0 字节，代码已加入 curl 回退（本次 26.2 paper.jar 为手动 curl 下载后由 fetch 校验/bootstrap）。
- 第三方插件引用扫描（静态）：对 `test-fixtures/plugins-thirdparty` 10 个真实 JAR + `plugins-built` 部分样本，`pluginMissingReferences=2,529`；`diagnose` WorldEdit 选中 `1.21.11`（证据：多版本 token + 符号解析得分），旧命名空间引用统计 `mappedResolved`/`mappedMissingTarget` 见 `build/viamapping/analysis/diagnose-worldedit.json`；静态扫描不等于运行时功能通过。
- EULA：`.cache/paper-bootstrap-*/eula.txt` 保持 `eula=false`；本轮的在线操作仅为 1.21.9/1.21.10 资源下载与隔离 Paperclip bootstrap（停在 EULA 检查），未修改隔离测试服务器 `eula.txt`。
- 最终复核（本轮）：`integrationTest -PviaGroup=ALL` 50,288ms，B/C/A 三组均 PASS；`thirdPartyTest -PtpGroup=TC` 45,228ms，`summary-TC.json` 12 项 functionalChecks 全部 PASS、probes OK（TC 组的 16 条 errorsObserved 为既有的 ViaVersion/WorldEdit/SkinsRestorer UNSUPPORTED/版本提示日志，不是本轮新增失败）；`gradlew release` BUILD SUCCESSFUL，`build/release/` 含 `ViaPlugin.jar`、`ViaDev.jar`、`ViaMapping.jar`、`installer-manifest-26.1.2.json`、`mapping-data/`（vpm-3，9 个文件）、`ViaPlugin-mapping-data-0.1.0-gpl3.zip`；用 `build/release/ViaMapping.jar` 对 `build/release/mapping-data` 执行 `verify`，1.21.8/1.21.9/1.21.10/1.21.11 均 `PASS_WITH_SKIPPED`（层 3/5 PASS，层 4/6 SKIPPED）。未在本轮重跑 `e2eTest`、`thirdPartyTest TA/TB` 与 `fullTest`。

> 注：上面旧记录中的静态缺口 `2,529` 已被第三阶段去重口径 `1,593 个独立位置 / 27 种符号` 取代（见 [STAGE3](STAGE3.md)）；候选分类与冲突计数以最新 STAGE3 与 `build/stage3` 复核为准。旧记录中的 `0.1.0` 归档名在 `0.1.0-alpha.1` 中变为 `ViaPlugin-mapping-data-0.1.0-alpha.1-gpl3.zip`。

## 8. Alpha `0.1.0-alpha.1` 公开发布准备验证（2026-12-15）

- 源码/版本：版本常量与 `gradle.properties` 更新为 `0.1.0-alpha.1`；清理个人路径/工作区信息；新增 Alpha 文档、CHANGELOG/CONTRIBUTING/SECURITY/RELEASE_BLOCKERS、GitHub issue/PR 模板与 CI 修订。
- 离线本地层级（当前开发环境，含项目自建夹具）：`gradlew --offline test verifyBytecode agentTest benchmark compatibilityTest release` **BUILD SUCCESSFUL**。
  - `test`：13 个测试 XML，0 failures；`verifyBytecode`：3 个 XML，0 failures；`agentTest`：1 个 XML，0 failures；`benchmark`：PASS；`compatibilityTest`：**PARTIAL**（静态扫描 10 个本地第三方样本，存在 UNSUPPORTED 类，未启动服务端；不代表运行时失败/通过）。
  - `release`：生成 `build/release/`、`SHA256SUMS.txt`、`ViaPlugin-mapping-data-0.1.0-alpha.1-gpl3.zip`；`ViaMapping manifest --validate` 返回 `valid: true`。
- 真实 Paper 回归（当前开发环境隔离目录，非公开发行内容）：`integrationTest -PviaGroup=ALL` PASS（A/B/C，51.6s）；`thirdPartyTest` TA/TB/TC 均 COMPLETED，各 12/12 functionalChecks PASS（已知问题保持记录；TA/TB/TC 分别 41.2s/39.5s/67.0s）；`e2eTest` PASS 15/15（38.5s）。
- 已知失败项：`scripts/tab-pair.ps1 -Group TC` 退出 1（56.4s，TAB 双客户端页眉包缺失）；第三阶段记录 TA 通过、TB/TC 页眉未观察到，未在本轮重跑 TB/TC 以外的 TA/TB 双客户端专项。严格第三方插件修复数仍为 0。
- 公开暂存目录的干净副本构建/测试与校验结果、实际 SHA-256、排除文件清单记录在根目录 `RELEASE_CHECKLIST.md` 与 `RELEASE_NOTES.md`；GitHub Actions 尚未在托管 runner 执行（`RELEASE_BLOCKERS B6`）。
