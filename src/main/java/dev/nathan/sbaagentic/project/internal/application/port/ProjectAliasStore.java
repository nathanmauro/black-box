package dev.nathan.sbaagentic.project.internal.application.port;

import dev.nathan.sbaagentic.project.ProjectAlias;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

public interface ProjectAliasStore {

    long revision();

    /** Serialize graph validation and its write across the server and CLI processes. */
    <T> T mutate(Supplier<T> operation);

    List<ProjectAlias> findAll();

    Optional<ProjectAlias> findByAliasKey(String aliasKey);

    Optional<ProjectAlias> insert(String id, String aliasKey, String canonicalKey, String source, Instant createdAt);

    int delete(String aliasKey);

    List<String> distinctObservedScopes();
}
