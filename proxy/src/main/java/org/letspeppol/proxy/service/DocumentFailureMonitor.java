package org.letspeppol.proxy.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.letspeppol.proxy.exception.DuplicateRequestException;
import org.letspeppol.proxy.model.AccessPoint;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Component
public class DocumentFailureMonitor {

    public enum SendReason {
        SENDER_NOT_REGISTERED, ACCESS_POINT_UNAVAILABLE, PROVIDER_REJECTED,
        AUTHORIZATION_RETRY, AUTHORIZATION_FAILED, SEND_ATTEMPT_FAILED, SEND_DEFERRED,
        DELIVERY_REJECTED, DELIVERY_STATUS_UNAVAILABLE
    }

    private final Map<AccessPoint, Counter> importFailures = new EnumMap<>(AccessPoint.class);
    private final Map<AccessPoint, Counter> sendFailures = new EnumMap<>(AccessPoint.class);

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

    public void inboxPollFailed(AccessPoint accessPoint, Exception error) {
        importFailures.get(accessPoint).increment();
        log.error("PEPPOL_IMPORT_FAILED document=- reason=inbox_poll_failed accessPoint={} cause={}",
                accessPoint, importReason(error));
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

    public void terminalSendFailed(AccessPoint accessPoint, UUID documentId, SendReason reason) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sendFailed(accessPoint, documentId, reason);
                }
            });
        } else {
            sendFailed(accessPoint, documentId, reason);
        }
    }
}
