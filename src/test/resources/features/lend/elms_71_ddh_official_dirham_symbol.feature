@lend @mvp @mvp4 @mvp-v0.4 @UC-LN-01 @p0 @regression
Feature: Official Dirham symbol support in wallets, statements and APIs
  As the owner operating the LEND and Digital Dirham delivery stream
  I want wallets and statements to render the official CBUAE Dirham symbol where supported with AED fallback while API payloads stay ISO 4217 AED
  So that physical and digital Dirham amounts follow CBUAE standards without breaking ISO 4217 API interoperability
  Traceability: @ELMS-71 | UC-ELMS-BACKLOG | ELMS-FS-BACKLOG | ELMS-F-71 | docs/architecture/README.md

  Scenario: Official Dirham symbol renders in wallets and statements with AED fallback while APIs keep ISO 4217 AED
    Given the LEND service domain follows choreography reference "docs/architecture/README.md"
    When a valid domain request for "ELMS-71" is processed
    Then the operation completes atomically and records an auditable outcome

  Scenario: Non-ISO currency symbol payloads and unbalanced statements fail closed without partial state
    Given a malformed or out-of-policy request for "ELMS-71"
    When the LEND domain validates the request
    Then it fails closed with an explicit error and zero state corruption

  Scenario: Re-running ELMS-71 statement issuance does not duplicate effects
    Given the Digital Dirham statement operation for "ELMS-71" was already applied
    When the same "ELMS-71" statement operation runs again
    Then the Digital Dirham statement result is unchanged and no duplicate record or outbox event is created
