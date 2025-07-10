```mermaid
graph TD
    subgraph "AWS Cloud"
        subgraph "EKS Cluster"
            A[Application Pod]
            B[Application Pod]
            C[Application Pod]
        end

        subgraph "RDS"
            D[PostgreSQL]
        end

        subgraph "ElastiCache"
            E[Redis]
        end

        subgraph "MSK"
            F[Kafka]
        end
    end

    G[Internet] --> A
    A --> D
    A --> E
    A --> F
```