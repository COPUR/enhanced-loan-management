package com.loanmanagement.marketplace.infrastructure.adapter.persistence;

import com.loanmanagement.marketplace.domain.model.LoanOfferSession;
import com.loanmanagement.marketplace.domain.model.LoanRequestId;
import com.loanmanagement.marketplace.domain.model.OfferRequestStatus;
import com.loanmanagement.marketplace.domain.port.OfferSessionRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Repository
public class InMemoryOfferSessionRepository implements OfferSessionRepository {

    private final Map<String, LoanOfferSession> sessions = new ConcurrentHashMap<>();

    @Override
    public LoanOfferSession save(LoanOfferSession session) {
        sessions.put(session.getRequestId().getValue(), session);
        return session;
    }

    @Override
    public Optional<LoanOfferSession> findById(LoanRequestId requestId) {
        return Optional.ofNullable(sessions.get(requestId.getValue()));
    }

    @Override
    public List<LoanOfferSession> findAllOpen() {
        return sessions.values().stream()
                .filter(s -> s.getStatus() == OfferRequestStatus.OPEN)
                .toList();
    }
}
