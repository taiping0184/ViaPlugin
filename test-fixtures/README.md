# ViaPlugin test plugin fixtures

Realistic plugin JARs for exercising ViaPlugin against Paper 26.1.2. Every fixture is
compiled against the **real cached Paper server jar + Paper API jar** for its source
version; legacy fixtures are then reobfuscated `mojang -> spigot` with the **real Paper
`reobf.tiny`** of that version, exactly as a Paper 1.21.8 / 1.21.11 plugin build is.

> **No Paper/Minecraft server was launched** while producing these fixtures, and no
> Minecraft EULA was accepted. All verification here is compile-time plus static
> (`javap` / `jar` / SHA-256 / manifest) checks. Runtime behavior described below is the
> expected behavior for the server harness, not something executed by this build.

## What is where

| Path | Purpose |
| --- | --- |
| `test-plugins/<name>/src/main/java/...` | Readable plugin sources (one logical plugin per directory). |
| `test-plugins/<name>/src/main/resources/plugin.yml` | Plugin metadata (`name`, `version`, `main`, `api-version`). |
| `tools/fixtures/ReobfTool.java` | ASM 9.9.1 `ClassRemapper`-based reobf tool (`mojang -> spigot` from tiny v2). |
| `scripts/build-test-plugins.ps1` | Reproducible compile + reobf + verify + manifest + deploy-list build. |
| `test-fixtures/plugins-built/<name>.jar` | Final deployable plugin jars. |
| `test-fixtures/plugins-built/manifest.json` | Machine-readable build manifest (hashes, inputs, expectations, per-plugin details). |
| `test-fixtures/plugins-built/deploy-{A,B,C}.txt` | One jar basename per line: what the harness should deploy to each server group. |
| `test-fixtures/build/<name>/` | Intermediates (`classes/` and `*.dev.jar` pre-reobf jars), for inspection only. |

## Build

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-test-plugins.ps1
```

Optional parameters: `-JdkHome <jdk>` (defaults to `%VIAPLUGIN_JDK%`, then the workspace
`tools\jdk-25.0.5+8`), `-SkipDepsDownload`, `-SkipVerification`.

The script:

1. verifies/fetches the five ASM 9.9.1 jars into `.cache/deps/` and checks their SHA-256;
2. resolves the cached server jar, Paper API jars and `reobf.tiny` for 1.21.8, 1.21.11 and
   26.1.2 (it never contacts Mojang or Paper for server jars);
3. compiles each fixture with JDK 25 `javac --release 25` (26.1.2) or `--release 21`
   (legacy; the old server jars are Java 21 classfiles), classpath = cached server jar +
   the cached `paper-api` and its compile-time API libraries (Adventure, examination,
   option, jspecify) from that version's bootstrap `libraries/`;
4. copies `plugin.yml`, packs a dev-named jar, and for legacy fixtures runs
   `tools/fixtures/ReobfTool.java` in `java` source-file mode with ASM on the classpath;
5. writes `test-fixtures/plugins-built/<name>.jar` (deterministic ZIP timestamps; rebuilds
   produce identical jar SHA-256 values);
6. asserts with `javap -v` that the expected legacy constant-pool references are present,
   forbidden dev/other-version references are absent, the classfile major version is
   65/69, and `plugin.yml` has the expected `name`/`main`/`api-version`;
7. writes `manifest.json`, `deploy-A.txt`, `deploy-B.txt`, `deploy-C.txt`.

Last end-to-end run (two consecutive runs produced identical jar hashes, exit code 0).

## Toolchain and inputs

| Input | Version / path | SHA-256 |
| --- | --- | --- |
| JDK | Temurin `jdk-25.0.5+8` (`javac 25.0.5`), workspace `tools/jdk-25.0.5+8` | n/a |
| ASM `org.ow2.asm:asm` | 9.9.1, `.cache/deps/asm-9.9.1.jar` | `6f3828a215c920059a5efa2fb55c233d6c54ec5cadca99ce1b1bdd10077c7ddd` |
| ASM `asm-commons` | 9.9.1, `.cache/deps/asm-commons-9.9.1.jar` | `c2319e014ce7199f2b7f7d56d6bb991863168c3f4b6cd6c9f542a4937ef7ef88` |
| ASM `asm-tree` | 9.9.1, `.cache/deps/asm-tree-9.9.1.jar` | `0f3555096b720b820bbacab0b515589bee0200bee099bda14c561738ae837ba1` |
| ASM `asm-util` | 9.9.1, `.cache/deps/asm-util-9.9.1.jar` | `c5ebbbeaf68126af094b42fa4800f59bc4413abd02d95b9aefad722cd257e207` |
| ASM `asm-analysis` | 9.9.1, `.cache/deps/asm-analysis-9.9.1.jar` | `6260bffc8ec008dd1b713702c7994e2c94d188a3da5bef9e87278a16df6a7522` |
| Paper 26.1.2 server jar | `.cache/paper-bootstrap-26.1.2/versions/26.1.2/paper-26.1.2.jar` (Java 25, major 69) | `bfdb3db598e2d9b066f65e7e1a3be1acc8b11b3fa38360593375e8dd1d060dac` |
| Paper 1.21.11 server jar | `.cache/paper-bootstrap-1.21.11/versions/1.21.11/paper-1.21.11.jar` (Java 21, major 65) | `266aa45b40bb0d27f10d22a148f878bb0b6f3ed7789dbc1a55fb849abe41bd3a` |
| Paper 1.21.8 server jar | `.cache/paper-bootstrap-1.21.8/versions/1.21.8/paper-1.21.8.jar` (Java 21, major 65) | `c64fb7dbc95cd15aa0b7460a5b1e117eef5ee91c4e6fa7a8f1fe6487b6c31507` |
| 1.21.11 reobf mapping | `.cache/paper-bootstrap-1.21.11/META-INF/mappings/reobf.tiny` (`tiny 2 0 mojang spigot`, 7732 classes) | `5028247881868f33795961b8387bb1b13c018b83e4523a77c8a8d8efcd8f6fee` |
| 1.21.8 reobf mapping | `.cache/paper-bootstrap-1.21.8/META-INF/mappings/reobf.tiny` (`tiny 2 0 mojang spigot`, 7332 classes) | `1c1c48c2f6e8e7ab9b8ca0bc4e4644a76a1fe48ec57629e2bbd57f8eb38760f1` |
| 26.1.2 Paper API | `.cache/paper-bootstrap-26.1.2/libraries/io/papermc/paper/paper-api/26.1.2.build.74-stable/paper-api-26.1.2.build.74-stable.jar` | `66d38ebfcc4fde9241d925f5cf78b68cf39d93ecb9c99c263961ba7485a3c3bf` |
| 1.21.11 Paper API | `.cache/paper-bootstrap-1.21.11/libraries/io/papermc/paper/paper-api/1.21.11-R0.1-SNAPSHOT/paper-api-1.21.11-R0.1-SNAPSHOT.jar` | `c577b181c11a8674310e56c92a91e31c010b7f04c9bd10b91c3be18374401070` |
| 1.21.8 Paper API | `.cache/paper-bootstrap-1.21.8/libraries/io/papermc/paper/paper-api/1.21.8-R0.1-SNAPSHOT/paper-api-1.21.8-R0.1-SNAPSHOT.jar` | `aab18363ca5a1aaadd4e2716ee0de50bc26f352901af962177d86484baff7478` |

`manifest.json` also records the SHA-256 of every auxiliary API library jar on each
compile classpath (Adventure, examination, option, jspecify) and of each reobf mapping.

## Fixture overview

| Fixture / jar | Source / compile | Compiled against | Reobf mapping | Classfile major | Expected native behavior (no ViaPlugin) | Expected ViaPlugin behavior | Marker | Final jar SHA-256 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `modern-baseline.jar` (`ViaProbeModernBaseline`) | `--release 25`, `api-version: '26.1'`, pure Bukkit API | 26.1.2 server + 26.1.2 API | none (not reobfuscated) | 69 | Paper 26.1.2: enables, logs marker. | COMPATIBLE / UNCHANGED: no transformation; jar must stay byte-identical; plugin logs marker. | `[VIAPLUGIN-PROBE] modern-baseline=ok` | `c80978e7a1b73bc7016406abdb9305c3792b5b4fb19d1d25453b0ce6bfbd85c8` |
| `legacy-1.21.11-nms.jar` (`ViaProbeLegacy12111`) | `--release 21`, `api-version: '1.21'`, NMS + CraftBukkit (dev names in source) | 1.21.11 server + 1.21.11 API | 1.21.11 `reobf.tiny` (`v1_21_R7`) | 65 | Paper 1.21.11: runtime plugin remapper handles Spigot names; enables, logs marker. Unremapped 26.1.2: linkage failure, no `=ok`. | Remap 1.21.11 Spigot names -> 26.1.2 Mojang names; enable; logs marker. | `[VIAPLUGIN-PROBE] legacy-1.21.11-nms=ok` | `e6a3a4d037af7377ee79cefd38215b07053695177dbde207748ee1e19c5001ab` |
| `legacy-1.21.8-nms.jar` (`ViaProbeLegacy1218`) | `--release 21`, `api-version: '1.21'`, NMS + CraftBukkit (dev names in source) | 1.21.8 server + 1.21.8 API | 1.21.8 `reobf.tiny` (`v1_21_R5`) | 65 | Paper 1.21.8: enables, logs marker. Unremapped 26.1.2: linkage failure, no `=ok`. | Must pick the **1.21.8** mapping (not 1.21.11; e.g. `ak`/`N`/`M` vs `am`/`R`/`N`), remap to 26.1.2 names, enable, logs marker. | `[VIAPLUGIN-PROBE] legacy-1.21.8-nms=ok` | `70911c210bac9d8de4519d05ecdc462802b87b8f82b98a568124ca59ed075159` |
| `legacy-reflection.jar` (`ViaProbeLegacyReflection`) | `--release 21`, `api-version: '1.21'`, no direct NMS imports; one legacy NMS class-name string | 1.21.11 server + 1.21.11 API | 1.21.11 `reobf.tiny` (0 bytecode refs changed; strings untouched) | 65 | Paper 1.21.11: its runtime reflection remapper rewrites the class-name string; enables, logs marker. Unremapped 26.1.2: `ClassNotFoundException`, no `=ok`. | ViaReflection must rewrite the static class-name string `net.minecraft.nbt.NBTTagCompound` -> `net.minecraft.nbt.CompoundTag`; enables, logs marker. If ViaReflection class-name support is absent, expected failure. | `[VIAPLUGIN-PROBE] legacy-reflection=ok` | `19cee6aa4a39f3e8caccd51c8db3c836c5166234d249bda46483152074e1c3d3` |
| `incompatible-missing.jar` (`ViaProbeIncompatibleMissing`) | `--release 21`, `api-version: '1.21'`, direct NMS reference to a removed class | 1.21.11 server + 1.21.11 API | 1.21.11 `reobf.tiny` | 65 | Paper 1.21.11: links and logs `unexpectedly-ok` (fixture validity). Unremapped 26.1.2: `NoClassDefFoundError`, no marker. | UNSUPPORTED: report the missing target and do not enable/patch; marker never prints on 26.1.2. | `[VIAPLUGIN-PROBE] incompatible-missing=unexpectedly-ok` (never expected on 26.1.2) | `bb8f3b01b64fcabbb7262c17b6d6d5ba4e39da035a33d0dad5a5e210317e8735` |
| `legacy-api.jar` (`ViaProbeLegacyApi`) | `--release 21`, `api-version: '1.21'`, pure Bukkit API | 1.21.11 server + 1.21.11 API | 1.21.11 `reobf.tiny` (applied, 0 refs changed) | 65 | Paper 1.21.11: enables, logs marker. Paper 26.1.2: expected to enable unmodified (legacy `api-version` accepted; no NMS). | UNCHANGED / COMPATIBLE: no legacy references, bytecode must not be modified; plugin logs marker. | `[VIAPLUGIN-PROBE] legacy-api=ok` | `a86bf16967929c1f3c2bc1f323224935b286c1b4f2021d7ffeb4c388f4b2cc5a` |

All legacy `plugin.yml` files use `api-version: '1.21'`; the modern baseline uses
`api-version: '26.1'`. Plugin names are unique (`ViaProbe*`).

### What the fixture probe does on enable

* **`modern-baseline`** — registers a trivial `PlayerJoinEvent` listener and logs
  `Bukkit.getBukkitVersion()`/`Bukkit.getVersion()`, then the marker. Uses only `org.bukkit.*`.
  Its bytecode contains no `net/minecraft/`, `org/bukkit/craftbukkit`, `v1_21_R*` or
  `NBTTagCompound` references (asserted by the build).
* **`legacy-1.21.11-nms`** — casts `Bukkit.getServer()` to `CraftServer`, calls
  `CraftServer.getServer()` to get a real `MinecraftServer`, calls
  `getTickCount()`/`getPlayerCount()`; creates a `CompoundTag`, round-trips
  `putString`/`getString` and `putInt`/`getInt` and checks `size()`; creates
  `new ItemStack(Items.STONE, 3)`, checks `getCount()`/`isEmpty()`, calls `setCount(5)` and
  re-checks. Only then logs the marker (on any failure it logs `...=fail` and rethrows from
  `onEnable`, causing Paper to disable the plugin).
* **`legacy-1.21.8-nms`** — identical probe shape with the 1.21.8-specific expected values
  (`count = 8`, `setCount(6)`), compiled and reobfuscated with 1.21.8 artifacts.
* **`legacy-reflection`** — `Class.forName("net.minecraft.nbt.NBTTagCompound")`, public
  no-arg constructor, reflective `toString()`; logs the marker only after all three succeed.
* **`incompatible-missing`** — reads `ClickType.PICKUP` and calls `id()`, then logs
  `info(...)` with the value and the `unexpectedly-ok` marker. There is no try/catch:
  linkage failure is a raw `NoClassDefFoundError`.
* **`legacy-api`** — parses `Bukkit.getBukkitVersion()` generically (split on `-`, then on
  `.`) so both `1.21.11-R0.1-SNAPSHOT` and `26.1.x-...` formats work; logs the marker.

### Verified legacy references (`javap -v`, asserted by the build)

| Fixture | Spigot-mapped references present in final jar | Dev / other-version references absent |
| --- | --- | --- |
| `legacy-1.21.11-nms` | `org/bukkit/craftbukkit/v1_21_R7/CraftServer` (+ `getServer:()Lnet/minecraft/server/dedicated/DedicatedServer;`), `net/minecraft/server/MinecraftServer.am:()I` (`getTickCount`), `MinecraftServer.R:()I` (`getPlayerCount`), `net/minecraft/nbt/NBTTagCompound` (+ `<init>`, `a(String,String)V` = `putString`, `a(String,I)V` = `putInt`, `i(String)Optional` = `getString`, `e(String)Optional` = `getInt`, `i()I` = `size`), `net/minecraft/world/item/ItemStack` (`<init>(Lnet/minecraft/world/level/IMaterial;I)V`, `N:()I` = `getCount`, `f:()Z` = `isEmpty`, `e:(I)V` = `setCount`), `net/minecraft/world/item/Items.b:Lnet/minecraft/world/item/Item;` (`STONE`), `net/minecraft/server/level/EntityPlayer` (`ServerPlayer` class literal) | `org/bukkit/craftbukkit/CraftServer`, `net/minecraft/nbt/CompoundTag`, `net/minecraft/server/level/ServerPlayer`, `net/minecraft/world/inventory/ClickType`, `net/minecraft/world/item/Items.STONE` |
| `legacy-1.21.8-nms` | `org/bukkit/craftbukkit/v1_21_R5/CraftServer` (+ `getServer`), `MinecraftServer.ak:()I` (`getTickCount`), `MinecraftServer.N:()I` (`getPlayerCount`), `NBTTagCompound` (same method names as 1.21.11), `ItemStack` (`<init>(Lnet/minecraft/world/level/IMaterial;I)V`, `M:()I` = `getCount`, `f:()Z`, `e:(I)V`), `Items.b` (`STONE`), `EntityPlayer` | `org/bukkit/craftbukkit/CraftServer`, `net/minecraft/nbt/CompoundTag`, `ServerPlayer`, `ClickType`, `v1_21_R7`, `MinecraftServer.am:()I`, `MinecraftServer.R:()I`, `ItemStack.N:()I`, `Items.STONE` |
| `legacy-reflection` | String constant `net.minecraft.nbt.NBTTagCompound`; calls `java/lang/Class.forName(String)` and `java/lang/reflect/Method.invoke` | no `net/minecraft/` class refs, no `org/bukkit/craftbukkit` refs, no `NBTTagCompound.a/i/e` method-ref strings |
| `incompatible-missing` | `net/minecraft/world/inventory/InventoryClickType`, field ref `InventoryClickType.a:Lnet/minecraft/world/inventory/InventoryClickType;` (`PICKUP`), method ref `InventoryClickType.a:()I` (`id`) | `net/minecraft/world/inventory/ClickType` |
| `legacy-api` | only Bukkit/JDK refs (`Bukkit.getBukkitVersion`, `String.split`); reobf changed 0 class/method/field refs | `net/minecraft/`, `net.minecraft.`, `org/bukkit/craftbukkit`, `v1_21_R*`, `NBTTagCompound`, `InventoryClickType` |
| `modern-baseline` | only Bukkit/JDK refs (`JavaPlugin`, `Bukkit.getBukkitVersion`, `PlayerJoinEvent`, ...) | `net/minecraft/`, `net.minecraft.`, `org/bukkit/craftbukkit`, `v1_21_R*`, `NBTTagCompound`, `MinecraftServer`, `InventoryClickType` |

Reobf summaries printed by `ReobfTool` on the last build:

* `legacy-1.21.11-nms`: `classesRemapped=1 classRefsChanged=15 methodRefsChanged=16 fieldRefsChanged=1` (mapping: 7732 classes / 48886 method keys / 31939 field keys).
* `legacy-1.21.8-nms`: `classesRemapped=1 classRefsChanged=15 methodRefsChanged=16 fieldRefsChanged=1` (mapping: 7332 classes / 46221 method keys / 30182 field keys).
* `legacy-reflection` and `legacy-api`: `classesRemapped=1`, `classRefsChanged=0 methodRefsChanged=0 fieldRefsChanged=0`.
* `incompatible-missing`: `classesRemapped=1 classRefsChanged=3 methodRefsChanged=1 fieldRefsChanged=1`.

The mapping target existence in 26.1.2 was checked with `javap` against
`paper-26.1.2.jar`: `MinecraftServer.getTickCount()/getPlayerCount()`,
`CompoundTag.putString/putInt/getString/getInt/size`, `ItemStack(ItemLike,int)`,
`ItemStack.getCount/setCount/isEmpty`, `Items.STONE`, `net.minecraft.world.level.ItemLike`,
`net.minecraft.server.level.ServerPlayer`, and `org.bukkit.craftbukkit.CraftServer.getServer()`
all exist. In 26.1.2, CraftBukkit is unversioned (`org/bukkit/craftbukkit/...`), so a
Spigot-mapped `v1_21_R7`/`v1_21_R5` reference must resolve to the unversioned 26.1.2 class.

## Probe limitations and design notes

1. **`ServerPlayer.getStats()` is not invoked.** In 1.21.11 `reobf.tiny`,
   `ServerPlayer.getStats` maps to `K` (`()Lnet/minecraft/stats/ServerStatsCounter;`), and
   `ServerPlayer.getStats()` exists in 26.1.2. However a real `ServerPlayer` instance cannot
   exist without an online player / running server world, and these fixtures must log on
   enable with no player online. Enabling a player join would make the probe depend on a
   client. Therefore renamed-method invocation on real NMS instances is covered by
   `MinecraftServer.getTickCount/getPlayerCount`, `CompoundTag` methods and `ItemStack`
   methods; `ServerPlayer` is only referenced as a class literal
   (`EntityPlayer` -> `ServerPlayer`), which still exercises the class mapping.
2. **`legacy-reflection` tests class-name strings only.** `Class.forName("net.minecraft.nbt.NBTTagCompound")`
   is rewritten by class-name reflection support. Reflective method/field *name* strings
   (for example `getMethod("a", ...)` or `getMethod("K", ...)`) are not statically reliable
   and are deliberately avoided: the only reflective method invoked is `toString()`, whose
   name is identical on 1.21.11 Spigot `NBTTagCompound` and 26.1.2 Mojang `CompoundTag`,
   plus the public no-arg constructor. If ViaReflection does not rewrite class-name
   strings, this fixture is expected to fail on 26.1.2 with
   `ClassNotFoundException: net.minecraft.nbt.NBTTagCompound` (the plugin catches it, logs
   `[VIAPLUGIN-PROBE] legacy-reflection=fail`, and rethrows).
3. **Native 1.21.11/1.21.8 behavior relies on Paper's own runtime plugin remapper.** The
   1.21.11 server jar contains `io/papermc/paper/pluginremap/PluginRemapper`,
   `.../reflect/ReflectionRemapper`, `.../reflect/PaperReflection`, etc.; those classes are
   absent from the 26.1.2 server jar (observed by class-list diff). This matches the fixture
   contract: Spigot-mapped legacy jars are the normal input on 1.21.x and are exactly what
   26.1.2 no longer remaps for itself.
4. **Removed symbol used by `incompatible-missing`.** By diffing the 1.21.11 and 26.1.2
   class lists, `net/minecraft/world/inventory/ClickType` (1.21.11 Spigot name
   `net/minecraft/world/inventory/InventoryClickType`) exists in both the 1.21.11 and
   1.21.8 jars, is mapped by `reobf.tiny`, and has no class (under either name) in
   `paper-26.1.2.jar` (verified with `jar tf` and `javap`). The fixture reads the enum
   constant `PICKUP` and calls `id()`. Other genuinely removed/renamed 1.21.11 NMS classes
   found in the same scan include `net/minecraft/world/ContainerListener`
   (`IInventoryListener`), `net/minecraft/world/item/crafting/TransmuteResult`,
   `net/minecraft/world/level/BlockAndTintGetter` (`IBlockLightAccess`), and
   `net/minecraft/world/level/block/FarmBlock` (`BlockSoil`) — not used here, but available
   if another removed-symbol fixture is wanted. (Some removals are Mojang renames with no
   mapping in `reobf.tiny`; ViaPlugin must still report them UNSUPPORTED rather than emit a
   missing target.)
5. **`legacy-api` is an optional extra.** It is pure Bukkit API with `api-version: '1.21'`
   and was reobfuscated with 1.21.11 mappings, changing zero references. Its runtime
   behavior on 26.1.2 (accepting legacy `api-version: 1.21`) was **not** verified by
   launching a server; Paper's `CraftServer` validates against a configurable `minimum-api`
   setting. If a harness wants only the five required fixtures, exclude `legacy-api.jar`.
6. **No runtime/EULA check performed.** No server was started; the harness must handle
   EULA authorization itself. Do not treat any "ok" expectation outside compile/static
   checks as already observed.
7. On unremapped Paper 26.1.2 (group B), `legacy-1.21.8-nms` and `legacy-1.21.11-nms`
   fail linkage either while the main class is verified/loaded or when `onEnable` first
   resolves `v1_21_R7`/`v1_21_R5/CraftServer`; if `onEnable` is reached, the catch block
   logs `=fail` and rethrows. In every failure path the `=ok` marker is never printed.

## Deployment groups

`test-fixtures/plugins-built/deploy-*.txt` contain the exact filenames per group (one per
line):

| Group | Server | ViaPlugin | Jars | Expected markers |
| --- | --- | --- | --- | --- |
| A | Paper 1.21.11 | no | `legacy-1.21.11-nms.jar`, `legacy-reflection.jar`, `incompatible-missing.jar`, `legacy-api.jar` | `legacy-1.21.11-nms=ok`, `legacy-reflection=ok`, `incompatible-missing=unexpectedly-ok`, `legacy-api=ok`. Excludes `legacy-1.21.8-nms.jar` (its `v1_21_R5`/1.21.8 member names are not valid on 1.21.11) and `modern-baseline.jar` (`api-version: 26.1`, Java 25). |
| B | Paper 26.1.2 | no | all 6 jars | `modern-baseline=ok`; `legacy-api=ok` (expected, unverified); `legacy-1.21.11-nms`, `legacy-1.21.8-nms`: linkage failure, no `=ok`; `legacy-reflection`: `ClassNotFoundException`, no `=ok`; `incompatible-missing`: `NoClassDefFoundError`, no marker. |
| C | Paper 26.1.2 | yes | all 6 jars | `modern-baseline=ok` (jar untouched); `legacy-1.21.11-nms=ok`; `legacy-1.21.8-nms=ok`; `legacy-api=ok` (jar untouched); `legacy-reflection=ok` only if ViaReflection rewrites class-name strings; `incompatible-missing` must be reported UNSUPPORTED and not enabled (no marker). |

## Manifest

`test-fixtures/plugins-built/manifest.json` (schemaVersion 1) contains:

* `jdk`, `dependencies` (ASM artifact/version/path/SHA-256), `deployment` (A/B/C lists);
* `plugins[]`: `name`, `pluginName`, `jar`, `sha256`, `sizeBytes`, `mainClass`,
  `pluginApiVersion`, `marker`, `compileRelease`, `bytecodeMajorVersion`,
  `sourceServerVersion`, `sourceServerJar{path,sha256}`, `paperApiJars[]`,
  `reobfuscated`, `reobfMapping{path,sha256,summary,...}` (null for the modern plugin),
  `classes[]`, `verifiedRefs[]`, `forbiddenRefsAbsent[]`, `nativeBehavior`,
  `viaPluginExpectation`.
