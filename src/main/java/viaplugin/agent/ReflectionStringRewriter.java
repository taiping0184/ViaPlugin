package viaplugin.agent;

import java.util.List;
import java.util.Objects;
import viaplugin.mapping.MappingEngine;
import viaplugin.mapping.RemapIssue;
import viaplugin.mapping.RemapResult;

/**
 * Standalone string-only API. Use the original class bytes so member lookups still
 * have their source owners. The agent and CLI use MappingEngine.remapClass instead
 * to validate both reflection and direct references atomically.
 */
public final class ReflectionStringRewriter {
    private final MappingEngine engine;

    public ReflectionStringRewriter(MappingEngine engine) {
        this.engine = Objects.requireNonNull(engine);
    }

    public static final class Result {
        public final byte[] bytes;
        public final int rewrites;
        public final List<RemapIssue> issues;

        private Result(RemapResult result) {
            bytes = result.bytes();
            rewrites = result.reflectionChanges();
            issues = result.issues();
        }
    }

    public Result rewrite(byte[] bytes) {
        return rewrite(bytes, null);
    }

    public Result rewrite(byte[] bytes, String sourceVersionHint) {
        return new Result(engine.rewriteReflection(bytes, sourceVersionHint));
    }
}
