package org.letspeppol.kyc.service;

import lombok.extern.slf4j.Slf4j;
import org.letspeppol.kyc.exception.KycErrorCodes;
import org.letspeppol.kyc.exception.TooManyRequestsException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Contracts prepared for signing, waiting for the director's eID signature. Each one is a PDF on disk
 * plus the digest the server asked the eID card to sign. The digest binds the signature to OUR contract
 * and makes a prepared signing single-use (anti-replay).
 * <p>
 * Preparing is a public endpoint, so the store is bounded: entries and files expire after a TTL,
 * the number of pending signings is capped, and a finished or failed signing removes its file.
 * State is in-memory per instance; files left behind by a restart are swept by age.
 */
@Slf4j
@Component
public class PreparedContractStore {

    private static final String FILE_PREFIX = "contract_en_";
    private static final String FILE_SUFFIX = "_prepare.pdf";
    // Strict base64 charset only; the '/' and '+' base64 may contain are mapped to filesystem-safe
    // characters and the charset rules out path separators / '..' traversal in the contract filename.
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9+/=]{1,64}$");

    private record Pending(String digest, Instant preparedAt) {
    }

    private final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();
    private final Path directory;
    private final Duration ttl;
    private final int maxPending;
    private final Clock clock;

    @Autowired
    public PreparedContractStore(@Value("${contract.data.dir:#{null}}") String dataDirectory,
                                 @Value("${contract.prepared.ttl-minutes:60}") long ttlMinutes,
                                 @Value("${contract.prepared.max-pending:1000}") int maxPending) throws IOException {
        this(dataDirectory, Duration.ofMinutes(ttlMinutes), maxPending, Clock.systemUTC());
    }

    PreparedContractStore(String dataDirectory, Duration ttl, int maxPending, Clock clock) throws IOException {
        String baseDirectory = dataDirectory == null || dataDirectory.isBlank() ? System.getProperty("java.io.tmpdir") : dataDirectory;
        this.directory = Files.createDirectories(Path.of(baseDirectory, "temp"));
        this.ttl = ttl;
        this.maxPending = maxPending;
        this.clock = clock;
    }

    public File file(String id) {
        return directory.resolve(FILE_PREFIX + safeName(id) + FILE_SUFFIX).toFile();
    }

    public void ensureCapacityFor(String id) {
        String key = safeName(id);
        if (pending.containsKey(key) || pending.size() < maxPending) {
            return;
        }
        purgeExpired();
        if (pending.size() >= maxPending) {
            log.warn("Refusing to prepare a contract: {} signings are already pending", pending.size());
            throw new TooManyRequestsException(KycErrorCodes.TOO_MANY_REQUESTS);
        }
    }

    public void register(String id, String digest) {
        pending.put(safeName(id), new Pending(digest, clock.instant()));
    }

    /** Returns the prepared digest once; null when it was never prepared, already used or expired. */
    public String consume(String id) {
        Pending entry = pending.remove(safeName(id));
        if (entry == null || isExpired(entry, clock.instant())) {
            return null;
        }
        return entry.digest();
    }

    public void discard(String id) {
        pending.remove(safeName(id));
        delete(file(id).toPath());
    }

    @Scheduled(fixedRate = 300_000)
    public void purgeExpired() {
        Instant now = clock.instant();
        pending.values().removeIf(entry -> isExpired(entry, now));
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, FILE_PREFIX + "*" + FILE_SUFFIX)) {
            for (Path file : files) {
                if (Files.getLastModifiedTime(file).toInstant().plus(ttl).isBefore(now)) {
                    delete(file);
                }
            }
        } catch (IOException e) {
            log.warn("Could not purge expired prepared contracts in {}: {}", directory, e.getMessage());
        }
    }

    int pendingCount() {
        return pending.size();
    }

    private boolean isExpired(Pending entry, Instant now) {
        return entry.preparedAt().plus(ttl).isBefore(now);
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("Could not delete prepared contract {}: {}", file, e.getMessage());
        }
    }

    private static String safeName(String id) {
        if (id == null || !SAFE_ID.matcher(id).matches()) {
            throw new RuntimeException("Invalid hashToFinalize");
        }
        return id.replace('/', '_').replace('+', '-').replace("=", "");
    }
}
