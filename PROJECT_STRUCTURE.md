# Project Structure

```
enhanced-loan-management/
├── src/
│   ├── main/
│   │   ├── java/com/bank/
│   │   │   ├── application/          # Application services
│   │   │   ├── domain/              # Domain models and business logic
│   │   │   ├── infrastructure/      # Infrastructure layer
│   │   │   │   ├── resilience/      # Circuit breakers and exception handling
│   │   │   │   ├── persistence/     # Database repositories
│   │   │   │   └── security/        # Security configurations
│   │   │   └── api/                 # REST controllers
│   │   └── resources/
│   │       ├── application.yml       # Application configuration
│   │       └── db/migration/         # Flyway migration scripts
│   └── test/                        # Test files
├── docs/                            # Documentation
│   ├── architecture/                # Architecture diagrams
│   ├── api/                        # API documentation
│   └── deployment/                 # Deployment guides
├── k8s/                            # Kubernetes manifests
│   ├── base/                       # Base configurations
│   ├── overlays/                   # Environment-specific configs
│   └── helm-charts/                # Helm charts
├── scripts/                        # Utility scripts
│   ├── build/                      # Build scripts
│   ├── deployment/                 # Deployment scripts
│   └── testing/                    # Testing scripts
├── security/                       # Security configurations
│   └── database/                   # Database security scripts
├── testing/                        # Testing frameworks
│   ├── development/                # Dev environment tests
│   ├── sit/                        # System integration tests
│   ├── uat/                        # User acceptance tests
│   ├── preprod/                    # Pre-production tests
│   └── production/                 # Production deployment tests
├── monitoring/                     # Monitoring configurations
│   ├── prometheus/                 # Prometheus configs
│   ├── grafana/                    # Grafana dashboards
│   └── alerts/                     # Alert rules
├── docker-compose.yml              # Local development setup
├── Dockerfile                      # Application container
└── build.gradle                    # Build configuration
```
