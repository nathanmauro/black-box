package dev.nathan.sbaagentic.project.internal.application;

import dev.nathan.sbaagentic.project.ProjectAlias;
import dev.nathan.sbaagentic.project.ProjectAliasSnapshot;
import dev.nathan.sbaagentic.project.ProjectScope;
import dev.nathan.sbaagentic.project.internal.domain.ProjectKeyCodec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Read-only alias graph, indexed in both directions before publication. */
final class AliasSnapshot implements ProjectAliasSnapshot {
    private final Map<String, String> canonicalByAlias = new HashMap<>();
    private final Set<String> cyclicAliases = new HashSet<>();
    private final Map<String, List<ProjectScope>> aliasesByCanonical = new HashMap<>();

    AliasSnapshot(List<ProjectAlias> aliases) {
        Map<String, String> direct = new HashMap<>();
        for (ProjectAlias alias : aliases) {
            direct.put(
                    ProjectKeyCodec.canonicalize(alias.aliasKey()), ProjectKeyCodec.canonicalize(alias.canonicalKey()));
        }
        for (String alias : direct.keySet()) {
            indexChain(alias, direct);
        }
        // Repository order is part of the scopes API, including when several chains share an owner.
        for (ProjectAlias alias : aliases) {
            String key = ProjectKeyCodec.canonicalize(alias.aliasKey());
            String canonical = canonicalByAlias.get(key);
            if (canonical != null) {
                aliasesByCanonical
                        .computeIfAbsent(canonical, ignored -> new ArrayList<>())
                        .add(scope(key, false, alias.source()));
            }
        }
    }

    private void indexChain(String start, Map<String, String> direct) {
        Set<String> path = new LinkedHashSet<>();
        String key = start;
        while (direct.containsKey(key) && !canonicalByAlias.containsKey(key)) {
            if (cyclicAliases.contains(key) || !path.add(key)) {
                cyclicAliases.addAll(path);

                return;
            }
            key = direct.get(key);
        }
        String canonical = canonicalByAlias.getOrDefault(key, key);
        for (String alias : path) {
            canonicalByAlias.put(alias, canonical);
        }
    }

    boolean hasAlias(String normalized) {

        return canonicalByAlias.containsKey(normalized) || cyclicAliases.contains(normalized);
    }

    @Override
    public String resolve(String scope) {
        String key = ProjectKeyCodec.canonicalize(scope);
        if (cyclicAliases.contains(key)) {
            throw new IllegalStateException("Project alias cycle detected for " + key);
        }

        return canonicalByAlias.getOrDefault(key, key);
    }

    @Override
    public List<String> scopesFor(String scope) {
        String canonical = resolve(scope);
        Set<String> keys = new LinkedHashSet<>();
        keys.add(canonical);
        for (ProjectScope alias : aliasesByCanonical.getOrDefault(canonical, List.of())) {
            keys.add(alias.canonicalKey());
        }

        return List.copyOf(keys);
    }

    @Override
    public List<ProjectScope> projectScopesFor(String scope) {
        String canonical = resolve(scope);
        List<ProjectScope> scopes = new ArrayList<>();
        scopes.add(scope(canonical, true, null));
        scopes.addAll(aliasesByCanonical.getOrDefault(canonical, List.of()));

        return List.copyOf(scopes);
    }

    private static ProjectScope scope(String key, boolean primary, String source) {

        return new ProjectScope(ProjectKeyCodec.encode(key), key, ProjectKeyCodec.labelFor(key), primary, source);
    }
}
