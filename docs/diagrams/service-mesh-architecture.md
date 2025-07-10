```mermaid
graph TD
    subgraph "Client Applications"
        A[Mobile App]
        B[Web Portal]
    end

    subgraph "Service Mesh"
        C[Ingress Gateway]
        D[Envoy Proxy (Loan Service)]
        E[Envoy Proxy (Customer Service)]
        F[Envoy Proxy (Payment Service)]
    end

    subgraph "Microservices"
        G[Loan Service]
        H[Customer Service]
        I[Payment Service]
    end

    subgraph "Data & Infrastructure"
        J[Database]
        K[Cache]
        L[Kafka]
    end

    subgraph "Monitoring"
        M[Prometheus/Grafana]
    end

    A --> C
    B --> C
    C --> D
    C --> E
    C --> F
    D --> G
    E --> H
    F --> I
    G --> J
    G --> K
    G --> L
    H --> J
    H --> K
    H --> L
    I --> J
    I --> K
    I --> L
    G --> M
    H --> M
    I --> M
```