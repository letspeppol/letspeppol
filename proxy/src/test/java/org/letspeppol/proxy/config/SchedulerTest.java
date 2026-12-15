package org.letspeppol.proxy.config;

import org.junit.jupiter.api.Test;
import org.letspeppol.proxy.model.AccessPoint;
import org.letspeppol.proxy.service.AccessPointServiceInterface;
import org.letspeppol.proxy.service.DocumentFailureMonitor;
import org.letspeppol.proxy.service.UblDocumentSchedulerService;

import java.util.List;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SchedulerTest {

    @Test
    void receivesDocumentsFromEveryActiveAccessPoint() {
        UblDocumentSchedulerService documentSchedulerService = mock(UblDocumentSchedulerService.class);
        AccessPointServiceInterface recommandService = mock(AccessPointServiceInterface.class);
        AccessPointServiceInterface scradaService = mock(AccessPointServiceInterface.class);

        when(recommandService.getType()).thenReturn(AccessPoint.RECOMMAND);
        when(scradaService.getType()).thenReturn(AccessPoint.SCRADA);
        var monitor = mock(DocumentFailureMonitor.class);

        Scheduler scheduler = new Scheduler(documentSchedulerService, List.of(recommandService, scradaService), monitor);
        scheduler.receiveNewDocuments();

        verify(recommandService).receiveDocuments();
        verify(scradaService).receiveDocuments();
        verify(monitor).inboxPollSucceeded(AccessPoint.RECOMMAND);
        verify(monitor).inboxPollSucceeded(AccessPoint.SCRADA);
    }

    @Test
    void continuesReceivingWhenOneAccessPointFails() {
        UblDocumentSchedulerService documentSchedulerService = mock(UblDocumentSchedulerService.class);
        AccessPointServiceInterface recommandService = mock(AccessPointServiceInterface.class);
        AccessPointServiceInterface scradaService = mock(AccessPointServiceInterface.class);
        var failure = new RuntimeException("Recommand unavailable");
        doThrow(failure).when(recommandService).receiveDocuments();
        when(recommandService.getType()).thenReturn(AccessPoint.RECOMMAND);
        when(scradaService.getType()).thenReturn(AccessPoint.SCRADA);
        var monitor = mock(DocumentFailureMonitor.class);

        Scheduler scheduler = new Scheduler(documentSchedulerService, List.of(recommandService, scradaService), monitor);
        scheduler.receiveNewDocuments();

        verify(recommandService).receiveDocuments();
        verify(scradaService).receiveDocuments();
        verify(monitor).inboxPollFailed(AccessPoint.RECOMMAND, failure);
        verify(monitor).inboxPollSucceeded(AccessPoint.SCRADA);
        verify(monitor, never()).inboxPollSucceeded(AccessPoint.RECOMMAND);
    }
}
