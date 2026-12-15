package viaplugin.mapping;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.Remapper;

/**
 * ASM {@link Remapper} that delegates to {@link MappingResolver}, deduplicates issues and changes,
 * and never throws for unresolved legacy symbols (the caller turns any issue into UNSUPPORTED).
 */
final class RemapContext extends Remapper {
    private final MappingResolver resolver;
    private int reflectionRewrites;
    private final LinkedHashSet<RemapIssue> issues = new LinkedHashSet<>();
    private final LinkedHashSet<RemapChange> changes = new LinkedHashSet<>();

    RemapContext(MappingResolver resolver) {
        super(Opcodes.ASM9);
        this.resolver = resolver;
    }

    @Override
    public String map(String internalName) {
        if (internalName == null) {
            return null;
        }
        MappingResolver.ClassResolution cr = resolver.resolveClass(internalName);
        if (cr.issue != null) {
            issues.add(cr.issue);
            return internalName;
        }
        if (!Objects.equals(cr.mapped, internalName)) {
            changes.add(new RemapChange("CLASS", internalName, "", "", cr.mapped, "", ""));
        }
        return cr.mapped;
    }

    @Override
    public String mapMethodName(String owner, String name, String descriptor) {
        if (owner == null || name == null || descriptor == null) {
            return name;
        }
        if ("<clinit>".equals(name)) {
            return name;
        }
        MappingResolver.MemberResolution r = resolver.resolveMember(owner, name, descriptor, true);
        if (r.issue != null) {
            issues.add(r.issue);
            return name;
        }
        if (!Objects.equals(owner, r.targetOwner) || !Objects.equals(name, r.targetName)
                || !Objects.equals(descriptor, r.targetDesc)) {
            changes.add(new RemapChange("METHOD", owner, name, descriptor, r.targetOwner, r.targetName,
                    r.targetDesc));
        }
        return r.targetName;
    }

    @Override
    public String mapFieldName(String owner, String name, String descriptor) {
        if (owner == null || name == null || descriptor == null) {
            return name;
        }
        MappingResolver.MemberResolution r = resolver.resolveMember(owner, name, descriptor, false);
        if (r.issue != null) {
            issues.add(r.issue);
            return name;
        }
        if (!Objects.equals(owner, r.targetOwner) || !Objects.equals(name, r.targetName)
                || !Objects.equals(descriptor, r.targetDesc)) {
            changes.add(new RemapChange("FIELD", owner, name, descriptor, r.targetOwner, r.targetName,
                    r.targetDesc));
        }
        return r.targetName;
    }

    void reflectionIssue(RemapIssue issue) {
        issues.add(issue);
    }

    int reflectionRewrites() {
        return reflectionRewrites;
    }

    void reflectionChange(RemapChange change) {
        reflectionRewrites++;
        changes.add(change);
    }

    List<RemapIssue> issues() {
        return new ArrayList<>(issues);
    }

    List<RemapChange> changes() {
        return new ArrayList<>(changes);
    }
}
