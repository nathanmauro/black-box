package dev.nathan.sbaagentic.platform.internal.adapter.in.web;

import dev.nathan.sbaagentic.platform.internal.application.DoctorTraffic;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;

/** Uses the existing HTTP observation lifecycle, including asynchronous completion. */
@Component
public class DoctorRequestObserver implements ObservationHandler<ServerRequestObservationContext> {
    private final DoctorTraffic traffic;

    public DoctorRequestObserver(DoctorTraffic traffic) {
        this.traffic = traffic;
    }

    @Override
    public boolean supportsContext(Observation.Context context) {

        return context instanceof ServerRequestObservationContext;
    }

    @Override
    public void onStop(ServerRequestObservationContext context) {
        var request = context.getCarrier();
        var response = context.getResponse();
        if (request == null || response == null) {

            return;
        }
        String path = request.getRequestURI();
        int offset = request.getContextPath().length();
        boolean api = path.startsWith("/api/", offset)
                || path.startsWith("/mcp/", offset)
                || path.substring(offset).equals("/mcp");
        if (api && !path.substring(offset).equals("/api/diagnostics/doctor")) {
            traffic.completed(response.getStatus());
        }
    }
}
