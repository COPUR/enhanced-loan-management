```mermaid
graph TD
    subgraph "External Clients"
        A[Mobile/Web App]
        B[Third Party]
    end

    subgraph "API Gateway & Security"
        C[API Gateway]
        D[OAuth2.1 Server]
    end

    subgraph "Core Banking Services"
        E[Loan Service]
        F[Customer Service]
        G[Payment Service]
    end

    subgraph "Data & Infrastructure"
        H[Database]
        I[Cache]
        J[Kafka]
    end

    subgraph "Monitoring"
        K[Prometheus/Grafana]
    end

    A --> C
    B --> C
    C --> D
    D --> C
    C --> E
    C --> F
    C --> G
    E --> H
    E --> I
    E --> J
    F --> H
    F --> I
    F --> J
    G --> H
    G --> I
    G --> J
    E --> K
    F --> K
    G --> K
    H --> K
    I --> K
    J --> K
```