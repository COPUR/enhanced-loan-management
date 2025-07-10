```mermaid
graph TD
    subgraph "External"
        A[User]
    end

    subgraph "AWS Cloud"
        B[API Gateway]
        C[Application]
        D[Database]
    end

    A --> B
    B --> C
    C --> D
```