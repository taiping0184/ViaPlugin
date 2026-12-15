package viaplugin.viadev;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import viaplugin.core.ViaConstants;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal offline MCP (Model Context Protocol) stdio server for ViaDev. It speaks newline-delimited
 * JSON-RPC 2.0 (initialize, tools/list, tools/call, ping) and exposes version diff/analysis tools.
 * No network, no external MCP SDK; stdout is reserved for JSON-RPC messages.
 */
public final class ViaDevMcpMain {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private ViaDevMcpMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--help")) {
            System.err.println("ViaDev MCP stdio server: reads newline-delimited JSON-RPC 2.0 from stdin, writes to stdout.");
            System.err.println("Tools: viadev_diff, viadev_matrix. Run ViaDevCli --help for the CLI.");
            return;
        }
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            JsonObject response = handleLine(line);
            if (response != null) {
                out.println(GSON.toJson(response));
                out.flush();
            }
        }
    }

    static JsonObject handleLine(String line) {
        JsonObject request;
        try {
            JsonElement parsed = JsonParser.parseString(line);
            if (!parsed.isJsonObject()) {
                return error(null, -32600, "Invalid Request");
            }
            request = parsed.getAsJsonObject();
        } catch (RuntimeException e) {
            return error(null, -32700, "Parse error: " + e.getMessage());
        }
        String method = request.has("method") && request.get("method").isJsonPrimitive() ? request.get("method").getAsString() : "";
        JsonElement id = request.get("id");
        JsonObject params = request.has("params") && request.get("params").isJsonObject()
                ? request.getAsJsonObject("params") : new JsonObject();
        try {
            return switch (method) {
                case "initialize" -> ok(id, initializeResult(params));
                case "notifications/initialized", "initialized" -> null;
                case "ping" -> ok(id, new JsonObject());
                case "tools/list" -> ok(id, toolsList());
                case "tools/call" -> ok(id, callTool(params));
                default -> id == null ? null : error(id, -32601, "Method not found: " + method);
            };
        } catch (Exception e) {
            return error(id, -32603, "Internal error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static JsonObject initializeResult(JsonObject params) {
        String protocol = "2025-06-18";
        if (params.has("protocolVersion") && params.get("protocolVersion").isJsonPrimitive()) {
            protocol = params.get("protocolVersion").getAsString();
        }
        JsonObject capabilities = new JsonObject();
        capabilities.add("tools", new JsonObject());
        JsonObject info = new JsonObject();
        info.addProperty("name", "viadev");
        info.addProperty("version", ViaConstants.VERSION);
        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", protocol);
        result.add("capabilities", capabilities);
        result.add("serverInfo", info);
        return result;
    }

    private static JsonObject toolsList() {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", "viadev_diff");
        tool.addProperty("description", "Offline version diff and plugin/source migration analysis between two Paper server/API versions. Returns the ViaDev JSON report (summary, changes, affected references, suggestions, patch preview).");
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        props.add("from", stringSchema("Source Paper bootstrap directory (with versions/ and libraries/) or server jar"));
        props.add("to", stringSchema("Target Paper bootstrap directory or server jar"));
        props.add("fromApi", stringSchema("Optional explicit source paper-api jar"));
        props.add("toApi", stringSchema("Optional explicit target paper-api jar"));
        props.add("jar", stringArraySchema("Plugin JAR(s) to analyze"));
        props.add("source", stringArraySchema("Java source root(s) for heuristic source locations"));
        schema.add("properties", props);
        JsonArray required = new JsonArray();
        required.add("from");
        required.add("to");
        schema.add("required", required);
        tool.add("inputSchema", schema);

        JsonObject matrixTool = new JsonObject();
        matrixTool.addProperty("name", "viadev_matrix");
        matrixTool.addProperty("description", "Offline version diff summary and affected-symbol matrix for the supplied plugin JARs (compact response).");
        matrixTool.add("inputSchema", schema.deepCopy());

        JsonObject result = new JsonObject();
        JsonArray tools = new JsonArray();
        tools.add(tool);
        tools.add(matrixTool);
        result.add("tools", tools);
        return result;
    }

    private static JsonObject stringSchema(String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "string");
        o.addProperty("description", description);
        return o;
    }

    private static JsonObject stringArraySchema(String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "array");
        o.addProperty("description", description);
        JsonObject items = new JsonObject();
        items.addProperty("type", "string");
        o.add("items", items);
        return o;
    }

    private static JsonObject callTool(JsonObject params) throws Exception {
        String name = params.has("name") && params.get("name").isJsonPrimitive() ? params.get("name").getAsString() : "";
        JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject()
                ? params.getAsJsonObject("arguments") : new JsonObject();
        if (!name.equals("viadev_diff") && !name.equals("viadev_matrix")) {
            return toolError("Unknown tool: " + name);
        }
        String fromArg = requiredString(args, "from");
        String toArg = requiredString(args, "to");
        Path fromApi = optionalPath(args, "fromApi");
        Path toApi = optionalPath(args, "toApi");
        List<Path> jars = pathList(args, "jar");
        List<Path> sources = pathList(args, "source");
        ViaDevEngine.PaperInput from = ViaDevEngine.resolvePaperInput(Path.of(fromArg), fromApi);
        ViaDevEngine.PaperInput to = ViaDevEngine.resolvePaperInput(Path.of(toArg), toApi);
        ViaDevEngine.Report report = ViaDevEngine.analyze(from, to, jars, sources);
        Map<String, Object> json = ViaDevEngine.toJsonMap(report);
        if (name.equals("viadev_matrix")) {
            Map<String, Object> compact = new LinkedHashMap<>();
            compact.put("from", report.from.label());
            compact.put("to", report.to.label());
            compact.put("summary", json.get("summary"));
            compact.put("versionMatrix", json.get("versionMatrix"));
            compact.put("limitations", report.limitations);
            json = compact;
        }
        JsonObject result = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject text = new JsonObject();
        text.addProperty("type", "text");
        text.addProperty("text", PRETTY.toJson(json));
        content.add(text);
        result.add("content", content);
        result.addProperty("isError", false);
        return result;
    }

    private static JsonObject toolError(String message) {
        JsonObject result = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject text = new JsonObject();
        text.addProperty("type", "text");
        text.addProperty("text", message);
        content.add(text);
        result.add("content", content);
        result.addProperty("isError", true);
        return result;
    }

    private static String requiredString(JsonObject args, String name) {
        if (!args.has(name) || !args.get(name).isJsonPrimitive()) {
            throw new IllegalArgumentException("Missing required string argument: " + name);
        }
        return args.get(name).getAsString();
    }

    private static Path optionalPath(JsonObject args, String name) {
        if (!args.has(name) || args.get(name).isJsonNull() || !args.get(name).isJsonPrimitive()
                || args.get(name).getAsString().isBlank()) {
            return null;
        }
        return Path.of(args.get(name).getAsString());
    }

    private static List<Path> pathList(JsonObject args, String name) {
        List<Path> out = new ArrayList<>();
        if (!args.has(name) || args.get(name).isJsonNull()) {
            return out;
        }
        JsonElement e = args.get(name);
        if (e.isJsonArray()) {
            for (JsonElement item : e.getAsJsonArray()) {
                if (item.isJsonPrimitive() && !item.getAsString().isBlank()) {
                    out.add(Path.of(item.getAsString()));
                }
            }
        } else if (e.isJsonPrimitive() && !e.getAsString().isBlank()) {
            out.add(Path.of(e.getAsString()));
        }
        return out;
    }

    private static JsonObject ok(JsonElement id, JsonObject result) {
        JsonObject r = new JsonObject();
        r.addProperty("jsonrpc", "2.0");
        r.add("id", id == null ? com.google.gson.JsonNull.INSTANCE : id);
        r.add("result", result);
        return r;
    }

    private static JsonObject error(JsonElement id, int code, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message);
        JsonObject r = new JsonObject();
        r.addProperty("jsonrpc", "2.0");
        r.add("id", id == null ? com.google.gson.JsonNull.INSTANCE : id);
        r.add("error", err);
        return r;
    }
}
