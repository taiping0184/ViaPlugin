package viaplugin.patch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatchManagerTest {
    @TempDir
    Path tempDir;

    private static Path write(Path dir, String name, String content) throws Exception {
        Files.createDirectories(dir);
        return Files.writeString(dir.resolve(name), content, StandardCharsets.UTF_8);
    }

    private static String patchJson(String id, String pluginName, int priority, String rulesJson) {
        return """
                {
                  "schema": 1,
                  "id": "%s",
                  "description": "test patch %s",
                  "plugin": {"name": "%s", "version": "*"},
                  "serverVersions": ["*"],
                  "priority": %d,
                  "rules": [%s]
                }
                """.formatted(id, id, pluginName, priority, rulesJson);
    }

    private static final String CLASS_RULE_A_TO_C =
            "{\"kind\":\"class\",\"owner\":\"a/B\",\"to\":\"c/D\"}";
    private static final String CLASS_RULE_A_TO_E =
            "{\"kind\":\"class\",\"owner\":\"a/B\",\"to\":\"e/F\"}";

    private static PatchConflict conflictFor(List<PatchConflict> conflicts, String sourceContains) {
        return conflicts.stream().filter(c -> c.source().contains(sourceContains)).findFirst().orElse(null);
    }

    @Test
    void validPatchLoadsAndMatchesByNameVersionGlobShaAndServer() throws Exception {
        Path dir = tempDir.resolve("patches");
        String shaA = "a".repeat(64);
        write(dir, "exact.json", """
                {
                  "schema": 1,
                  "id": "exact",
                  "description": "exact match patch",
                  "plugin": {"name": "TestPlugin", "version": "1.2.3", "sha256": "%s"},
                  "serverVersions": ["26.1.2"],
                  "priority": 5,
                  "enabled": true,
                  "rules": [
                    {"kind": "class", "owner": "org/bukkit/craftbukkit/v1_21_R5/CraftServer",
                     "to": "org/bukkit/craftbukkit/CraftServer"},
                    {"kind": "method", "owner": "net/minecraft/server/level/EntityPlayer", "name": "getHandle",
                     "desc": "()Lnet/minecraft/server/level/ServerPlayer;",
                     "toOwner": "net/minecraft/server/level/ServerPlayer", "toName": "getHandle",
                     "toDesc": "()Lnet/minecraft/server/level/ServerPlayer;"},
                    {"kind": "field", "owner": "a/B", "name": "f", "toName": "g"}
                  ]
                }
                """.formatted(shaA));
        write(dir, "glob.json", """
                {
                  "schema": 1,
                  "id": "glob",
                  "plugin": {"name": "Test*", "version": "1.*"},
                  "serverVersions": ["*"],
                  "priority": 1,
                  "rules": [
                    {"kind": "method", "owner": "a/B", "name": "foo", "toName": "bar"}
                  ]
                }
                """);
        write(dir, "disabled.json.patch", "ignored non-json extension");
        write(dir, "off.json", """
                {
                  "schema": 1,
                  "id": "off",
                  "plugin": {"name": "TestPlugin", "version": "*"},
                  "serverVersions": ["*"],
                  "priority": 100,
                  "enabled": false,
                  "rules": [{"kind": "class", "owner": "a/Off", "to": "b/Off"}]
                }
                """);

        PatchManager manager = PatchManager.load(dir);
        assertTrue(manager.validationErrors().isEmpty(), () -> manager.validationErrors().toString());
        assertEquals(3, manager.all().size());
        assertEquals(Set.of("exact", "glob", "off"), manager.all().stream().map(PatchDefinition::id).collect(Collectors.toSet()));

        PatchDefinition exact = manager.all().stream().filter(p -> p.id().equals("exact")).findFirst().orElseThrow();
        assertEquals("exact match patch", exact.description());
        assertEquals("TestPlugin", exact.plugin().name());
        assertEquals("1.2.3", exact.plugin().version());
        assertEquals(shaA, exact.plugin().sha256());
        assertEquals(List.of("26.1.2"), exact.serverVersions());
        assertEquals(5, exact.priority());
        assertTrue(exact.enabled());
        assertEquals("exact.json", exact.sourceFile());
        assertEquals(3, exact.rules().size());

        PatchRule classRule = exact.rules().get(0);
        assertTrue(classRule.isClassRule());
        assertEquals("class", classRule.kind());
        assertEquals("org/bukkit/craftbukkit/CraftServer", classRule.targetOwner());
        assertEquals("", classRule.targetName());
        assertEquals("", classRule.targetDesc());
        assertEquals("class org/bukkit/craftbukkit/v1_21_R5/CraftServer", classRule.sourceSummary());
        assertEquals("class org/bukkit/craftbukkit/CraftServer", classRule.targetSummary());

        PatchRule methodRule = exact.rules().get(1);
        assertTrue(methodRule.isMethodRule());
        assertEquals("net/minecraft/server/level/ServerPlayer", methodRule.targetOwner());
        assertEquals("getHandle", methodRule.targetName());
        assertEquals("()Lnet/minecraft/server/level/ServerPlayer;", methodRule.targetDesc());
        assertFalse(methodRule.isNoOp());

        PatchRule fieldRule = exact.rules().get(2);
        assertTrue(fieldRule.isFieldRule());
        assertEquals("a/B", fieldRule.targetOwner());
        assertEquals("g", fieldRule.targetName());
        assertEquals("", fieldRule.targetDesc());
        assertTrue(fieldRule.hasWildcardDescriptor());

        PatchRule fooRule = manager.all().stream().filter(p -> p.id().equals("glob")).findFirst().orElseThrow()
                .rules().get(0);
        assertTrue(fooRule.hasWildcardDescriptor());
        assertEquals("a/B", fooRule.targetOwner());
        assertEquals("bar", fooRule.targetName());
        assertEquals("", fooRule.targetDesc());

        PluginIdentity matchingIdentity = new PluginIdentity("TestPlugin", "1.2.3", shaA);
        List<PatchDefinition> matched = manager.matching(matchingIdentity, "26.1.2");
        assertEquals(List.of("exact", "glob"), matched.stream().map(PatchDefinition::id).toList());
        assertEquals(4, manager.rulesFor(matchingIdentity, "26.1.2").size());

        // Server version must match exactly (or glob); only "*" patch remains on another server.
        assertEquals(List.of("glob"), manager.matching(matchingIdentity, "26.2.0").stream().map(PatchDefinition::id).toList());

        // SHA mismatch or absent SHA excludes the pinned patch.
        assertEquals(List.of("glob"), manager.matching(new PluginIdentity("TestPlugin", "1.2.3", "b".repeat(64)), "26.1.2")
                .stream().map(PatchDefinition::id).toList());
        assertEquals(List.of("glob"), manager.matching(new PluginIdentity("TestPlugin", "1.2.3", null), "26.1.2")
                .stream().map(PatchDefinition::id).toList());
        // SHA comparison is case-insensitive.
        assertEquals(List.of("exact", "glob"), manager.matching(new PluginIdentity("TestPlugin", "1.2.3", shaA.toUpperCase()), "26.1.2")
                .stream().map(PatchDefinition::id).toList());

        // Name/version globs.
        assertEquals(List.of("exact", "glob"), manager.matching(new PluginIdentity("TestPlugin", "1.2.3", shaA), "26.1.2")
                .stream().map(PatchDefinition::id).toList());
        assertEquals(List.of("glob"), manager.matching(new PluginIdentity("TestPluginX", "1.9.0", null), "26.1.2")
                .stream().map(PatchDefinition::id).toList());
        assertEquals(List.of(), manager.matching(new PluginIdentity("OtherPlugin", "1.2.3", shaA), "26.1.2"));
        assertEquals(List.of(), manager.matching(new PluginIdentity("TestPlugin", "2.0.0", shaA), "26.1.2"));
        assertEquals(List.of(), manager.matching(new PluginIdentity("TestPlugin", "1.2.3", shaA), "26.1.2").stream()
                .filter(p -> p.id().equals("off")).toList());

        // Base-disabled patch is loaded but never matched.
        assertTrue(manager.all().stream().anyMatch(p -> p.id().equals("off") && !p.enabled()));
        assertTrue(buildConflictsNoConflicts(manager));
    }

    private static boolean buildConflictsNoConflicts(PatchManager manager) {
        return manager.conflicts().isEmpty();
    }

    @Test
    void priorityOrderingAndRulesForRespectPriority() throws Exception {
        Path dir = tempDir.resolve("priority");
        write(dir, "low.json", patchJson("low", "P", 5, CLASS_RULE_A_TO_C));
        write(dir, "high.json", patchJson("high", "P", 10, CLASS_RULE_A_TO_E));
        write(dir, "mid-b.json", patchJson("mid-b", "P", 7, "{\"kind\":\"field\",\"owner\":\"a/Mid\",\"name\":\"x\",\"toName\":\"y\"}"));
        write(dir, "mid-a.json", patchJson("mid-a", "P", 7, "{\"kind\":\"field\",\"owner\":\"a/Mid\",\"name\":\"z\",\"toName\":\"w\"}"));

        PatchManager manager = PatchManager.load(dir);
        assertTrue(manager.validationErrors().isEmpty(), () -> manager.validationErrors().toString());
        // Different priorities on the same source symbol are not conflicts: higher priority wins.
        assertTrue(manager.conflicts().isEmpty(), () -> manager.conflicts().toString());

        List<PatchDefinition> matched = manager.matching(new PluginIdentity("P", "1.0", null), "26.1.2");
        assertEquals(List.of("high", "mid-a", "mid-b", "low"), matched.stream().map(PatchDefinition::id).toList());
        List<PatchRule> rules = manager.rulesFor(new PluginIdentity("P", "1.0", null), "26.1.2");
        assertEquals(4, rules.size());
        assertEquals("e/F", rules.get(0).targetOwner());
        assertEquals("high", matched.get(0).id());
        assertEquals("low", matched.get(3).id());
    }

    @Test
    void conflictsDetectEqualPriorityOverlapAndContradictions() throws Exception {
        Path dir = tempDir.resolve("conflicts");
        // Different priorities -> higher wins, no conflict.
        write(dir, "low.json", patchJson("low", "P", 5, CLASS_RULE_A_TO_C));
        write(dir, "high.json", patchJson("high", "P", 10, CLASS_RULE_A_TO_E));
        // Same priority, same source, contradictory targets.
        write(dir, "same1.json", patchJson("same1", "P", 20,
                "{\"kind\":\"method\",\"owner\":\"a/B\",\"name\":\"m\",\"desc\":\"()V\",\"toOwner\":\"x/Y\"}"));
        write(dir, "same2.json", patchJson("same2", "P", 20,
                "{\"kind\":\"method\",\"owner\":\"a/B\",\"name\":\"m\",\"desc\":\"()V\",\"toName\":\"n\"}"));
        // Same priority, same source, identical target -> still a conflict, but not contradictory.
        write(dir, "t1.json", patchJson("t1", "P", 15, "{\"kind\":\"class\",\"owner\":\"a/Same\",\"to\":\"a/Target\"}"));
        write(dir, "t2.json", patchJson("t2", "P", 15, "{\"kind\":\"class\",\"owner\":\"a/Same\",\"to\":\"a/Target\"}"));
        // Wildcard descriptor overlaps with a specific descriptor at equal priority.
        write(dir, "wild.json", patchJson("wild", "P", 30,
                "{\"kind\":\"method\",\"owner\":\"a/W\",\"name\":\"w\",\"toName\":\"z\"}"));
        write(dir, "specific.json", patchJson("specific", "P", 30,
                "{\"kind\":\"method\",\"owner\":\"a/W\",\"name\":\"w\",\"desc\":\"()V\",\"toOwner\":\"x/Y\"}"));
        // Same member name with different non-overlapping descriptors -> no conflict.
        write(dir, "d1.json", patchJson("d1", "P", 40,
                "{\"kind\":\"method\",\"owner\":\"a/D\",\"name\":\"d\",\"desc\":\"()V\",\"toOwner\":\"x/Y\"}"));
        write(dir, "d2.json", patchJson("d2", "P", 40,
                "{\"kind\":\"method\",\"owner\":\"a/D\",\"name\":\"d\",\"desc\":\"(I)V\",\"toOwner\":\"x/Z\"}"));
        // Disabled patch never conflicts.
        write(dir, "disabled.json", """
                {
                  "schema": 1, "id": "disabled-patch", "plugin": {"name": "P", "version": "*"},
                  "serverVersions": ["*"], "priority": 20, "enabled": false,
                  "rules": [{"kind": "method", "owner": "a/B", "name": "m", "desc": "()V", "toOwner": "q/Q"}]
                }
                """);

        PatchManager manager = PatchManager.load(dir);
        assertTrue(manager.validationErrors().isEmpty(), () -> manager.validationErrors().toString());
        List<PatchConflict> conflicts = manager.conflicts();

        assertNotNull(conflictFor(conflicts, "a/Same"), () -> conflicts.toString());
        PatchConflict same = conflictFor(conflicts, "a/Same");
        assertEquals(List.of("t1", "t2"), same.patchIds());
        assertEquals(15, same.priority());
        assertFalse(same.contradictory());
        assertEquals("class", same.kind());
        assertEquals("a/Same", same.owner());
        assertEquals("", same.name());
        assertEquals(2, same.targets().size());
        assertTrue(same.targets().get(0).endsWith("=> class a/Target"));

        PatchConflict methodConflict = conflicts.stream()
                .filter(c -> c.source().contains("a/B#m")).findFirst().orElse(null);
        assertNotNull(methodConflict, () -> conflicts.toString());
        assertEquals(List.of("same1", "same2"), methodConflict.patchIds());
        assertEquals(20, methodConflict.priority());
        assertEquals("method", methodConflict.kind());
        assertEquals("m", methodConflict.name());
        assertEquals("()V", methodConflict.desc());
        assertTrue(methodConflict.contradictory());
        assertEquals(2, methodConflict.targets().size());
        assertTrue(methodConflict.message().contains("contradictory targets"));
        // The disabled patch's target never appears.
        assertTrue(methodConflict.patchIds().stream().noneMatch(id -> id.equals("disabled-patch")));

        PatchConflict wildcard = conflictFor(conflicts, "a/W#w");
        assertNotNull(wildcard, () -> conflicts.toString());
        assertEquals(List.of("specific", "wild"), wildcard.patchIds());
        assertEquals(30, wildcard.priority());
        assertTrue(wildcard.contradictory());
        assertEquals("()V", wildcard.desc());

        // Different priority a/B class rules and different descriptors a/D#d do not conflict.
        assertTrue(conflicts.stream().noneMatch(c -> c.source().contains("class a/B")));
        assertTrue(conflicts.stream().noneMatch(c -> c.source().contains("a/D#d")));
        assertEquals(3, conflicts.size());

        // Deterministic ordering on repeated calls.
        assertEquals(conflicts, manager.conflicts());

        // Disabling one conflicting patch removes the conflict; re-enabling restores it.
        assertTrue(manager.setEnabled("same2", false));
        List<PatchConflict> afterDisable = manager.conflicts();
        assertTrue(afterDisable.stream().noneMatch(c -> c.patchIds().contains("same1")));
        assertTrue(manager.setEnabled("same2", true));
        assertEquals(conflicts, manager.conflicts());
    }

    @Test
    void setEnabledPersistsLocalStateAcrossReloads() throws Exception {
        Path dir = tempDir.resolve("state");
        write(dir, "p1.json", patchJson("p1", "StatePlugin", 5, CLASS_RULE_A_TO_C));
        write(dir, "base-off.json", """
                {
                  "schema": 1, "id": "base-off", "plugin": {"name": "StatePlugin", "version": "*"},
                  "serverVersions": ["*"], "priority": 1, "enabled": false,
                  "rules": [{"kind": "class", "owner": "a/Off", "to": "b/Off"}]
                }
                """);

        PatchManager manager = PatchManager.load(dir);
        assertTrue(manager.validationErrors().isEmpty());
        assertTrue(manager.isEnabled("p1"));
        assertFalse(manager.isEnabled("base-off"));
        assertTrue(manager.setEnabled("p1", false));
        assertFalse(manager.isEnabled("p1"));
        Path stateFile = dir.resolve("disabled.json");
        assertTrue(Files.isRegularFile(stateFile));
        String stateText = Files.readString(stateFile, StandardCharsets.UTF_8);
        assertTrue(stateText.contains("p1"));
        assertTrue(manager.setEnabled("base-off", true));

        // Reload from disk: both overrides persisted.
        PatchManager reloaded = PatchManager.load(dir);
        assertTrue(reloaded.validationErrors().isEmpty(), () -> reloaded.validationErrors().toString());
        assertFalse(reloaded.isEnabled("p1"));
        assertTrue(reloaded.isEnabled("base-off"));
        PluginIdentity identity = new PluginIdentity("StatePlugin", "1.0", null);
        List<String> matchedIds = reloaded.matching(identity, "26.1.2").stream().map(PatchDefinition::id).toList();
        assertEquals(List.of("base-off"), matchedIds);
        assertEquals(2, reloaded.all().size());

        // Re-enable p1 and disable base-off; reload confirms both direction changes persist.
        assertTrue(reloaded.setEnabled("p1", true));
        assertTrue(reloaded.setEnabled("base-off", false));
        PatchManager again = PatchManager.load(dir);
        assertTrue(again.validationErrors().isEmpty(), () -> again.validationErrors().toString());
        assertEquals(List.of("p1"), again.matching(identity, "26.1.2").stream().map(PatchDefinition::id).toList());

        // Unknown patch ids are rejected and do not create state.
        assertFalse(again.setEnabled("does-not-exist", true));
        assertFalse(again.isEnabled("does-not-exist"));
        // The disabled.json state file itself is never treated as a patch definition.
        assertTrue(again.all().stream().noneMatch(p -> p.id().equals("disabled") || p.sourceFile().equals("disabled.json")));
    }

    @Test
    void malformedStateFileIsReportedButPatchesStillLoad() throws Exception {
        Path dir = tempDir.resolve("bad-state");
        write(dir, "p1.json", patchJson("p1", "P", 5, CLASS_RULE_A_TO_C));
        write(dir, "disabled.json", "{ this is not json");
        PatchManager manager = PatchManager.load(dir);
        assertTrue(manager.validationErrors().stream().anyMatch(e -> e.file().equals("disabled.json")));
        assertEquals(1, manager.all().size());
        assertTrue(manager.isEnabled("p1"));
        assertEquals(List.of("p1"), manager.matching(new PluginIdentity("P", "1", null), "26.1.2")
                .stream().map(PatchDefinition::id).toList());
    }

    @Test
    void invalidPatchesProduceValidationErrorsAndDoNotCrash() throws Exception {
        Path dir = tempDir.resolve("invalid");
        write(dir, "good.json", patchJson("good", "GoodPlugin", 1, CLASS_RULE_A_TO_C));
        write(dir, "broken.json", "{ not valid json");
        write(dir, "root-array.json", "[1, 2, 3]");
        write(dir, "schema.json", """
                {"schema": 2, "id": "schema-bad", "plugin": {"name": "P"}, "serverVersions": ["*"],
                 "rules": [{"kind": "class", "owner": "a/B", "to": "c/D"}]}
                """);
        write(dir, "empty.json", "{}");
        write(dir, "bad-plugin.json", """
                {"schema": 1, "id": "bad-plugin", "plugin": {"name": "", "version": "", "sha256": "abc"},
                 "serverVersions": [], "priority": "high", "enabled": "yes",
                 "rules": [{"kind": "class", "owner": "a/B", "to": "c/D"}]}
                """);
        write(dir, "bad-rules.json", """
                {
                  "schema": 1, "id": "bad-rules", "plugin": {"name": "P"},
                  "serverVersions": ["*"], "priority": 1,
                  "rules": [
                    {"kind": "constructor", "owner": "a/B", "name": "x", "toName": "y"},
                    {"kind": "class", "owner": "a.B", "to": "c/D"},
                    {"kind": "class", "owner": "a/B", "to": "c.D"},
                    {"kind": "class", "owner": "a/B", "name": "nope", "to": "c/D"},
                    {"kind": "method", "owner": "a/B", "name": "m", "desc": "(X)V", "toName": "n"},
                    {"kind": "method", "owner": "a/B", "name": "noTarget"},
                    {"kind": "method", "owner": "a/B", "name": "bad desc", "toName": "n"},
                    {"kind": "field", "owner": "a/B", "name": "f", "desc": "()V", "toName": "g"},
                    {"kind": "method", "owner": "a/B", "name": "m", "toOwner": "x/Y", "to": "z/W"},
                    {"kind": "class", "owner": "a/B", "to": "c/D", "toOwner": "x/Y"}
                  ]
                }
                """);
        write(dir, "sha-bad.json", """
                {"schema": 1, "id": "sha-bad", "plugin": {"name": "P", "sha256": "short"},
                 "serverVersions": ["*"], "rules": [{"kind": "class", "owner": "a/B", "to": "c/D"}]}
                """);
        write(dir, "dupe-a.json", patchJson("duplicate", "P", 1, CLASS_RULE_A_TO_C));
        write(dir, "dupe-b.json", patchJson("duplicate", "P", 2, CLASS_RULE_A_TO_E));
        write(dir, "bad-id.json", patchJson("bad id with spaces", "P", 1, CLASS_RULE_A_TO_C));
        write(dir, "bad-server.json", """
                {"schema": 1, "id": "bad-server", "plugin": {"name": "P"},
                 "serverVersions": [""], "rules": [{"kind": "class", "owner": "a/B", "to": "c/D"}]}
                """);

        PatchManager manager = PatchManager.load(dir);
        List<PatchValidationError> errors = manager.validationErrors();
        assertFalse(errors.isEmpty());
        Set<String> filesWithErrors = errors.stream().map(PatchValidationError::file).collect(Collectors.toSet());
        for (String expected : List.of("broken.json", "root-array.json", "schema.json", "empty.json", "bad-plugin.json",
                "bad-rules.json", "sha-bad.json", "dupe-b.json", "bad-id.json", "bad-server.json")) {
            assertTrue(filesWithErrors.contains(expected), () -> "missing validation error for " + expected + " in " + errors);
        }
        // Only the good patch (and the first duplicate) load.
        assertEquals(Set.of("good", "duplicate"), manager.all().stream().map(PatchDefinition::id).collect(Collectors.toSet()));
        PatchDefinition duplicate = manager.all().stream().filter(p -> p.id().equals("duplicate")).findFirst().orElseThrow();
        assertEquals("dupe-a.json", duplicate.sourceFile());
        // Bad rule dictionary entries all produce errors.
        List<String> badRuleMessages = errors.stream().filter(e -> e.file().equals("bad-rules.json"))
                .map(PatchValidationError::message).toList();
        assertTrue(badRuleMessages.stream().anyMatch(m -> m.contains("must be one of class, method, field")));
        assertTrue(badRuleMessages.stream().anyMatch(m -> m.contains("owner") && m.contains("internal class name")));
        assertTrue(badRuleMessages.stream().anyMatch(m -> m.contains("class rules must not set name")));
        assertTrue(badRuleMessages.stream().anyMatch(m -> m.contains("invalid method descriptor")));
        assertTrue(badRuleMessages.stream().anyMatch(m -> m.contains("no target change")));
        assertTrue(badRuleMessages.stream().anyMatch(m -> m.contains("different target owners")));
        assertTrue(badRuleMessages.stream().anyMatch(m -> m.contains("class rules must use 'to'")));
        assertTrue(errors.stream().anyMatch(e -> e.file().equals("broken.json") && e.message().contains("Invalid JSON")));
        assertTrue(errors.stream().anyMatch(e -> e.file().equals("dupe-b.json") && e.message().contains("Duplicate patch id")));
        assertTrue(errors.stream().anyMatch(e -> e.file().equals("sha-bad.json") && e.message().contains("64 hex")));
        // Invalid patches are never partially loaded.
        assertTrue(manager.all().stream().noneMatch(p -> p.sourceFile().equals("bad-rules.json")));
    }

    @Test
    void missingOrNonDirectoryPatchPathLoadsEmptyGracefully() throws Exception {
        Path missing = tempDir.resolve("does-not-exist");
        PatchManager empty = PatchManager.load(missing);
        assertTrue(empty.all().isEmpty());
        assertTrue(empty.validationErrors().isEmpty());
        assertTrue(empty.matching(new PluginIdentity("P", "1", null), "26.1.2").isEmpty());
        assertTrue(empty.conflicts().isEmpty());
        assertFalse(empty.setEnabled("nope", true));
        assertFalse(Files.exists(missing));

        Path file = tempDir.resolve("not-a-dir");
        Files.writeString(file, "x", StandardCharsets.UTF_8);
        PatchManager bad = PatchManager.load(file);
        assertTrue(bad.all().isEmpty());
        assertFalse(bad.validationErrors().isEmpty());

        Path emptyDir = Files.createDirectory(tempDir.resolve("empty-dir"));
        PatchManager emptyDirManager = PatchManager.load(emptyDir);
        assertTrue(emptyDirManager.all().isEmpty());
        assertTrue(emptyDirManager.validationErrors().isEmpty());
    }
}
