package org.letspeppol.proxy.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.net.SocketException;
import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.letspeppol.proxy.model.AccessPoint.RECOMMAND;
import static org.letspeppol.proxy.model.AccessPoint.SCRADA;

class DocumentFailureMonitorTest {
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final DocumentFailureMonitor monitor = new DocumentFailureMonitor(metrics);
    private final Logger logger = (Logger) LoggerFactory.getLogger(DocumentFailureMonitor.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final WebClientRequestException reset = new WebClientRequestException(
            new SocketException("Connection reset by peer"), HttpMethod.GET,
            URI.create("https://access-point.example/inbox"), HttpHeaders.EMPTY);

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void close() {
        logger.detachAppender(logs);
        logs.stop();
        metrics.close();
    }

    @Test
    void inboxTransportFailuresAreReportedFromTheThirdConsecutiveFailurePerAccessPoint() {
        monitor.inboxPollFailed(RECOMMAND, reset);
        monitor.inboxPollFailed(RECOMMAND, reset);
        monitor.inboxPollFailed(SCRADA, reset);
        assertThat(logs.list).isEmpty();
        assertThat(recommandFailures()).isZero();

        monitor.inboxPollFailed(RECOMMAND, reset);
        assertThat(recommandFailures()).isEqualTo(1);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "PEPPOL_IMPORT_FAILED document=- reason=inbox_poll_failed accessPoint=RECOMMAND cause=SocketException");

        monitor.inboxPollFailed(RECOMMAND, reset);
        assertThat(recommandFailures()).isEqualTo(2);
    }

    @Test
    void successfulPollResetsTheStreak() {
        monitor.inboxPollFailed(RECOMMAND, reset);
        monitor.inboxPollFailed(RECOMMAND, reset);
        monitor.inboxPollSucceeded(RECOMMAND);
        monitor.inboxPollFailed(RECOMMAND, reset);
        monitor.inboxPollFailed(RECOMMAND, reset);
        assertThat(logs.list).isEmpty();
        assertThat(recommandFailures()).isZero();

        monitor.inboxPollFailed(RECOMMAND, reset);
        assertThat(recommandFailures()).isEqualTo(1);
    }

    @Test
    void documentFailuresAndNonTransportPollFailuresAreReportedImmediately() {
        monitor.inboxPollFailed(RECOMMAND, reset);
        monitor.inboxPollFailed(RECOMMAND, reset);
        monitor.receiveInboxItem(RECOMMAND, "doc-1", () -> { throw reset; });
        monitor.inboxPollFailed(RECOMMAND, new WebClientResponseException(401, "Unauthorized", HttpHeaders.EMPTY, null, null));
        assertThat(recommandFailures()).isEqualTo(2);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "PEPPOL_IMPORT_FAILED document=doc-1 reason=SocketException accessPoint=RECOMMAND",
                "PEPPOL_IMPORT_FAILED document=- reason=inbox_poll_failed accessPoint=RECOMMAND cause=http_401");

        monitor.inboxPollFailed(RECOMMAND, reset);
        assertThat(recommandFailures()).isEqualTo(2);
    }

    private double recommandFailures() {
        return metrics.get("peppol_import_failures_total").tag("access_point", RECOMMAND.name()).counter().count();
    }
}
