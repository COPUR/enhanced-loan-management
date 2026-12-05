package com.loanmanagement.acceptance.application;

public final class LendDomainExceptions {

    private LendDomainExceptions() {
    }

    public static final class KycRequiredException extends RuntimeException {
        public KycRequiredException(String message) {
            super(message);
        }
    }

    public static final class InsufficientWalletFundsException extends RuntimeException {
        public InsufficientWalletFundsException(String message) {
            super(message);
        }
    }

    public static final class ExcessiveRefundException extends RuntimeException {
        public ExcessiveRefundException(String message) {
            super(message);
        }
    }

    public static final class DisclosureRequiredException extends RuntimeException {
        public DisclosureRequiredException(String message) {
            super(message);
        }
    }

    public static final class OverpaymentNotAllowedException extends RuntimeException {
        public OverpaymentNotAllowedException(String message) {
            super(message);
        }
    }

    public static final class LendNotFoundException extends RuntimeException {
        public LendNotFoundException(String message) {
            super(message);
        }
    }

    public static final class LendIdempotencyConflictException extends RuntimeException {
        public LendIdempotencyConflictException(String message) {
            super(message);
        }
    }
}
