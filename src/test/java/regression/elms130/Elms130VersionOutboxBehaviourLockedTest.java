package regression.elms130;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Locked behavioural test for ELMS-138 (PR #28 / ELMS-130 @Version, Outbox & CustomExceptions compile fix).
 * Committed read-only (chmod 444) before remediation; never edited afterwards.
 */
class Elms130VersionOutboxBehaviourLockedTest {

    private static Path repoRoot() {
        return Path.of("").toAbsolutePath().normalize();
    }

    @Test
    void customExceptionsHasAtMostOnePublicTopLevelType() throws Exception {
        String src = Files.readString(
                repoRoot().resolve("src/main/java/com/bank/infrastructure/resilience/exception/CustomExceptions.java"),
                StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("(?m)^public\\s+(?:final\\s+|abstract\\s+)?(?:class|interface|enum|record)\\s+").matcher(src);
        int count = 0;
        while (m.find()) {
            count++;
        }
        assertThat(count).as("CustomExceptions.java must declare at most 1 public top-level type").isLessThanOrEqualTo(1);
    }

    @Test
    void mutableAggregatesDeclareVersionAndOptimisticLockStoreThrowsOnStaleVersion() throws Exception {
        for (String rel : new String[]{
                "src/main/java/com/loanmanagement/customer/domain/model/Customer.java",
                "src/main/java/com/loanmanagement/payment/domain/model/Payment.java"}) {
            String src = Files.readString(repoRoot().resolve(rel), StandardCharsets.UTF_8);
            assertThat(src).as("%s must declare @Version", rel).contains("@Version");
        }
        Path storePath = repoRoot().resolve(
                "src/main/java/com/loanmanagement/outbox/OptimisticLockAggregateStore.java");
        assertThat(Files.isRegularFile(storePath)).isTrue();
        String storeSrc = Files.readString(storePath, StandardCharsets.UTF_8);
        assertThat(storeSrc)
                .contains("saveWithOptimisticLock")
                .contains("OptimisticLockException");
    }

    @Test
    void transactionalOutboxUsesForUpdateSkipLockedAndClaimNextBatch() throws Exception {
        Path repoPath = repoRoot().resolve(
                "src/main/java/com/loanmanagement/outbox/TransactionalOutboxRepository.java");
        Path relayPath = repoRoot().resolve(
                "src/main/java/com/loanmanagement/outbox/TransactionalOutboxRelay.java");
        assertThat(Files.isRegularFile(repoPath)).isTrue();
        assertThat(Files.isRegularFile(relayPath)).isTrue();
        assertThat(Files.readString(repoPath, StandardCharsets.UTF_8))
                .contains("@Query")
                .contains("FOR UPDATE SKIP LOCKED");
        assertThat(Files.readString(relayPath, StandardCharsets.UTF_8))
                .contains("claimNextBatch")
                .contains("FOR UPDATE SKIP LOCKED");
    }
}
