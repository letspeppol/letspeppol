package org.letspeppol.proxy.service;

import io.micrometer.core.instrument.Counter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.letspeppol.proxy.dto.UblDocumentDto;
import org.letspeppol.proxy.exception.DuplicateRequestException;
import org.letspeppol.proxy.mapper.UblDocumentMapper;
import org.letspeppol.proxy.model.*;
import org.letspeppol.proxy.repository.AppLinkRepository;
import org.letspeppol.proxy.repository.UblDocumentRepository;
import org.letspeppol.proxy.util.HashUtil;
import org.letspeppol.proxy.util.UblParser;
import org.letspeppol.proxy.exception.UblException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@RequiredArgsConstructor
@Transactional
@Service
public class UblDocumentReceiverService {

    private final UblDocumentRepository ublDocumentRepository;
    private final AppLinkRepository appLinkRepository;
    private final BackupService backupService;
    private final BalanceService balanceService;
    private final Counter documentReceivedCounter;

    public List<UblDocumentDto> findAllNew(String ownerPeppolId, int limit) {
        var pageable = PageRequest.of(0, limit, Sort.by("createdOn").ascending());
        return ublDocumentRepository.findAllNewByOwnerPeppolId(ownerPeppolId, 0, List.of(DocumentDirection.INCOMING, DocumentDirection.OUTGOING), pageable)
                .stream()
                .filter(ublDocument -> ublDocument.getAccessPoint() != null)
                .map(UblDocumentMapper::toDto)
                .toList();
    }

    public List<UblDocumentDto> findAllNewByAppLink(UUID uid, int limit) {
        var pageable = PageRequest.of(0, limit, Sort.by("createdOn").descending());
        return ublDocumentRepository.findAllNewByLinkedUid(uid, 0, List.of(DocumentDirection.INCOMING, DocumentDirection.OUTGOING), pageable)
                .stream()
                .filter(ublDocument -> ublDocument.getAccessPoint() != null)
                .map(UblDocumentMapper::toDto)
                .toList();
    }

    @Transactional(readOnly = true)
    public boolean hasReceived(AccessPoint accessPoint, String accessPointId, String receiverPeppolId) {
        return ublDocumentRepository.existsByAccessPointAndAccessPointIdAndOwnerPeppolIdAndDirection(
                accessPoint, accessPointId, receiverPeppolId, DocumentDirection.INCOMING);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void createAsReceived(String senderPeppolId, String receiverPeppolId, String ubl, AccessPoint accessPoint, String accessPointId, Runnable afterCommit) {
        DocumentType documentType;
        try {
            // Classify the actual UBL; access points may label self-billing as ordinary billing.
            documentType = UblParser.parseDocumentType(ubl);
        } catch (javax.xml.parsers.ParserConfigurationException | java.io.IOException | org.xml.sax.SAXException e) {
            throw new UblException("Could not classify received UBL: " + e.getMessage());
        }
        String hash = HashUtil.sha256(ubl);
        if (hasReceived(accessPoint, accessPointId, receiverPeppolId)
                || ublDocumentRepository.existsByHashAndOwnerPeppolIdAndDirection(hash, receiverPeppolId, DocumentDirection.INCOMING)) {
            log.debug("Receiving duplicate document {} from Access Point {}", accessPointId, accessPoint);
            if (afterCommit != null) {
                afterCommit.run(); // A document that is already stored can be acknowledged again.
            }
            throw new DuplicateRequestException("UblDocument " + accessPointId + " is already received");
        }

        UblDocument ublDocument = new UblDocument(
                UUID.randomUUID(), //No autogeneration used
                DocumentDirection.INCOMING, //AP can not overwrite this value : ublDocumentDto.direction(),
                documentType,
                receiverPeppolId,
                senderPeppolId,
                Instant.now(), //setting manual because we need this value to return and @Transactional will postpone it and the return dto has null
                null,
                Instant.now(),
                null,
                ubl,
                hash,
                0,
                null,
                accessPoint,
                accessPointId, //Unique
                null
        );
        ublDocument = ublDocumentRepository.save(ublDocument); //This is needed as it is a new
        backupService.backupReceivedFile(ublDocument);
        UUID documentId = ublDocument.getId();
        Runnable onCommit = () -> {
            log.info("Successfully received document {} from Peppol Access Point {} | balance = {}",
                    documentId, accessPoint, balanceService.decrement());
            if (afterCommit != null) {
                afterCommit.run();
                documentReceivedCounter.increment();
            }
        };
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    onCommit.run();
                }
            });
        } else {
            onCommit.run();
        }
    }

    public void downloaded(List<UUID> ids, String ownerPeppolId, boolean noArchive) {
        downloaded(ids, ownerPeppolId, null, noArchive);
    }

    public void downloaded(List<UUID> ids, UUID appUid, boolean noArchive) {
        downloaded(ids, null, appUid, noArchive);
    }

    public void downloaded(List<UUID> ids, String ownerPeppolId, UUID appUid, boolean noArchive) {
        for (UUID id : ids) {
            Optional<UblDocument> optionalUblDocument = ublDocumentRepository.findById(id);
            if (optionalUblDocument.isEmpty()) {
                log.error("Document {} not found for {} when trying to flag as downloaded", id, ownerPeppolId);
                continue;
            }
            UblDocument ublDocument = optionalUblDocument.get();
            if (ownerPeppolId != null && !ublDocument.getOwnerPeppolId().equals(ownerPeppolId)) {
                log.error("Document {} is owned by {} and not {} when trying to flag as downloaded", id, ublDocument.getOwnerPeppolId(), ownerPeppolId);
                continue;
            }
            if (ownerPeppolId == null && !appLinkRepository.existsById(new AppLink.AppLinkId(ublDocument.getOwnerPeppolId(), appUid))) {
                log.error("Document {} is owned by {} and App {} has no access when trying to flag as downloaded", id, ublDocument.getOwnerPeppolId(), appUid);
                continue;
            }
            if (ublDocument.getAccessPoint() == null) {
                log.error("Document {} is not yet processed for {} when trying to flag as downloaded", id, ownerPeppolId);
                continue; //Ignoring unprocessed ubl documents
            }
            ublDocument.setDownloadCount(ublDocument.getDownloadCount() + 1);
            if (noArchive) { //Set to No-Archive
                ublDocument.setUbl(null);
                backupService.clearBackupFile(ublDocument);
            }
            // ublDocument = ublDocumentRepository.save(ublDocument); //This can be remove due to @Transactional
        }
    }

}
