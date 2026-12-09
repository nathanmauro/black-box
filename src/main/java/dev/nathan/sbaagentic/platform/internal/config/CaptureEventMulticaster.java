package dev.nathan.sbaagentic.platform.internal.config;

import dev.nathan.sbaagentic.recording.EventRecorded;
import dev.nathan.sbaagentic.recording.SessionStopped;
import dev.nathan.sbaagentic.recording.SessionSummaryRecorded;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.event.SimpleApplicationEventMulticaster;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.stereotype.Component;

/** Keep synchronous listener ordering and isolate consumers of already committed captures. */
@Component(AbstractApplicationContext.APPLICATION_EVENT_MULTICASTER_BEAN_NAME)
final class CaptureEventMulticaster extends SimpleApplicationEventMulticaster {
    private static final Logger log = LoggerFactory.getLogger(CaptureEventMulticaster.class);

    @Override
    protected void invokeListener(ApplicationListener<?> listener, ApplicationEvent event) {
        try {
            super.invokeListener(listener, event);
        } catch (RuntimeException ex) {
            if (!(event instanceof PayloadApplicationEvent<?> published)
                    || !(published.getPayload() instanceof EventRecorded
                            || published.getPayload() instanceof SessionStopped
                            || published.getPayload() instanceof SessionSummaryRecorded)) {
                throw ex;
            }
            log.warn(
                    "Optional {} listener {} failed",
                    published.getPayload().getClass().getSimpleName(),
                    listener,
                    ex);
        }
    }
}
