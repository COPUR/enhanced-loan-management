# Developer Guide

## 1. Introduction

This guide provides instructions for setting up a local development environment, along with an overview of the development workflow, coding standards, and testing guidelines.

## 2. Getting Started

### Prerequisites

*   Java 21+
*   Gradle 8.11+
*   Docker & Docker Compose

### Local Environment Setup

1.  **Clone the repository:**
    ```bash
    git clone https://github.com/your-org/enterprise-loan-management-system.git
    cd enterprise-loan-management-system
    ```
2.  **Start infrastructure services:**
    ```bash
    docker-compose up -d
    ```
3.  **Build the application:**
    ```bash
    ./gradlew build
    ```
4.  **Run the application:**
    ```bash
    ./gradlew bootRun
    ```

## 3. Development Workflow

1.  **Create a feature branch:** Create a new branch from `main` for each new feature or bug fix.
2.  **Implement changes:** Write code that adheres to the coding standards and architectural principles.
3.  **Write tests:** Add unit and integration tests to cover the new functionality.
4.  **Run tests:** Ensure that all tests pass before submitting a pull request.
5.  **Submit a pull request:** Create a pull request to merge the changes into `main`.

## 4. Coding Standards

*   **Language:** Java 21
*   **Style:** Google Java Style Guide
*   **Principles:** SOLID, DRY, KISS

## 5. Testing

*   **Unit Tests:** Test individual components in isolation.
*   **Integration Tests:** Test the interaction between components.
*   **Architecture Tests:** Enforce architectural rules and constraints.

## 6. API Development

*   **Specification:** OpenAPI 3.0
*   **Style:** RESTful
*   **Authentication:** OAuth 2.1 with FAPI 2.0

## 7. Domain Development

*   **Pattern:** Domain-Driven Design (DDD)
*   **Architecture:** Hexagonal Architecture

## 8. Security

*   **Model:** Zero Trust
*   **Framework:** Spring Security
