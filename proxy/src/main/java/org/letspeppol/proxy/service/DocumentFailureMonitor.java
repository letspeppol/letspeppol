package org.letspeppol.proxy.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.letspeppol.proxy.exception.DuplicateRequestException;
import org.letspeppol.proxy.model.AccessPoint;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.io.IOException;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

@Slf4j
@Component
public class DocumentFailureMonitor {

    private static final int INBOX_TRANSPORT_FAILURE_THRESHOLD = 3;

    public enum SendReason {
        AUTHORIZATION_RETRY, SEND_ATTEMPT_FAILED, SEND_DEFERRED, DELIVERY_STATUS_UNAVAILABLE
    }

    private final Map<AccessPoint, Counter> importFailures = new EnumMap<>(AccessPoint.class);
    private final Map<AccessPoint, Counter> sendFailures = new EnumMap<>(AccessPoint.class);
    // Only the fixed-delay inbox scheduler updates these streaks.
    private final Map<AccessPoint, Integer> inboxTransportFailures = new EnumMap<>(AccessPoint.class);

    public DocumentFailureMonitor(MeterRegistry registry) {
        // Register zero values so the first failure is visible to an increase() query after scraping.
        for (AccessPoint accessPoint : AccessPoint.values()) {
            String[] tags = {"service", "proxy", "access_point", accessPoint.name()};
            importFailures.put(accessPoint, registry.counter("peppol_import_failures_total", tags));
            sendFailures.put(accessPoint, registry.counter("peppol_send_failures_total", tags));
        }
    }

    public void receiveInboxItem(AccessPoint accessPoint, String documentId, Runnable receive) {
        try {
            receive.run();
        } catch (DuplicateRequestException e) {
            // The receiver found the committed document and already acknowledged it.
            log.debug("Inbox document {} from {} was already stored", documentId, accessPoint);
        } catch (RuntimeException e) {
            importFailed(accessPoint, documentId, e);
        }
    }

    public void importFailed(AccessPoint accessPoint, Object documentId, RuntimeException error) {
        importFailures.get(accessPoint).increment();
        log.error("PEPPOL_IMPORT_FAILED document={} reason={} accessPoint={}",
                documentId, importReason(error), accessPoint);
    }

    public void inboxPollSucceeded(AccessPoint accessPoint) {
        inboxTransportFailures.remove(accessPoint);
    }

    public void inboxPollFailed(AccessPoint accessPoint, Exception error) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(error);
        if (error instanceof WebClientRequestException && (cause instanceof IOException || cause instanceof TimeoutException)) {
            if (inboxTransportFailures.merge(accessPoint, 1, Integer::sum) < INBOX_TRANSPORT_FAILURE_THRESHOLD) {
                return;
            }
        } else {
            inboxTransportFailures.remove(accessPoint);
        }
        importFailures.get(accessPoint).increment();
        log.error("PEPPOL_IMPORT_FAILED document=- reason=inbox_poll_failed accessPoint={} cause={}",
                accessPoint, importReason(error), error);
    }

    private String importReason(Throwable error) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(error);
        if (cause instanceof DataBufferLimitException) {
            return "response_too_large";
        }
        for (Throwable candidate = error; candidate != null; candidate = candidate.getCause()) {
            if (candidate instanceof WebClientResponseException response && response.getStatusCode().isError()) {
                return "http_" + response.getStatusCode().value();
            }
        }
        return cause.getClass().getSimpleName();
    }

    public void sendFailed(AccessPoint accessPoint, UUID documentId, SendReason reason) {
        sendFailures.get(accessPoint).increment();
        log.error("PEPPOL_OUTBOUND_FAILED document={} reason={} accessPoint={}",
                documentId, reason.name().toLowerCase(Locale.ROOT), accessPoint);
    }
}
