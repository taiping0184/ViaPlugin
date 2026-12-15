package viaplugin.paper;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Simplified Chinese / English message catalog loaded from bundled YAML resources. */
public final class Messages {
    private final Map<String, Object> values;
    private final String language;

    private Messages(Map<String, Object> values, String language) {
        this.values = values;
        this.language = language;
    }

    public static Messages load(String requested) {
        String lang = normalize(requested);
        String resource = lang.equals("en") ? "/messages/en.yml" : "/messages/zh_cn.yml";
        Map<String, Object> values = loadResource(resource);
        if (values.isEmpty() && lang.equals("zh")) {
            values = loadResource("/messages/zh_cn.yml");
        }
        if (values.isEmpty()) {
            values = loadResource("/messages/en.yml");
        }
        return new Messages(values, lang);
    }

    public static String normalize(String requested) {
        if (requested == null) {
            return "zh";
        }
        String s = requested.trim().toLowerCase(Locale.ROOT);
        return s.startsWith("en") ? "en" : "zh";
    }

    private static Map<String, Object> loadResource(String resource) {
        try (InputStream in = Messages.class.getResourceAsStream(resource)) {
            if (in == null) {
                return Map.of();
            }
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(20);
            options.setCodePointLimit(512 * 1024);
            Yaml yaml = new Yaml(new SafeConstructor(options));
            Object root = yaml.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            if (root instanceof Map<?, ?> map) {
                Map<String, Object> result = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (e.getKey() != null) {
                        result.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
                return result;
            }
        } catch (Exception ignored) {
            // fall through to empty map
        }
        return Map.of();
    }

    public String language() {
        return language;
    }

    public String raw(String key) {
        Object v = values.get(key);
        return v == null ? key : String.valueOf(v);
    }

    public String get(String key, Object... args) {
        String pattern = raw(key);
        for (int i = 0; i < args.length; i++) {
            pattern = pattern.replace("{" + i + "}", String.valueOf(args[i]));
        }
        return pattern;
    }

    public String prefixed(String key, Object... args) {
        return raw("prefix") + get(key, args);
    }

    @SuppressWarnings("unchecked")
    public List<String> list(String key) {
        Object v = values.get(key);
        if (v instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object item : list) {
                result.add(String.valueOf(item));
            }
            return result;
        }
        return Collections.emptyList();
    }
}
