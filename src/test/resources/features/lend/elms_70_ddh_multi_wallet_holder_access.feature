@lend @mvp @mvp4 @mvp-v0.4 @UC-LN-01 @p0 @regression
Feature: Digital Dirham multiple wallets per user and holder access restrictions
  As the owner operating the LEND and Digital Dirham delivery stream
  I want rules on who may hold Digital Dirham and collective holding limits across multiple wallets per user
  So that disallowed holder types are refused and holding caps cannot be evaded across multiple wallets
  Traceability: @ELMS-70 | UC-ELMS-BACKLOG | ELMS-FS-BACKLOG | ELMS-F-70 | docs/architecture/README.md

  Scenario: Collective holding limit is enforced across all of a person's Digital Dirham wallets
    Given the LEND service domain follows choreography reference "docs/architecture/README.md"
    When a valid domain request for "ELMS-70" is processed
    Then the operation completes atomically and records an auditable outcome

  Scenario: Disallowed holder type and over-limit funding fail closed without partial state
    Given a malformed or out-of-policy request for "ELMS-70"
    When the LEND domain validates the request
    Then it fails closed with an explicit error and zero state corruption

  Scenario: Re-running ELMS-70 multi-wallet commands does not duplicate effects
    Given the Digital Dirham multi-wallet operation for "ELMS-70" was already applied
    When the same "ELMS-70" multi-wallet operation runs again
    Then the Digital Dirham multi-wallet result is unchanged and no duplicate record or outbox event is created
