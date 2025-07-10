```mermaid
graph TD
    subgraph Users
        A[Customer]
        B[Loan Officer]
        C[Admin]
    end

    subgraph "External Systems"
        D[Core Banking]
        E[Credit Bureau]
        F[Payment Gateway]
    end

    G[Enhanced Loan Management System]

    A --> G
    B --> G
    C --> G
    G --> D
    G --> E
    G --> F
```