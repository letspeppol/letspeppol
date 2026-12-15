package org.letspeppol.proxy.config;

import lombok.RequiredArgsConstructor;
import org.letspeppol.proxy.model.AccessPoint;
import org.letspeppol.proxy.service.AccessPointServiceInterface;
import org.letspeppol.proxy.service.DocumentFailureMonitor;
import org.letspeppol.proxy.service.UblDocumentSchedulerService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@RequiredArgsConstructor
@Component
public class Scheduler {
    private final UblDocumentSchedulerService ublDocumentSchedulerService;
    private final List<AccessPointServiceInterface> accessPointServices;
    private final DocumentFailureMonitor failureMonitor;

    @Scheduled(fixedDelayString = "${scheduler.send.delay-ms:1000}")
    public void sendDueDocuments() {
        ublDocumentSchedulerService.sendDueOutgoing();
    }

    @Scheduled(fixedDelayString = "${scheduler.synchronize.delay-ms:60000}")
    public void synchronizeDocuments() {
        ublDocumentSchedulerService.synchronizeOutgoingDocuments();
    }

    @Scheduled(fixedDelayString = "${scheduler.receive.delay-ms:300000}")
    public void receiveNewDocuments() {
        for (AccessPointServiceInterface accessPointService : accessPointServices) {
            AccessPoint accessPoint = accessPointService.getType();
            try {
                accessPointService.receiveDocuments();
                failureMonitor.inboxPollSucceeded(accessPoint);
            } catch (Exception e) {
                failureMonitor.inboxPollFailed(accessPoint, e);
            }
        }
    }
}
