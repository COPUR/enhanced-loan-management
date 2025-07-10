```mermaid
graph TD
    subgraph "External Systems"
        A[User]
        B[External APIs]
    end

    subgraph "API Gateway"
        C[API Gateway]
    end

    subgraph "Application Layer"
        D[Banking Application]
    end

    subgraph "Data Layer"
        E[Database]
        F[Cache]
        G[Event Stream]
    end

    subgraph "Monitoring"
        H[Monitoring System]
    end

    A --> C
    B --> C
    C --> D
    D --> E
    D --> F
    D --> G
    D --> H
    E --> H
    F --> H
    G --> H
```