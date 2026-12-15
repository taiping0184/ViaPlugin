# ViaPlugin `0.1.0-alpha.1` 发行布局与安装（Alpha）

**Alpha 预发布：不推荐用于生产服务器；不承诺兼容全部旧版插件。** 本文件由 `gradlew release` 生成到 `build/release/README.md`，是发行布局说明，**不构成法律意见**；公开分发前必须解决 [RELEASE_BLOCKERS.md](../RELEASE_BLOCKERS.md)（GPL 来源义务、第三方/测试夹具许可、名称与商标审查等）。

## 目录内容

| 文件 | 许可证 | 说明 |
|---|---|---|
| `ViaPlugin.jar` | Apache-2.0 | 运行时（Paper 插件 + Java Agent + CLI），**不含**映射数据 |
| `ViaDev.jar` | Apache-2.0 | 独立开发者迁移 CLI（不依赖映射数据）；版本标签可复用 `.cache/paper-bootstrap-<v>` |
| `ViaMapping.jar` | Apache-2.0 | 独立 ViaMapping CLI（`versions/fetch/generate/coverage/verify/diagnose/diff/update/manifest`；不内嵌映射数据；包含版本目录 `viamapping/versions.json`） |
| `installer-manifest-26.1.2.json` | Apache-2.0 | `via-installer-manifest/v1` 安装清单（launcherSha256、目标构建、源版本/资源 SHA-256、包文件 SHA-256、冲突摘要、安装路径、回滚说明） |
| `mapping-data/` | GPL-3.0 来源（非 Apache-2.0） | vpm-3 数据包（目标 26.1.2；源 1.21.8/1.21.9/1.21.10/1.21.11）；含 `LICENSE-GPL-3.0.txt` 与 provenance/哈希 |
| `ViaPlugin-mapping-data-0.1.0-alpha.1-gpl3.zip` | GPL-3.0 来源（数据部分） | 上述数据的独立压缩包（GPL 文本、provenance/第三阶段记录/说明） |
| `SHA256SUMS.txt` | Apache-2.0 清单 | `sha256sum -c`/`Get-FileHash` 可用的发行文件校验值（不包含自身与本地 evidence） |
| `LICENSE`, `LICENSES/` | 各自许可证 | Apache-2.0 全文、ASM BSD-3-Clause、GPL-3.0（数据）；第三方 notices 见 `THIRD_PARTY_NOTICES.md` |
| `README.md`（本文件）、`CHANGELOG.md`、`SECURITY.md`、`CONTRIBUTING.md`、`RELEASE_BLOCKERS.md`、`docs/` | Apache-2.0/文档 | 公开使用、构建、验证和阻塞项说明 |

开发构建 `build/libs/ViaPlugin-0.1.0-alpha.1.jar` / `ViaPlugin.jar` 内嵌 vpm-3 数据以便测试，**不是**公开代码包。正式/公开暂存使用 `build/release/` 中不含数据的代码 JAR 与独立数据包。

## 安装与回滚（仅隔离测试服）

1. 校验下载文件（`SHA256SUMS.txt`）并确认 Paper 26.1.2 build 74 启动器 SHA-256 与安装清单 `launcherSha256`（`1d70b1dab9cf4a6de615209a536f3a45a2186240253c428213ce2188ab95e5f7`）一致；不一致不要安装。
2. 将 ZIP/目录解压到本地暂存目录，运行：
   `java -jar ViaMapping.jar manifest --pack mapping-data --validate installer-manifest-26.1.2.json`
   要求退出 0 且 `valid: true`。
3. 停服并备份旧代码 JAR、`plugins/ViaPlugin/mappings/` 与清单；使用**同套**代码与清单。
4. `ViaPlugin.jar` 放 `plugins/`；`mapping-data/` 内容放 `plugins/ViaPlugin/mappings/`（直接含 `metadata.json`、`target-index.bin.gz`、`conflicts.json`、四个 `source-1.21.*.bin.gz`、`LICENSE-GPL-3.0.txt`），或用 `-Dviaplugin.mappingsDir=<绝对路径>` / `VIAPLUGIN_MAPPINGS_DIR`。
5. 启动加 Agent：`java ... -Dviaplugin.mappingsDir=plugins/ViaPlugin/mappings -javaagent:plugins/ViaPlugin.jar -jar paper-26.1.2.jar nogui`。遗漏 `-javaagent:` 时插件仍加载但不会发生转换，日志/`/viaplugin` 会提示。
6. 重启后检查日志中数据/清单 SHA-256 与清单 `metadata.json` 一致。缺失/不匹配/`AMBIGUOUS_MAPPING` fail-closed；受信任摘要固定在校验入口，**更换包必须成套更新代码/受信任摘要并复核来源与授权，不能只改 metadata**。
7. 清单校验失败保持旧版本；启动失败则停服后整组还原并重启。当前无远程更新/自动安装器；清单/摘要不是数字签名，不代替来源审核。

## 映射数据版本说明

本版读取 vpm-3（格式 3），并保留 legacy vpm-2（格式 2）读取兼容；vpm-2 只有 1.21.8/1.21.11 两个源。请检查 `metadata.json` 的 `dataVersion`/`formatVersion`，不要仅按压缩包文件名判断。数据为 GPL-3.0 来源，不能按 Apache-2.0 重新授权；见 `MAPPING_PROVENANCE.md` 与 `RELEASE_BLOCKERS.md`。

## 独立 ViaDev / ViaMapping CLI

```bash
java -jar ViaDev.jar --from 26.1.2 --to 26.3 --jar <plugin.jar> --format all --output build/viadev
java -cp ViaDev.jar viaplugin.viadev.ViaDevMcpMain
java -jar ViaMapping.jar versions --json --workspace <ViaPlugin>
java -jar ViaMapping.jar coverage --from 1.21.11 --to 26.1.2 --pack src/main/resources/mappings --json
java -jar ViaMapping.jar verify --from 1.21.9 --to 26.1.2 --pack mapping-data
java -jar ViaMapping.jar diagnose --plugin <plugin.jar> --to 26.1.2 --source 1.21.10
java -jar ViaMapping.jar diff --from 26.1.2 --to 26.3 --offline
java -jar ViaMapping.jar update --target 26.2 --previous 26.1.2 --offline
```

退出码 0/1/2；`--json` 为严格 JSON。`verify` 层 4/6 仅采纳匹配当前构建的证据，否则 `SKIPPED`；`SKIPPED` 不等于 PASS。ViaInstaller 工程不存在，仅提供清单/校验接口。

## 映射数据来源与再生成

生成器是 `src/main/java/viaplugin/viamapping/MappingGenerator.java`（`ViaMapping.jar generate` / `tools/mapping/regenerate.ps1`）；`tools/mapping/GenerateMappings.java` 仅为旧 vpm-2 参考实现。输入 Paper 服务端 jar 由用户自行获取（不随项目分发）；`generate --offline` 只读本地 `.cache/paper-bootstrap-<v>`。详见 `MAPPING_PROVENANCE.md`、`VIAMAPPING.md` 与 `tools/mapping/README.md`。
