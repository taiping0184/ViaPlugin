package viaplugin.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Persistent per-plugin enable/disable state. It is read by the agent at startup and
 * written by the management plugin; changes intentionally take effect after a restart.
 */
public final class TransformState {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final class Data {
        public int schema = 1;
        public String updatedAt = "";
        public Set<String> disabledPlugins = new LinkedHashSet<>();
    }

    private final Path file;
    private final Data data;

    private TransformState(Path file, Data data) {
        this.file = file;
        this.data = data;
    }

    public static TransformState load(Path dataDir) {
        Path file = dataDir.resolve("state.json");
        Data data = new Data();
        if (Files.isRegularFile(file)) {
            try {
                String json = Files.readString(file, StandardCharsets.UTF_8);
                // Gson can instantiate the nested data class reflectively.
                Data parsed = GSON.fromJson(json, Data.class);
                if (parsed != null && parsed.schema == 1) {
                    data = parsed;
                    if (data.disabledPlugins == null) {
                        data.disabledPlugins = new LinkedHashSet<>();
                    }
                    data.disabledPlugins = new LinkedHashSet<>(data.disabledPlugins);
                }
            } catch (IOException | RuntimeException ignored) {
                // A corrupt state file is treated as empty; the original file is preserved and
                // overwritten only on the next explicit state change.
            }
        }
        return new TransformState(file, data);
    }

    public boolean isDisabled(String jarFileName) {
        return data.disabledPlugins.contains(normalize(jarFileName));
    }

    public Set<String> disabled() {
        return Set.copyOf(data.disabledPlugins);
    }

    /** @return true when persisted successfully. */
    public synchronized boolean saveDisabled(Set<String> names) {
        Data next = new Data();
        next.updatedAt = java.time.Instant.now().toString();
        next.disabledPlugins = new LinkedHashSet<>();
        for (String name : names) {
            next.disabledPlugins.add(normalize(name));
        }
        try {
            Files.createDirectories(file.getParent());
            Path tmp = Files.createTempFile(file.getParent(), "state-", ".tmp");
            Files.writeString(tmp, GSON.toJson(next), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            data.updatedAt = next.updatedAt;
            data.disabledPlugins = next.disabledPlugins;
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public static String normalize(String name) {
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (!n.endsWith(".jar")) {
            n = n + ".jar";
        }
        return n;
    }
}
