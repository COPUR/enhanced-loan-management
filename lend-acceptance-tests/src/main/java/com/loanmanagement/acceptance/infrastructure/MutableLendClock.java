package com.loanmanagement.acceptance.infrastructure;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

public final class MutableLendClock extends Clock {

    public static final Instant DEFAULT_INITIAL = Instant.parse("2026-12-05T09:00:00Z");

    private final AtomicReference<Instant> current = new AtomicReference<>(DEFAULT_INITIAL);

    public void reset() {
        current.set(DEFAULT_INITIAL);
    }

    public void set(Instant instant) {
        current.set(instant);
    }

    public void advance(Duration delta) {
        current.updateAndGet(now -> now.plus(delta));
    }

    public void rewind(Duration delta) {
        current.updateAndGet(now -> now.minus(delta));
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
        return current.get();
    }
}
