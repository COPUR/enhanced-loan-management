# Migration Guide

## From enterprise-loan-management-system to enhanced-loan-management

### Export Information
- **Export Date**:  9 Tem 2025 Çar +03 21:49:55
- **Source Project**: enterprise-loan-management-system
- **Target Project**: enhanced-loan-management
- **Export Tool Version**: 1.0.0

### Migration Steps

1. **Initialize New Repository**
   ```bash
   cd ~/Desktop/enhanced-loan-management
   git init
   git remote add origin https://github.com/your-org/enhanced-loan-management.git
   ```

2. **Configure Git**
   ```bash
   git config user.name "Your Name"
   git config user.email "your.email@example.com"
   ```

3. **Initial Commit**
   ```bash
   git add .
   git commit -m "Initial commit: Enhanced Loan Management System"
   git branch -M main
   git push -u origin main
   ```

### Post-Migration Tasks

- [ ] Update CI/CD pipelines
- [ ] Configure secrets and environment variables
- [ ] Update documentation links
- [ ] Set up branch protection rules
- [ ] Configure webhooks
- [ ] Update team access permissions

### Environment Variables

Update the following environment variables in your new repository:

```bash
# Database
DATABASE_URL=jdbc:postgresql://localhost:5432/enhanced_loan_db
DATABASE_USERNAME=your_username
DATABASE_PASSWORD=your_password

# Redis
REDIS_HOST=localhost
REDIS_PORT=6379

# Kafka
KAFKA_BOOTSTRAP_SERVERS=localhost:9092

# Security
JWT_SECRET=your_jwt_secret
ENCRYPTION_KEY=your_encryption_key
```
