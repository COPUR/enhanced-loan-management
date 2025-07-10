# Project Structure

## 1. Overview

This document outlines the directory structure and key components of the Enhanced Loan Management System. The project is organized to promote modularity, maintainability, and adherence to architectural principles.

## 2. Top-Level Directory Structure

*   `src/`: Contains the source code for the application.
*   `docs/`: Contains all project documentation, including architectural diagrams, API documentation, and guides.
*   `k8s/`: Contains Kubernetes manifests and Helm charts for deployment.
*   `scripts/`: Contains utility scripts for development and operations.
*   `security/`: Contains security-related configurations and scripts.
*   `monitoring/`: Contains configurations for monitoring and observability.
*   `docker-compose.yml`: Defines the local development environment services.
*   `Dockerfile`: Defines the Docker image for the application.
*   `build.gradle`: The main Gradle build script.

## 3. `src` Directory Structure

The `src` directory is organized according to the principles of Hexagonal Architecture:

*   `main/`: Contains the main application source code.
    *   `java/com/bank/`: Root package for the application.
        *   `application/`: Implements application-specific services and use cases.
        *   `domain/`: Contains the core business logic, entities, and value objects.
        *   `infrastructure/`: Provides implementations for external concerns (e.g., persistence, messaging).
        *   `api/`: Defines the public API interfaces (e.g., REST controllers).

## 4. `docs` Directory

The `docs` directory serves as the central repository for all project documentation. It includes:

*   Architectural diagrams.
*   API documentation.
*   Developer and deployment guides.

## 5. `k8s` Directory

The `k8s` directory contains all Kubernetes-related configurations, including:

*   Deployment manifests.
*   Service definitions.
*   Helm charts.

## 6. `scripts` Directory

The `scripts` directory contains various automation scripts for tasks such as:

*   Building and deploying the application.
*   Running tests.
*   Environment setup.

## 7. `security` Directory

The `security` directory holds configurations and scripts related to the system's security posture, including:

*   Security policies.
*   Secrets management.

## 8. `monitoring` Directory

The `monitoring` directory contains configurations for the monitoring and observability stack, such as:

*   Prometheus configurations.
*   Grafana dashboards.
