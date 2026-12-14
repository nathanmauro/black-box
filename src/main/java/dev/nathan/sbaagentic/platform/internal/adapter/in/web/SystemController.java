package dev.nathan.sbaagentic.platform.internal.adapter.in.web;

import dev.nathan.sbaagentic.recording.DashboardStats;
import dev.nathan.sbaagentic.recording.RecordingCatalog;
import dev.nathan.sbaagentic.summary.SummaryModelOperations;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class SystemController {

    private final RecordingCatalog repository;
    private final SummaryModelOperations localAiClient;

    public SystemController(RecordingCatalog repository, SummaryModelOperations localAiClient) {
        this.repository = repository;
        this.localAiClient = localAiClient;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return Map.of(
                "storage", repository.stats(),
                "localAi", localAiClient.health());
    }

    @GetMapping("/stats")
    public DashboardStats stats() {
        return repository.dashboardStats();
    }

    @GetMapping("/health/local-ai")
    public Object localAiHealth() {
        return localAiClient.health();
    }
}
