package com.loanmanagement.marketplace.application.port;

import java.util.Optional;

public interface MarketplaceIdempotencyPort {

    <T> Optional<T> findReplay(String key, String requestHash, Class<T> responseType);

    void save(String key, String requestHash, Object response);

    String hashPayload(String canonicalPayload);
}
