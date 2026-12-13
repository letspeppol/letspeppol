package org.letspeppol.proxy.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.letspeppol.proxy.model.UblDocument;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.ZoneId;
import java.time.ZonedDateTime;

@Slf4j
@RequiredArgsConstructor
@Transactional
@Service
public class BackupService {

    public static final String DEFAULT_CONTENT_FOR_NO_ARCHIVE = "No Archive";

    @Value("${backup.data.dir:#{null}}")
    private String dataDirectory;
    @Value("${spring.application.name}")
    private String applicationName;

    public Path backupFilePath(UblDocument ublDocument) {
        ZonedDateTime zonedDateTime = ublDocument.getCreatedOn() == null ? ZonedDateTime.now(ZoneId.systemDefault()) : ublDocument.getCreatedOn().atZone(ZoneId.systemDefault());
        return Path.of(
                (dataDirectory == null || dataDirectory.isBlank()) ? System.getProperty("java.io.tmpdir") : dataDirectory,
                "backup",
                applicationName,
                ublDocument.getOwnerPeppolId().replace(':', '_'),
                ublDocument.getDirection().toString(),
                String.valueOf(zonedDateTime.getYear()),
                String.valueOf(zonedDateTime.getMonthValue()),
                ublDocument.getId() + ".ubl"
        );
    }

    public void backupFile(UblDocument ublDocument) {
        writeBackup(backupFilePath(ublDocument), ublDocument.getUbl());
    }

    public void backupReceivedFile(UblDocument ublDocument) {
        // Newly received documents have fresh UUIDs, so this path belongs to this import only.
        Path path = backupFilePath(ublDocument);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    // Keep the backup when the commit outcome is unknown.
                    if (status == STATUS_ROLLED_BACK) {
                        deleteFailedBackup(path);
                    }
                }
            });
            // Register cleanup before writing so it also removes a partial write on rollback.
            writeBackup(path, ublDocument.getUbl());
        } else {
            try {
                writeBackup(path, ublDocument.getUbl());
            } catch (UncheckedIOException e) {
                deleteFailedBackup(path);
                throw e;
            }
        }
    }

    private void deleteFailedBackup(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("Could not remove backup for rolled-back document: {}", path, e);
        }
    }

    private void writeBackup(Path filePath, String ubl) {
        Path parent = filePath.getParent();
        try {
            if (parent != null) {
                System.out.println("Writing backup folder to: " + parent);
                Files.createDirectories(parent);
            }
            System.out.println("Writing file as backup to: " + filePath);
            try (var writer = Files.newBufferedWriter(filePath)) {
                writer.write(ubl);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void clearBackupFile(UblDocument ublDocument) {
        Path filePath = backupFilePath(ublDocument);
        try {
            Files.writeString(filePath, DEFAULT_CONTENT_FOR_NO_ARCHIVE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
