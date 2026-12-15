# ViaPlugin 管理命令参考

命令根：`/viaplugin`（别名 `/vp`）。控制台无需权限；玩家需要对应权限。命令实现位于 `viaplugin.paper.ViaCommand`，中英文消息位于 `src/main/resources/messages/{zh_cn,en}.yml`，语言由 `config.yml` 的 `language` 选择。

> 所有 `enable` / `disable` / `restore` 操作均**不热卸载、不热重载**插件，仅修改持久状态并在下次安全重启后生效。ViaPlugin 始终不修改原始插件 JAR。

| 命令 | 权限 | 说明 |
|---|---|---|
| `/viaplugin help` | `viaplugin.command` | 显示帮助。无参数时默认执行。 |
| `/viaplugin scan` | `viaplugin.scan` 或 `viaplugin.admin` | 重新扫描 `plugins/` 下所有插件 JAR，输出每个插件的发现数量与状态，以及按类别汇总（Agent 已转换类数、可自动转换引用、已确认不兼容、需专用补丁、潜在风险、无法安全修复）。扫描是静态分析，`NO_KNOWN_ISSUE_DETECTED` 不代表兼容性证明。 |
| `/viaplugin scan <插件>` | 同上 | 扫描指定插件并输出完整 `ScanReport.summary()`（元数据、类数量、引用、findings、disclaimer）。`<插件>` 可为 JAR 文件名（可省略 `.jar`）、插件元数据 `name` 或基名唯一前缀。 |
| `/viaplugin list` | `viaplugin.command` | 列出插件 JAR、当前状态（已转换/未发现旧版引用/存在未支持引用/已禁用处理/Agent 未加载/尚未扫描）、Agent 记录的已转换类数与未支持类数。 |
| `/viaplugin info <插件>` | `viaplugin.command` | 显示元数据（name/version/main/api-version）、SHA-256、类数、内嵌 JAR 数、扫描状态、发现数、Agent 状态及 Agent 转换计数。 |
| `/viaplugin diagnose <插件>` | `viaplugin.command` | 显示扫描 findings（分类/类型/位置/详情，最多 60 条）及 Agent 记录的未支持引用（最多 40 条）；无发现时提示“不代表已经过真实服务端验证”。 |
| `/viaplugin report` | `viaplugin.command` | 生成 `plugins/ViaPlugin/reports/report-<UTC时间>.json`，包含 Agent 快照、每个插件的完整扫描报告、Agent 统计、`runtimeVerification: "UNTESTED"` 标注与说明。报告只含静态扫描与 Agent 计数，不暗示真实服务端运行验证。 |
| `/viaplugin enable <插件>` | `viaplugin.admin` | 从 `state.json` 与 `config.yml` 的 `plugins.disabled` 中移除该插件（规范化为小写 JAR 文件名），允许下次启动时由 Agent 处理。已启用时不重复写入。 |
| `/viaplugin disable <插件>` | `viaplugin.admin` | 将插件 JAR 文件名加入 `state.json` 与 `config.yml` 的禁用列表；下次安全重启后 Agent 不再转换该插件。不会即时撤销已经加载类的转换；不热卸载插件。 |
| `/viaplugin restore <插件>` | `viaplugin.admin` | 删除该插件原始 SHA-256 对应的转换缓存条目（通过 Agent 或安全扫描缓存元数据），并从禁用列表移除、重新启用处理。原始插件 JAR 未被修改。提示需要安全重启。 |
| `/viaplugin cache` | `viaplugin.command` | 显示 `plugins/ViaPlugin/cache` 的文件数与大小，以及 Agent 快照中的缓存命中/未命中次数与 cache 开关状态。 |
| `/viaplugin cache clear` | `viaplugin.admin` | 清理 `plugins/ViaPlugin/cache` 内缓存（校验目录始终位于 ViaPlugin 数据目录内；拒绝越界路径）。清理缓存不影响正在运行的已加载类；下次启动重新生成。 |

## Tab 补全

- 第一参数：`help, scan, list, info, diagnose, report, enable, disable, restore, cache` 按前缀过滤。
- 第二参数：`scan/info/diagnose/enable/disable/restore` 补全 `plugins/` 下插件 JAR 文件名；`cache` 补全 `clear`。

## 示例

```text
/viaplugin scan
/viaplugin scan Legacy12111Nms
/viaplugin diagnose Legacy12111Nms
/viaplugin disable Legacy12111Nms
# 安全停止并重新启动服务端后生效
/viaplugin restore Legacy12111Nms
/viaplugin cache clear
/viaplugin report
```

## 状态判定（`list`）

1. 若 `state.json` 将 JAR 标为禁用 → “已禁用处理”。
2. 否则若 Agent 记录了 `classesUnsupported > 0` → “存在未支持引用”。
3. 否则若 Agent 记录了 `classesTransformed > 0` → “已转换”。
4. 否则若 Agent 记录了 `classesUnchanged > 0` → “未发现旧版引用”。
5. 否则当 Agent 不可用 → “Agent 未加载；尚未扫描”。
6. 否则显示最近一次静态扫描的 `compatibilityStatus`（如 `NO_KNOWN_ISSUE_DETECTED`、`TRANSFORMATION_OR_PATCH_REQUIRED`）。

`list` 中的状态只描述 ViaPlugin 的静态/转换观察，不等同于运行时兼容性结论。

## 安全与限制

- 所有命令在服务器主线程执行，可能对大型插件目录产生扫描开销；`report`/`scan` 会重新读取插件 JAR，不执行插件代码。
- `scan` 的 ZAP/安全限制沿用 `ViaScanner`（条目数、解压大小、压缩比、内嵌 JAR 深度、类大小、JAR 大小）。
- 目标符号索引：在真实的 Paper 服务端上，插件启动时会把当前 Paper 服务端 JAR 路径只读地设置为 `viaplugin.scan.targetJar`，以便扫描器校验 26.1.2 真实符号；开发环境则回退到 `.cache/paper-bootstrap-26.1.2/.../paper-26.1.2.jar`。
- 管理命令已在真实 Paper 26.1.2（A/B/C 集成测试的 C 组）中实际执行 `viaplugin scan/list/report`；`/viaplugin` 的其余子命令为编译/共享逻辑测试通过，未在真实服务端逐条人工操作。

## ViaDev 开发者迁移 CLI（非游戏内命令）

`build/libs/ViaDev.jar` 或 `java -cp build/libs/ViaPlugin.jar viaplugin.viadev.ViaDevCli`：

```text
ViaDev --from <paperBootstrapDir|serverJar> --to <paperBootstrapDir|serverJar>
       [--from-api <jar>] [--to-api <jar>]
       [--jar <plugin.jar[,plugin.jar...]>] [--source <dir[,dir...]>]
       [--format json|md|sarif|diff|all] [--output <dir>] [--base-name <name>]
```

- 版本输入完全由参数提供，不硬编码目标版本；bootstrap 目录会自动选择 `versions/<v>/paper-<v>.jar` 与 `libraries/` 下的 `paper-api-*.jar`。
- 输出：JSON（完整差异/受影响符号/建议/补丁预览）、Markdown、SARIF 2.1.0、`*.patch` 统一 diff 预览（`applied=false`，不修改源码）。
- Gradle：`gradlew viaDev -PviadevJar=... -PviadevSource=...`；默认读取 `.cache/paper-bootstrap-26.1.2` 与 `.cache/paper-bootstrap-26.3`。
- MCP stdio：`java -cp build/libs/ViaDev.jar viaplugin.viadev.ViaDevMcpMain`；JSON-RPC 2.0 newline-delimited；工具 `viadev_diff`、`viadev_matrix`。
- 限制：直接常量池匹配，不覆盖反射/MethodHandles/继承调用；建议为证据启发式；补丁预览仅覆盖同简单名包移动。
