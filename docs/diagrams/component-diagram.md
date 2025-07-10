```mermaid
graph TD
    subgraph "Presentation Layer"
        A[Web Controllers]
        B[GraphQL Resolvers]
    end

    subgraph "Application Layer"
        C[Customer Service]
        D[Loan Service]
        E[Payment Service]
    end

    subgraph "Domain Layer"
        F[Customer Domain]
        G[Loan Domain]
        H[Payment Domain]
    end

    subgraph "Infrastructure Layer"
        I[JPA Adapter]
        J[Redis Adapter]
        K[Kafka Adapter]
    end

    A --> C
    A --> D
    A --> E
    B --> C
    B --> D
    B --> E
    C --> F
    D --> G
    E --> H
    C --> I
    D --> I
    E --> I
    C --> J
    D --> J
    E --> J
    C --> K
    D --> K
    E --> K
```