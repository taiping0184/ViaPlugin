package viaplugin.patch;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Declarative local patch system.
 *
 * <p>Patches are JSON files ({@code *.json}) in a local directory. They are validated
 * strictly and never fetched remotely or executed. Malformed files and malformed local
 * state produce {@link PatchValidationError} records instead of exceptions.</p>
 *
 * <p>Supported patch schema ({@code schema: 1}):</p>
 * <pre>{@code
 * {
 *   "schema": 1,
 *   "id": "unique-id",
 *   "description": "human readable",
 *   "plugin": { "name": "SomePlugin", "version": "*", "sha256": "<optional 64 hex>" },
 *   "serverVersions": ["26.1.2", "*"],
 *   "priority": 10,
 *   "enabled": true,
 *   "rules": [
 *     { "kind": "class", "owner": "org/bukkit/craftbukkit/v1_21_R5/CraftServer",
 *       "to": "org/bukkit/craftbukkit/CraftServer" },
 *     { "kind": "method", "owner": "net/minecraft/server/level/EntityPlayer",
 *       "name": "getHandle", "desc": "()Lnet/minecraft/server/level/ServerPlayer;",
 *       "toOwner": "net/minecraft/server/level/ServerPlayer", "toName": "getHandle" }
 *   ]
 * }
 * }</pre>
 *
 * <p>Plugin {@code name}/{@code version}, {@code serverVersions}, and rule matching use
 * exact strings or glob patterns ({@code *} matches any sequence, {@code ?} one character).
 * A patch with a non-empty {@code plugin.sha256} only matches an identity with that
 * SHA-256. Enabled state changes are persisted locally in {@code disabled.json} inside
 * the patch directory; nothing is downloaded.</p>
 *
 * <p>Conflict detection: two enabled patches that contain overlapping rules for the same
 * source symbol (same kind/owner/name and compatible descriptors) at the same priority
 * are reported by {@link #conflicts()}. Higher priority wins; equal priority cannot be
 * auto-resolved. {@link #matching(PluginIdentity, String)} and {@link #rulesFor} return
 * patches/rules ordered by descending priority then patch id.</p>
 *
 * <p>All public methods are thread-safe.</p>
 */
public final class PatchManager {
    private static final Gson GSON = new Gson();
    private static final String STATE_FILE = "disabled.json";
    private static final int MAX_PATCH_FILE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_STATE_FILE_BYTES = 1024 * 1024;
    private static final int MAX_PATCH_FILES = 1000;
    private static final Pattern ID_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");
    private static final Pattern INTERNAL_NAME = Pattern.compile("^[A-Za-z0-9_$]+(?:/[A-Za-z0-9_$]+)*$");
    private static final Pattern MEMBER_NAME = Pattern.compile("^[A-Za-z0-9_$<>]+$");
    private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    private final Path patchDir;
    private final Map<String, PatchDefinition> definitions = new LinkedHashMap<>();
    private final Map<String, Boolean> localOverrides = new LinkedHashMap<>();
    private final List<PatchValidationError> validationErrors = new ArrayList<>();

    private PatchManager(Path patchDir) {
        this.patchDir = patchDir.toAbsolutePath().normalize();
        loadState();
        loadPatchFiles();
    }

    /**
     * Load all {@code *.json} patch files from {@code patchDir} (non-recursive) plus the
     * local {@code disabled.json} state file. Malformed JSON/files are collected as
     * validation errors and skipped; this method never throws for bad file contents and
     * never performs network access.
     */
    public static PatchManager load(Path patchDir) {
        Objects.requireNonNull(patchDir, "patchDir");
        return new PatchManager(patchDir);
    }

    /** All loaded patches (enabled and disabled) in deterministic load order. */
    public synchronized List<PatchDefinition> all() {
        return List.copyOf(definitions.values());
    }

    /**
     * Patches that are effectively enabled and match the plugin identity and target server
     * version, ordered by descending priority then patch id.
     */
    public synchronized List<PatchDefinition> matching(PluginIdentity identity, String targetServerVersion) {
        Objects.requireNonNull(identity, "identity");
        String target = targetServerVersion == null ? "" : targetServerVersion;
        List<PatchDefinition> result = new ArrayList<>();
        for (PatchDefinition def : definitions.values()) {
            if (def.matches(identity, target)) {
                result.add(def);
            }
        }
        result.sort(PRIORITY_ORDER);
        return List.copyOf(result);
    }

    /**
     * Flattened rules of {@link #matching(PluginIdentity, String)} in priority order
     * (highest priority patch first; rules keep their declaration order within a patch).
     * Agent integration can use these rules directly as extra remappings.
     */
    public synchronized List<PatchRule> rulesFor(PluginIdentity identity, String targetServerVersion) {
        List<PatchRule> out = new ArrayList<>();
        for (PatchDefinition def : matching(identity, targetServerVersion)) {
            out.addAll(def.rules());
        }
        return List.copyOf(out);
    }

    /**
     * Enable or disable a loaded patch and persist the override locally in
     * {@code disabled.json} (atomic temp-file + move, no network). Returns {@code false} if
     * the patch id is unknown or the state file could not be written (in which case the
     * in-memory state is left unchanged).
     */
    public synchronized boolean setEnabled(String patchId, boolean enabled) {
        Objects.requireNonNull(patchId, "patchId");
        PatchDefinition current = definitions.get(patchId);
        if (current == null) {
            return false;
        }
        Map<String, Boolean> updated = new LinkedHashMap<>(localOverrides);
        updated.put(patchId, enabled);
        try {
            persistOverrides(updated);
        } catch (IOException e) {
            validationErrors.add(new PatchValidationError(STATE_FILE, patchId,
                    "Could not persist enabled state: " + e.getMessage()));
            return false;
        }
        localOverrides.clear();
        localOverrides.putAll(updated);
        definitions.put(patchId, current.withEnabled(enabled));
        return true;
    }

    /** Whether a loaded patch is effectively enabled (after local overrides). */
    public synchronized boolean isEnabled(String patchId) {
        PatchDefinition def = definitions.get(patchId);
        return def != null && def.enabled();
    }

    /**
     * Detect conflicts among effectively enabled patches: overlapping rules for the same
     * source symbol at the same priority. Higher-priority rules are considered to win and
     * are not reported. Never returns null; result is deterministically ordered.
     */
    public synchronized List<PatchConflict> conflicts() {
        List<RuleRef> refs = new ArrayList<>();
        for (PatchDefinition def : definitions.values()) {
            if (!def.enabled()) {
                continue;
            }
            for (PatchRule rule : def.rules()) {
                refs.add(new RuleRef(def.id(), def.priority(), rule));
            }
        }
        Map<String, List<RuleRef>> groups = new LinkedHashMap<>();
        for (RuleRef ref : refs) {
            PatchRule r = ref.rule();
            String key = r.kind() + "|" + r.owner() + "|" + (r.isClassRule() ? "" : r.name());
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(ref);
        }
        Map<String, ConflictBuilder> builders = new LinkedHashMap<>();
        for (Map.Entry<String, List<RuleRef>> group : groups.entrySet()) {
            Map<Integer, List<RuleRef>> byPriority = new TreeMap<>(Comparator.reverseOrder());
            for (RuleRef ref : group.getValue()) {
                byPriority.computeIfAbsent(ref.priority(), k -> new ArrayList<>()).add(ref);
            }
            for (Map.Entry<Integer, List<RuleRef>> bucketEntry : byPriority.entrySet()) {
                List<RuleRef> bucket = bucketEntry.getValue();
                for (int i = 0; i < bucket.size(); i++) {
                    for (int j = i + 1; j < bucket.size(); j++) {
                        RuleRef a = bucket.get(i);
                        RuleRef b = bucket.get(j);
                        if (a.patchId().equals(b.patchId())) {
                            continue;
                        }
                        if (!descriptorsCompatible(a.rule(), b.rule())) {
                            continue;
                        }
                        RuleRef first = a.patchId().compareTo(b.patchId()) <= 0 ? a : b;
                        RuleRef second = first == a ? b : a;
                        String descKey = descriptorKey(first.rule(), second.rule());
                        String key = group.getKey() + "|p=" + first.priority() + "|d=" + descKey + "|"
                                + first.patchId() + "|" + second.patchId();
                        ConflictBuilder builder = builders.computeIfAbsent(key,
                                k -> new ConflictBuilder(first, second));
                        builder.add(first);
                        builder.add(second);
                    }
                }
            }
        }
        List<PatchConflict> result = new ArrayList<>();
        for (ConflictBuilder builder : builders.values()) {
            result.add(builder.build());
        }
        result.sort(Comparator
                .comparing(PatchConflict::source)
                .thenComparing(Comparator.comparingInt(PatchConflict::priority).reversed())
                .thenComparing(c -> String.join(",", c.patchIds())));
        return List.copyOf(result);
    }

    /** Validation errors collected while loading patch files and local state. */
    public synchronized List<PatchValidationError> validationErrors() {
        return List.copyOf(validationErrors);
    }

    /** Absolute, normalized patch directory. */
    public Path patchDir() {
        return patchDir;
    }

    // ------------------------------------------------------------------ loading/validation

    private void loadState() {
        Path statePath = patchDir.resolve(STATE_FILE);
        if (!Files.exists(statePath)) {
            return;
        }
        if (!Files.isRegularFile(statePath)) {
            validationErrors.add(new PatchValidationError(STATE_FILE, "", "Local state path is not a regular file; ignored"));
            return;
        }
        try {
            long size = Files.size(statePath);
            if (size > MAX_STATE_FILE_BYTES) {
                validationErrors.add(new PatchValidationError(STATE_FILE, "",
                        "Local state file exceeds " + MAX_STATE_FILE_BYTES + " bytes; ignored"));
                return;
            }
            JsonElement parsed = JsonParser.parseString(Files.readString(statePath, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) {
                validationErrors.add(new PatchValidationError(STATE_FILE, "", "Local state root is not a JSON object; ignored"));
                return;
            }
            JsonObject root = parsed.getAsJsonObject();
            if (!root.has("schema") || !root.get("schema").isJsonPrimitive()
                    || !root.get("schema").getAsJsonPrimitive().isNumber() || root.get("schema").getAsInt() != 1) {
                validationErrors.add(new PatchValidationError(STATE_FILE, "", "Unsupported local state schema (expected 1); ignored"));
                return;
            }
            JsonElement overrides = root.get("overrides");
            if (overrides == null || overrides.isJsonNull()) {
                return;
            }
            if (!overrides.isJsonObject()) {
                validationErrors.add(new PatchValidationError(STATE_FILE, "", "'overrides' must be an object; ignored"));
                return;
            }
            for (Map.Entry<String, JsonElement> entry : overrides.getAsJsonObject().entrySet()) {
                JsonElement value = entry.getValue();
                if (!ID_PATTERN.matcher(entry.getKey()).matches() || value == null || !value.isJsonPrimitive()
                        || !value.getAsJsonPrimitive().isBoolean()) {
                    validationErrors.add(new PatchValidationError(STATE_FILE, entry.getKey(),
                            "Invalid local override entry (expected boolean); ignored"));
                    continue;
                }
                localOverrides.put(entry.getKey(), value.getAsBoolean());
            }
        } catch (IOException | RuntimeException e) {
            validationErrors.add(new PatchValidationError(STATE_FILE, "",
                    "Could not read local state: " + e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : ": " + e.getMessage())));
        }
    }

    private void loadPatchFiles() {
        if (!Files.exists(patchDir)) {
            return; // no local patches yet; not an error
        }
        if (!Files.isDirectory(patchDir)) {
            validationErrors.add(new PatchValidationError("", "", "Patch path is not a directory: " + patchDir));
            return;
        }
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(patchDir, "*.json")) {
            for (Path p : stream) {
                String name = p.getFileName().toString();
                if (STATE_FILE.equalsIgnoreCase(name) || !Files.isRegularFile(p)) {
                    continue;
                }
                files.add(p);
            }
        } catch (IOException e) {
            validationErrors.add(new PatchValidationError("", "", "Could not list patch directory: " + e.getMessage()));
            return;
        }
        files.sort(Comparator.comparing(p -> p.getFileName().toString()));
        if (files.size() > MAX_PATCH_FILES) {
            validationErrors.add(new PatchValidationError("", "",
                    "More than " + MAX_PATCH_FILES + " patch files present; extra files ignored"));
            files = new ArrayList<>(files.subList(0, MAX_PATCH_FILES));
        }
        for (Path file : files) {
            loadPatchFile(file);
        }
    }

    private void loadPatchFile(Path file) {
        String fileName = file.getFileName().toString();
        try {
            long size = Files.size(file);
            if (size > MAX_PATCH_FILE_BYTES) {
                validationErrors.add(new PatchValidationError(fileName, "",
                        "Patch file exceeds " + MAX_PATCH_FILE_BYTES + " bytes; ignored"));
                return;
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            JsonElement root;
            try {
                root = JsonParser.parseString(text);
            } catch (RuntimeException e) {
                validationErrors.add(new PatchValidationError(fileName, "", "Invalid JSON: " + e.getMessage()));
                return;
            }
            if (root == null || !root.isJsonObject()) {
                validationErrors.add(new PatchValidationError(fileName, "", "Patch root must be a JSON object"));
                return;
            }
            PatchDefinition def = parsePatch(fileName, root.getAsJsonObject());
            if (def == null) {
                return;
            }
            if (definitions.containsKey(def.id())) {
                validationErrors.add(new PatchValidationError(fileName, def.id(),
                        "Duplicate patch id '" + def.id() + "'; later definition ignored"));
                return;
            }
            boolean effective = localOverrides.containsKey(def.id()) ? localOverrides.get(def.id()) : def.enabled();
            definitions.put(def.id(), def.withEnabled(effective));
        } catch (IOException e) {
            validationErrors.add(new PatchValidationError(fileName, "", "Could not read patch file: " + e.getMessage()));
        }
    }

    private PatchDefinition parsePatch(String fileName, JsonObject obj) {
        List<String> problems = new ArrayList<>();
        Integer schema = requiredInt(obj, "schema", problems, "schema");
        if (schema != null && schema != 1) {
            problems.add("schema: unsupported schema " + schema + " (expected 1)");
        }
        String id = requiredString(obj, "id", problems, "id");
        String idForError = id == null ? "" : id;
        if (id != null && !ID_PATTERN.matcher(id).matches()) {
            problems.add("id: must match [A-Za-z0-9][A-Za-z0-9._-]{0,127}");
        }
        String description = optionalString(obj, "description", "", problems, "description");

        PatchPlugin plugin = null;
        JsonObject pluginObj = optionalObject(obj, "plugin", true, problems, "plugin");
        if (pluginObj != null) {
            String pluginName = requiredString(pluginObj, "name", problems, "plugin.name");
            if (pluginName != null && pluginName.isBlank()) {
                problems.add("plugin.name: must not be blank");
                pluginName = null;
            }
            if (pluginName != null && pluginName.length() > 128) {
                problems.add("plugin.name: must be at most 128 characters");
                pluginName = null;
            }
            String pluginVersion = optionalString(pluginObj, "version", "*", problems, "plugin.version");
            if (pluginVersion != null && pluginVersion.isBlank()) {
                problems.add("plugin.version: must not be blank (use '*')");
                pluginVersion = null;
            }
            if (pluginVersion != null && pluginVersion.length() > 128) {
                problems.add("plugin.version: must be at most 128 characters");
                pluginVersion = null;
            }
            String pluginSha = "";
            JsonElement shaEl = pluginObj.get("sha256");
            if (shaEl != null && !shaEl.isJsonNull()) {
                if (!shaEl.isJsonPrimitive() || !shaEl.getAsJsonPrimitive().isString()) {
                    problems.add("plugin.sha256: must be a string");
                } else {
                    pluginSha = shaEl.getAsString();
                    if (!pluginSha.isEmpty() && !SHA256_PATTERN.matcher(pluginSha).matches()) {
                        problems.add("plugin.sha256: must be 64 hex characters when present");
                    }
                }
            }
            if (pluginName != null && pluginVersion != null) {
                plugin = new PatchPlugin(pluginName, pluginVersion, pluginSha);
            }
        }

        List<String> serverVersions = requiredStringList(obj, "serverVersions", problems, "serverVersions");
        Integer priority = optionalInt(obj, "priority", 0, problems, "priority");
        Boolean enabled = optionalBoolean(obj, "enabled", true, problems, "enabled");

        List<PatchRule> rules = new ArrayList<>();
        JsonElement rulesEl = obj.get("rules");
        if (rulesEl == null) {
            problems.add("rules: missing required field");
        } else if (!rulesEl.isJsonArray()) {
            problems.add("rules: must be an array");
        } else {
            JsonArray arr = rulesEl.getAsJsonArray();
            if (arr.isEmpty()) {
                problems.add("rules: must contain at least one rule");
            }
            for (int i = 0; i < arr.size(); i++) {
                JsonElement e = arr.get(i);
                if (e == null || !e.isJsonObject()) {
                    problems.add("rules[" + i + "]: must be an object");
                    continue;
                }
                PatchRule rule = parseRule(e.getAsJsonObject(), i, problems);
                if (rule != null) {
                    rules.add(rule);
                }
            }
        }

        if (!problems.isEmpty() || id == null || plugin == null || serverVersions == null
                || priority == null || enabled == null || description == null) {
            for (String msg : problems) {
                validationErrors.add(new PatchValidationError(fileName, idForError, msg));
            }
            return null;
        }
        return new PatchDefinition(id, description, plugin, serverVersions, priority, enabled, rules, fileName);
    }

    private PatchRule parseRule(JsonObject r, int index, List<String> problems) {
        String prefix = "rules[" + index + "]";
        String kind = requiredString(r, "kind", problems, prefix + ".kind");
        if (kind == null) {
            return null;
        }
        if (!PatchRule.KIND_CLASS.equals(kind) && !PatchRule.KIND_METHOD.equals(kind) && !PatchRule.KIND_FIELD.equals(kind)) {
            problems.add(prefix + ".kind: must be one of class, method, field");
            return null;
        }
        String owner = requiredString(r, "owner", problems, prefix + ".owner");
        if (owner != null && !isValidInternalName(owner)) {
            problems.add(prefix + ".owner: must be a valid JVM internal class name (slash-separated, no dots)");
            owner = null;
        }
        String name = optionalString(r, "name", "", problems, prefix + ".name");
        String desc = optionalString(r, "desc", "", problems, prefix + ".desc");
        String to = optionalString(r, "to", "", problems, prefix + ".to");
        String toOwner = optionalString(r, "toOwner", "", problems, prefix + ".toOwner");
        String toName = optionalString(r, "toName", "", problems, prefix + ".toName");
        String toDesc = optionalString(r, "toDesc", "", problems, prefix + ".toDesc");

        if (PatchRule.KIND_CLASS.equals(kind)) {
            if (name != null && !name.isEmpty()) {
                problems.add(prefix + ".name: class rules must not set name");
            }
            if (desc != null && !desc.isEmpty()) {
                problems.add(prefix + ".desc: class rules must not set desc");
            }
            if (toOwner != null && !toOwner.isEmpty()) {
                problems.add(prefix + ".toOwner: class rules must use 'to' for the target class");
            }
            if (toName != null && !toName.isEmpty()) {
                problems.add(prefix + ".toName: class rules must not set toName");
            }
            if (toDesc != null && !toDesc.isEmpty()) {
                problems.add(prefix + ".toDesc: class rules must not set toDesc");
            }
            if (to == null || to.isEmpty()) {
                problems.add(prefix + ".to: class rules require a target class in 'to'");
            } else if (!isValidInternalName(to)) {
                problems.add(prefix + ".to: must be a valid JVM internal class name (slash-separated, no dots)");
            }
        } else {
            boolean method = PatchRule.KIND_METHOD.equals(kind);
            if (name == null || name.isEmpty()) {
                problems.add(prefix + ".name: member rules require a member name");
            } else if (!MEMBER_NAME.matcher(name).matches()) {
                problems.add(prefix + ".name: invalid member name");
            }
            if (desc != null && !desc.isEmpty()) {
                boolean valid = method ? validMethodDescriptor(desc) : validFieldDescriptor(desc);
                if (!valid) {
                    problems.add(prefix + ".desc: invalid " + kind + " descriptor '" + desc + "'");
                }
            }
            if (to != null && !to.isEmpty() && !isValidInternalName(to)) {
                problems.add(prefix + ".to: must be a valid JVM internal class name (slash-separated, no dots)");
            }
            if (toOwner != null && !toOwner.isEmpty() && !isValidInternalName(toOwner)) {
                problems.add(prefix + ".toOwner: must be a valid JVM internal class name (slash-separated, no dots)");
            }
            if (to != null && !to.isEmpty() && toOwner != null && !toOwner.isEmpty() && !to.equals(toOwner)) {
                problems.add(prefix + ": 'to' and 'toOwner' specify different target owners");
            }
            if (toName != null && !toName.isEmpty() && !MEMBER_NAME.matcher(toName).matches()) {
                problems.add(prefix + ".toName: invalid member name");
            }
            if (toDesc != null && !toDesc.isEmpty()) {
                boolean valid = method ? validMethodDescriptor(toDesc) : validFieldDescriptor(toDesc);
                if (!valid) {
                    problems.add(prefix + ".toDesc: invalid " + kind + " descriptor '" + toDesc + "'");
                }
            }
            boolean hasTarget = hasText(to) || hasText(toOwner) || hasText(toName) || hasText(toDesc);
            if (!hasTarget) {
                problems.add(prefix + ": rule has no target change (set at least one of to, toOwner, toName, toDesc)");
            }
        }
        return new PatchRule(kind, owner, name, desc, to, toOwner, toName, toDesc);
    }

    private void persistOverrides(Map<String, Boolean> overrides) throws IOException {
        Files.createDirectories(patchDir);
        JsonObject root = new JsonObject();
        root.addProperty("schema", 1);
        JsonObject ov = new JsonObject();
        for (Map.Entry<String, Boolean> entry : overrides.entrySet()) {
            ov.addProperty(entry.getKey(), entry.getValue());
        }
        root.add("overrides", ov);
        byte[] bytes = GSON.toJson(root).getBytes(StandardCharsets.UTF_8);
        Path target = patchDir.resolve(STATE_FILE);
        Path tmp = patchDir.resolve(STATE_FILE + ".tmp-" + UUID.randomUUID().toString().replace("-", ""));
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // Best-effort temp cleanup.
            }
        }
    }

    // ------------------------------------------------------------------ conflict helpers

    private record RuleRef(String patchId, int priority, PatchRule rule) {
    }

    private static boolean descriptorsCompatible(PatchRule a, PatchRule b) {
        if (a.isClassRule() || b.isClassRule()) {
            return true;
        }
        return a.desc().isEmpty() || b.desc().isEmpty() || a.desc().equals(b.desc());
    }

    private static String descriptorKey(PatchRule a, PatchRule b) {
        String da = a.desc();
        String db = b.desc();
        if (da.isEmpty() && db.isEmpty()) {
            return "*";
        }
        if (da.isEmpty()) {
            return db + "|*";
        }
        if (db.isEmpty()) {
            return da + "|*";
        }
        return da.compareTo(db) <= 0 ? da : db;
    }

    private static final class ConflictBuilder {
        private final String kind;
        private final String owner;
        private final String name;
        private final String desc;
        private final int priority;
        private final TreeSet<String> patchIds = new TreeSet<>();
        private final TreeMap<String, LinkedHashSet<String>> targetsByPatch = new TreeMap<>();
        private final String sourceBase;

        ConflictBuilder(RuleRef first, RuleRef second) {
            PatchRule r1 = first.rule();
            PatchRule r2 = second.rule();
            this.kind = r1.kind();
            this.owner = r1.owner();
            this.name = r1.isClassRule() ? "" : r1.name();
            String d1 = r1.desc();
            String d2 = r2.desc();
            if (!d1.isEmpty() && !d2.isEmpty()) {
                this.desc = d1;
            } else {
                this.desc = !d1.isEmpty() ? d1 : d2;
            }
            this.priority = first.priority();
            this.sourceBase = r1.isClassRule()
                    ? "class " + r1.owner()
                    : r1.kind() + " " + r1.owner() + "#" + r1.name() + (desc.isEmpty() ? "" : desc);
        }

        void add(RuleRef ref) {
            patchIds.add(ref.patchId());
            targetsByPatch.computeIfAbsent(ref.patchId(), k -> new LinkedHashSet<>()).add(ref.rule().targetSummary());
        }

        PatchConflict build() {
            List<String> targets = new ArrayList<>();
            Set<String> distinct = new LinkedHashSet<>();
            for (Map.Entry<String, LinkedHashSet<String>> entry : targetsByPatch.entrySet()) {
                for (String t : entry.getValue()) {
                    targets.add(entry.getKey() + " => " + t);
                    distinct.add(t);
                }
            }
            boolean contradictory = distinct.size() > 1;
            String message = "Enabled patches " + patchIds + " overlap on " + sourceBase
                    + " at the same priority " + priority
                    + (contradictory ? " with contradictory targets" : " with overlapping rules")
                    + "; equal-priority overlap cannot be auto-resolved (raise the preferred patch's priority or disable one)";
            return new PatchConflict(sourceBase, kind, owner, name, desc, priority,
                    new ArrayList<>(patchIds), targets, contradictory, message);
        }
    }

    // ------------------------------------------------------------------ JSON helpers

    private static String requiredString(JsonObject obj, String field, List<String> problems, String label) {
        JsonElement e = obj.get(field);
        if (e == null || e.isJsonNull()) {
            problems.add(label + ": missing required field");
            return null;
        }
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
            problems.add(label + ": must be a string");
            return null;
        }
        return e.getAsString();
    }

    private static String optionalString(JsonObject obj, String field, String defaultValue,
                                         List<String> problems, String label) {
        JsonElement e = obj.get(field);
        if (e == null || e.isJsonNull()) {
            return defaultValue;
        }
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
            problems.add(label + ": must be a string");
            return defaultValue;
        }
        return e.getAsString();
    }

    private static Integer requiredInt(JsonObject obj, String field, List<String> problems, String label) {
        JsonElement e = obj.get(field);
        if (e == null || e.isJsonNull()) {
            problems.add(label + ": missing required field");
            return null;
        }
        return asInt(e, problems, label);
    }

    private static Integer optionalInt(JsonObject obj, String field, int defaultValue,
                                       List<String> problems, String label) {
        JsonElement e = obj.get(field);
        if (e == null || e.isJsonNull()) {
            return defaultValue;
        }
        Integer value = asInt(e, problems, label);
        return value == null ? defaultValue : value;
    }

    private static Integer asInt(JsonElement e, List<String> problems, String label) {
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
            problems.add(label + ": must be an integer");
            return null;
        }
        try {
            BigDecimal bd = e.getAsBigDecimal();
            return bd.intValueExact();
        } catch (ArithmeticException | NumberFormatException ex) {
            problems.add(label + ": must be a 32-bit integer");
            return null;
        }
    }

    private static Boolean optionalBoolean(JsonObject obj, String field, boolean defaultValue,
                                           List<String> problems, String label) {
        JsonElement e = obj.get(field);
        if (e == null || e.isJsonNull()) {
            return defaultValue;
        }
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean()) {
            problems.add(label + ": must be a boolean");
            return null;
        }
        return e.getAsBoolean();
    }

    private static JsonObject optionalObject(JsonObject obj, String field, boolean required,
                                             List<String> problems, String label) {
        JsonElement e = obj.get(field);
        if (e == null || e.isJsonNull()) {
            if (required) {
                problems.add(label + ": missing required object");
            }
            return null;
        }
        if (!e.isJsonObject()) {
            problems.add(label + ": must be an object");
            return null;
        }
        return e.getAsJsonObject();
    }

    private static List<String> requiredStringList(JsonObject obj, String field, List<String> problems, String label) {
        JsonElement e = obj.get(field);
        if (e == null || e.isJsonNull()) {
            problems.add(label + ": missing required array");
            return null;
        }
        if (!e.isJsonArray()) {
            problems.add(label + ": must be an array of strings");
            return null;
        }
        JsonArray arr = e.getAsJsonArray();
        if (arr.isEmpty()) {
            problems.add(label + ": must not be empty");
            return null;
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < arr.size(); i++) {
            JsonElement item = arr.get(i);
            if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                problems.add(label + "[" + i + "]: must be a string");
                continue;
            }
            String value = item.getAsString();
            if (value.isBlank()) {
                problems.add(label + "[" + i + "]: must not be blank");
                continue;
            }
            if (value.length() > 128) {
                problems.add(label + "[" + i + "]: must be at most 128 characters");
                continue;
            }
            out.add(value);
        }
        return out;
    }

    // ------------------------------------------------------------------ format helpers

    private static boolean hasText(String s) {
        return s != null && !s.isEmpty();
    }

    /** Exact match or glob match supporting {@code *} and {@code ?}; case-sensitive. */
    static boolean globMatches(String pattern, String value) {
        if (pattern == null) {
            return false;
        }
        String v = value == null ? "" : value;
        if (pattern.indexOf('*') < 0 && pattern.indexOf('?') < 0) {
            return pattern.equals(v);
        }
        StringBuilder regex = new StringBuilder("^");
        StringBuilder literal = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*' || c == '?') {
                if (literal.length() > 0) {
                    regex.append(Pattern.quote(literal.toString()));
                    literal.setLength(0);
                }
                regex.append(c == '*' ? ".*" : ".");
            } else {
                literal.append(c);
            }
        }
        if (literal.length() > 0) {
            regex.append(Pattern.quote(literal.toString()));
        }
        regex.append('$');
        try {
            return Pattern.matches(regex.toString(), v);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isValidInternalName(String name) {
        return name != null && !name.isEmpty() && name.length() <= 512 && INTERNAL_NAME.matcher(name).matches();
    }

    private static boolean validFieldDescriptor(String desc) {
        return desc != null && !desc.isEmpty() && parseFieldType(desc, 0) == desc.length();
    }

    private static boolean validMethodDescriptor(String desc) {
        if (desc == null || desc.length() < 3 || desc.charAt(0) != '(') {
            return false;
        }
        int i = 1;
        while (i < desc.length() && desc.charAt(i) != ')') {
            int next = parseFieldType(desc, i);
            if (next < 0) {
                return false;
            }
            i = next;
        }
        if (i >= desc.length() || desc.charAt(i) != ')') {
            return false;
        }
        i++;
        if (i >= desc.length()) {
            return false;
        }
        if (desc.charAt(i) == 'V') {
            return i + 1 == desc.length();
        }
        return parseFieldType(desc, i) == desc.length();
    }

    /** Returns the index after one field type starting at {@code start}, or -1 if invalid. */
    private static int parseFieldType(String desc, int start) {
        if (start >= desc.length()) {
            return -1;
        }
        int i = start;
        int dims = 0;
        while (i < desc.length() && desc.charAt(i) == '[') {
            dims++;
            i++;
            if (dims > 255) {
                return -1;
            }
        }
        if (i >= desc.length()) {
            return -1;
        }
        char c = desc.charAt(i);
        switch (c) {
            case 'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z':
                return i + 1;
            case 'L': {
                int semi = desc.indexOf(';', i + 1);
                if (semi < 0) {
                    return -1;
                }
                String name = desc.substring(i + 1, semi);
                if (name.isEmpty() || name.length() > 512 || !INTERNAL_NAME.matcher(name).matches()) {
                    return -1;
                }
                return semi + 1;
            }
            default:
                return -1;
        }
    }

    private static final Comparator<PatchDefinition> PRIORITY_ORDER = Comparator
            .comparingInt(PatchDefinition::priority).reversed()
            .thenComparing(PatchDefinition::id);
}
