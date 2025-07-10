```mermaid
graph TD
    A[Client Application] --> B[Authorization Server]
    B --> C[Resource Server]
    C --> B
    A --> C
```