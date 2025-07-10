```mermaid
graph TD
    subgraph "External World"
        A[User Interface]
        B[External API]
        C[Database]
        D[Message Broker]
    end

    subgraph "Application Core"
        subgraph "Ports"
            P1[Input Port]
            P2[Output Port]
        end
        subgraph "Domain Logic"
            DL[Business Rules]
        end
    end

    A --> P1
    B --> P1
    P1 --> DL
    DL --> P2
    P2 --> C
    P2 --> D
```