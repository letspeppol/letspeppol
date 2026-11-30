package org.letspeppol.kyc.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.letspeppol.kyc.exception.TooManyRequestsException;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PreparedContractStoreTest {

    private static final Duration TTL = Duration.ofMinutes(60);

    @TempDir
    Path dataDirectory;

    private MutableClock clock;
    private PreparedContractStore store;

    @BeforeEach
    void setUp() throws IOException {
        clock = new MutableClock(Instant.parse("2026-11-30T10:00:00Z"));
        store = new PreparedContractStore(dataDirectory.toString(), TTL, 2, clock);
    }

    @Test
    void preparedDigestCanBeConsumedOnce() {
        store.register("abc", "digest");

        assertThat(store.consume("abc")).isEqualTo("digest");
        assertThat(store.consume("abc")).isNull();
    }

    @Test
    void expiredDigestCannotBeConsumed() {
        store.register("abc", "digest");
        clock.advance(TTL.plusSeconds(1));

        assertThat(store.consume("abc")).isNull();
    }

    @Test
    void filesStayInsideTheTempDirectoryWithFilesystemSafeNames() {
        assertThat(store.file("a+b/c==").toPath())
                .isEqualTo(dataDirectory.resolve("temp").resolve("contract_en_a-b_c_prepare.pdf"));
        assertThatThrownBy(() -> store.file("../../etc/passwd")).hasMessage("Invalid hashToFinalize");
    }

    @Test
    void discardRemovesTheFileAndTheDigest() throws IOException {
        File file = writePreparedFile("abc");
        store.register("abc", "digest");

        store.discard("abc");

        assertThat(file).doesNotExist();
        assertThat(store.consume("abc")).isNull();
    }

    @Test
    void purgeRemovesExpiredDigestsAndFilesButKeepsFreshOnes() throws IOException {
        File stale = writePreparedFile("stale");
        store.register("stale", "digest");
        File orphan = writePreparedFile("orphan");
        clock.advance(TTL.plusSeconds(1));
        File fresh = writePreparedFile("fresh");
        store.register("fresh", "digest");
        Files.setLastModifiedTime(stale.toPath(), FileTime.from(clock.instant().minus(TTL).minusSeconds(1)));
        Files.setLastModifiedTime(orphan.toPath(), FileTime.from(clock.instant().minus(TTL).minusSeconds(1)));
        Files.setLastModifiedTime(fresh.toPath(), FileTime.from(clock.instant()));

        store.purgeExpired();

        assertThat(stale).doesNotExist();
        assertThat(orphan).doesNotExist();
        assertThat(fresh).exists();
        assertThat(store.pendingCount()).isEqualTo(1);
        assertThat(store.consume("fresh")).isEqualTo("digest");
    }

    @Test
    void refusesNewSigningsOncePendingSigningsReachTheCap() {
        store.register("first", "digest");
        store.register("second", "digest");

        assertThatThrownBy(() -> store.ensureCapacityFor("third")).isInstanceOf(TooManyRequestsException.class);
    }

    @Test
    void preparingTheSameSigningAgainDoesNotCountTowardsTheCap() {
        store.register("first", "digest");
        store.register("second", "digest");

        store.ensureCapacityFor("second");
        store.register("second", "new digest");

        assertThat(store.pendingCount()).isEqualTo(2);
        assertThat(store.consume("second")).isEqualTo("new digest");
    }

    @Test
    void expiredSigningsFreeCapacity() {
        store.register("first", "digest");
        store.register("second", "digest");
        clock.advance(TTL.plusSeconds(1));

        store.ensureCapacityFor("third");

        assertThat(store.pendingCount()).isZero();
    }

    private File writePreparedFile(String id) throws IOException {
        File file = store.file(id);
        Files.writeString(file.toPath(), "%PDF-1.7");
        return file;
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
