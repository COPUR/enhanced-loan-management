package com.loanmanagement.bnpl.application.port;

import java.util.Optional;

public interface BnplIdempotencyPort {

    <T> Optional<T> findReplay(String key, String requestHash, Class<T> responseType);

    void save(String key, String requestHash, Object response);

    String hashPayload(String canonicalPayload);
}
