package org.letspeppol.proxy.service;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.letspeppol.proxy.model.AccessPoint;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.letspeppol.proxy.service.DocumentFailureMonitor.SendReason.DELIVERY_REJECTED;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DocumentFailureMonitorTest {
    @Test
    void terminalSendFailureIsCountedOnlyAfterTheDocumentStateCommits() throws Exception {
        var source = mock(DataSource.class);
        var connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var metrics = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            var monitor = new DocumentFailureMonitor(metrics);
            var document = UUID.randomUUID();
            String sample = "peppol_send_failures_total{access_point=\"SCRADA\",service=\"proxy\"} ";

            tx.executeWithoutResult(status -> {
                monitor.terminalSendFailed(AccessPoint.SCRADA, document, DELIVERY_REJECTED);
                status.setRollbackOnly();
            });
            assertThat(metrics.scrape()).contains(sample + "0.0");

            tx.executeWithoutResult(status -> monitor.terminalSendFailed(AccessPoint.SCRADA, document, DELIVERY_REJECTED));
            assertThat(metrics.scrape()).contains(sample + "1.0");
        } finally {
            metrics.close();
        }
    }
}
