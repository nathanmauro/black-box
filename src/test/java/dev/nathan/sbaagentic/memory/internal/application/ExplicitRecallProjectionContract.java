package dev.nathan.sbaagentic.memory.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.nathan.sbaagentic.memory.MemoryRecallProperties;
import dev.nathan.sbaagentic.memory.RecalledItem;
import dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite.BruteForceVectorStore;
import dev.nathan.sbaagentic.memory.internal.adapter.out.sqlite.MemorySqlQueryAdapter;
import dev.nathan.sbaagentic.memory.internal.application.port.TextEmbedder;
import dev.nathan.sbaagentic.memory.internal.domain.EmbeddingVector;
import dev.nathan.sbaagentic.project.ProjectAliasRequest;
import dev.nathan.sbaagentic.project.internal.application.ProjectAliasService;
import dev.nathan.sbaagentic.recording.ProjectScopeResolver;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

public final class ExplicitRecallProjectionContract {
    private ExplicitRecallProjectionContract() {}

    public static void verify(ApplicationContext app, String backend) {
        var jdbc = new CountingJdbc(app.getBean(JdbcTemplate.class).getDataSource());
        var mapper = new CountingMapper();
        var reader = new MemorySqlQueryAdapter(jdbc, mapper, Clock.systemUTC(), backend);
        var stub = mock(TextEmbedder.class);
        var query = new EmbeddingVector("fixture-rank", new float[] {1, 0});
        var orthogonal = new EmbeddingVector(query.model(), new float[] {0, 1});
        when(stub.available()).thenReturn(true);
        when(stub.embedQuery(anyString())).thenReturn(query);
        var service = new ContextService(
                reader,
                stub,
                new BruteForceVectorStore(jdbc),
                new MemoryRecallProperties(),
                RecallTelemetry.noop(),
                app.getBean(ProjectScopeResolver.class));
        String id = UUID.randomUUID().toString();
        String project = "/fixture/" + id;
        String alias = project + "-worktree";
        app.getBean(ProjectAliasService.class).put(new ProjectAliasRequest(alias, project));
        Instant now = Instant.now();
        jdbc.update("""
            INSERT INTO agent_sessions(id, source, client_session_id, title, cwd, started_at, last_seen_at)
            VALUES (?, 'fixture', ?, 'Fixture', ?, ?, ?)
            """, id, id, project, now.toString(), now.toString());
        List<Object[]> events = new ArrayList<>();
        List<Object[]> vectors = new ArrayList<>();
        var third = new EmbeddingVector(query.model(), new float[] {0.8f, 0.6f});
        String payload = "{\"fixture\":\"" + "x".repeat(8192) + "\"}";
        for (int i = 0; i < 86; i++) {
            String eid = id + "-" + i;
            String scope = i == 81 ? alias : i == 83 ? project + "-other" : project;
            String kind = i == 85 ? "Observation" : "Decision";
            String observed = i == 84
                    ? now.minus(4, ChronoUnit.DAYS).toString()
                    : now.minusSeconds(i).toString();
            String text = i == 81 ? "ÜBERGABE" : i < 2 ? "fallback-marker" : "fixture";
            events.add(
                    new Object[] {eid, id, id, kind, text, payload, "{\"repo\":\"" + scope + "\"}", observed, scope});
            vectors.add(new Object[] {
                eid, query.model(), i == 79 ? third.toBlob() : i < 80 ? orthogonal.toBlob() : query.toBlob(), observed
            });
        }
        jdbc.batchUpdate("""
            INSERT INTO agent_events(id, session_id, source, client_session_id, event_type, text, tool_input_json, metadata_json, observed_at, project_key)
            VALUES (?, ?, 'fixture', ?, ?, ?, ?, ?, ?, ?)
            """, events);
        jdbc.batchUpdate("""
            INSERT INTO memory_embeddings(target_kind,target_id,model,dimensions,vector,content_hash,embedded_at)
            VALUES ('event', ?, ?, 2, ?, 'fixture', ?)
            """, vectors);
        jdbc.update("INSERT INTO decision_replacements VALUES (?,?,?)", id + "-82", id + "-80", now.toString());

        var ranked = service.recall(null, alias, "unrelated topic", 24, List.of("decision"), 2, false);
        assertThat(ranked.mode()).isEqualTo("hybrid");
        assertThat(ranked.items()).extracting(RecalledItem::eventId).containsExactly(id + "-80", id + "-81");
        assertThat(ranked.items()).extracting(RecalledItem::score).containsExactly(1.0, 1.0);
        assertThat(jdbc.bodyReads).isOne();
        assertThat(mapper.rows).isEqualTo(2);

        var historical = service.recall(null, project, "unrelated topic", 24, List.of("decision"), 4, true);
        assertThat(historical.items())
                .extracting(RecalledItem::eventId)
                .containsExactly(id + "-80", id + "-81", id + "-82", id + "-79");
        assertThat(jdbc.bodyReads).isEqualTo(2);
        assertThat(mapper.rows).isEqualTo(6);

        when(stub.embedQuery(anyString())).thenThrow(new IllegalStateException("fixture unavailable"));
        var fallback = service.recall(null, project, "fallback-marker", 24, List.of("decision"), 1, false);
        assertThat(fallback.mode()).isEqualTo("lexical");
        assertThat(fallback.items()).extracting(RecalledItem::eventId).containsExactly(id + "-0");
        assertThat(fallback.items().getFirst().score()).isNull();
        assertThat(jdbc.bodyReads).isEqualTo(3);
        assertThat(mapper.rows).isEqualTo(7);

        doReturn(query).when(stub).embedQuery(anyString());
        var implicit = service.recall("übergabe", 24, List.of("decision"), 3);
        assertThat(implicit.items()).extracting(RecalledItem::eventId).containsExactly(id + "-81");

        doAnswer(ignored -> {
                    jdbc.update(
                            "INSERT INTO decision_replacements VALUES (?,?,?)", id + "-80", id + "-70", now.toString());

                    return query;
                })
                .when(stub)
                .embedQuery(anyString());
        var replacedDuringRanking = service.recall(null, project, "unrelated topic", 24, List.of("decision"), 2, false);
        assertThat(replacedDuringRanking.items())
                .extracting(RecalledItem::eventId)
                .containsExactly(id + "-81", id + "-79");
    }

    private static final class CountingJdbc extends JdbcTemplate {
        int bodyReads;

        CountingJdbc(DataSource dataSource) {
            super(dataSource);
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            if (sql.contains("e.tool_input_json")) bodyReads++;

            return super.query(sql, mapper, args);
        }
    }

    private static final class CountingMapper extends ObjectMapper {
        int rows;

        @Override
        public <T> T readValue(String json, TypeReference<T> type) throws JsonProcessingException {
            rows++;

            return super.readValue(json, type);
        }
    }
}
