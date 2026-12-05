package com.loanmanagement.bnpl.infrastructure.adapter.persistence;

import com.loanmanagement.bnpl.application.exception.IdempotencyConflictException;
import com.loanmanagement.bnpl.application.port.BnplIdempotencyPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class InMemoryBnplIdempotencyStore implements BnplIdempotencyPort {

    public static final Duration DEFAULT_TTL = Duration.ofHours(24);

    private record StoredEntry(String requestHash, Object response, Instant createdAt, Instant expiresAt) {
        boolean isExpiredAt(Instant now) {
            return !now.isBefore(expiresAt);
        }
    }

    private final Map<String, StoredEntry> entries = new ConcurrentHashMap<>();
    private final Clock clock;
    private final Duration ttl;

    public InMemoryBnplIdempotencyStore() {
        this(Clock.systemUTC(), DEFAULT_TTL);
    }

    public InMemoryBnplIdempotencyStore(Clock clock) {
        this(clock, DEFAULT_TTL);
    }

    public InMemoryBnplIdempotencyStore(Clock clock, Duration ttl) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.ttl = Objects.requireNonNull(ttl, "ttl must not be null");
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
    }

    @Autowired
    public InMemoryBnplIdempotencyStore(ObjectProvider<Clock> clockProvider) {
        this(clockProvider.getIfAvailable(Clock::systemUTC), DEFAULT_TTL);
    }

    @Override
    public <T> Optional<T> findReplay(String key, String requestHash, Class<T> responseType) {
        Instant now = clock.instant();
        StoredEntry existing = entries.get(key);
        if (existing == null) {
            return Optional.empty();
        }
        if (existing.isExpiredAt(now)) {
            entries.remove(key, existing);
            return Optional.empty();
        }
        if (!existing.requestHash().equals(requestHash)) {
            throw new IdempotencyConflictException("Idempotency-Key reused with mismatched payload: " + key);
        }
        return Optional.of(responseType.cast(existing.response()));
    }

    @Override
    public void save(String key, String requestHash, Object response) {
        Instant now = clock.instant();
        entries.entrySet().removeIf(entry -> entry.getValue().isExpiredAt(now));
        Instant expiresAt = now.plus(ttl);
        entries.compute(key, (ignored, existing) ->
                (existing == null || existing.isExpiredAt(now))
                        ? new StoredEntry(requestHash, response, now, expiresAt)
                        : existing);
    }

    @Override
    public String hashPayload(String canonicalPayload) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
