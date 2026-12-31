package com.p2pchat.daemon.session;

import com.p2pchat.model.PeerId;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class SessionRepairTest {

    /** Stand-ins named like the libsignal exceptions; the classification goes by name. */
    private static final class NoSessionException extends Exception { }
    private static final class DuplicateMessageException extends Exception { }
    private static final class ReusedBaseKeyException extends Exception { }
    private static final class UntrustedIdentityException extends Exception { }

    @Test
    void onlyErrorsAFreshSessionCanFixCountAsUnreadable() {
        assertThat(SessionRepair.isUnreadable(new NoSessionException())).isTrue();
        assertThat(SessionRepair.isUnreadable(new RuntimeException(new NoSessionException()))).isTrue();
        assertThat(SessionRepair.isUnreadable(new ReusedBaseKeyException())).isTrue();
        assertThat(SessionRepair.isUnreadable(new DuplicateMessageException())).isFalse();
        assertThat(SessionRepair.isUnreadable(new UntrustedIdentityException())).isFalse();
        assertThat(SessionRepair.isUnreadable(new IllegalArgumentException("bad frame"))).isFalse();
    }

    @Test
    void theCooldownIsPerPeerAndSurvivesARestart(@TempDir Path tempDir) throws Exception {
        try (SqliteDatabase database = SqliteDatabase.openOrCreate(tempDir)) {
            SqliteStorageService storage = new SqliteStorageService(database);
            AtomicLong clock = new AtomicLong(1_000_000L);
            PeerId alice = PeerId.of("12D3KooWAlice");
            SessionRepair repair = new SessionRepair(storage, clock::get);
            Duration hour = Duration.ofHours(1);

            assertThat(repair.tryAcquire("repair", alice, hour)).isTrue();
            assertThat(repair.tryAcquire("repair", alice, hour)).isFalse();
            assertThat(repair.tryAcquire("repair", PeerId.of("12D3KooWBob"), hour)).isTrue();
            assertThat(new SessionRepair(storage, clock::get).tryAcquire("repair", alice, hour)).isFalse();

            clock.addAndGet(hour.toMillis());
            assertThat(repair.tryAcquire("repair", alice, hour)).isTrue();
            repair.release("repair", alice);
            assertThat(repair.tryAcquire("repair", alice, hour)).isTrue();
        }
    }
}
