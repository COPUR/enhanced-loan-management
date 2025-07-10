# Contributing to the Enhanced Loan Management System

We welcome contributions to the Enhanced Loan Management System. To ensure a consistent and high-quality codebase, please adhere to the following guidelines.

## 1. Development Workflow

1.  **Fork the Repository:** Create a fork of the main repository.
2.  **Create a Feature Branch:** Create a new branch from `main` for your changes. Use a descriptive name (e.g., `feature/LOAN-123-add-customer-validation`, `bugfix/LOAN-456-fix-payment-issue`).
3.  **Implement Changes:** Develop your features or bug fixes, ensuring adherence to the established architectural principles and coding standards.
4.  **Write Tests:** All new functionality must be accompanied by comprehensive unit and integration tests. Ensure existing tests continue to pass.
5.  **Update Documentation:** If your changes affect existing APIs, introduce new features, or modify the system's behavior, update the relevant documentation in the `docs/` directory.
6.  **Ensure Code Quality:** Before submitting, ensure your code passes all linting, formatting, and static analysis checks.
7.  **Submit Pull Request (PR):** Create a pull request to the `main` branch of the upstream repository. Provide a clear and concise description of your changes, referencing any relevant issues.

## 2. Code Standards

*   **Language:** Java 21
*   **Style:** Adhere to the Google Java Style Guide. Automated checks will enforce this.
*   **Principles:** Apply SOLID principles, DRY (Don't Repeat Yourself), and KISS (Keep It Simple, Stupid).
*   **Comments:** Use comments sparingly, focusing on *why* a piece of code exists rather than *what* it does.
*   **Naming:** Use clear, descriptive names for variables, methods, and classes.

## 3. Testing Guidelines

*   **Unit Tests:** Focus on testing individual components in isolation. Mock external dependencies.
*   **Integration Tests:** Verify the interaction between multiple components or services.
*   **Test Coverage:** Aim for a minimum of 85% code coverage for new or modified code.
*   **Test-Driven Development (TDD):** TDD is encouraged for new feature development.

## 4. Pull Request Guidelines

*   **Descriptive Title:** Provide a concise and informative title for your PR.
*   **Detailed Description:** Explain the purpose of the PR, the changes made, and any impact on the system. Include steps to test the changes.
*   **Linked Issues:** Reference any related issues or tasks (e.g., `Fixes #123`, `Resolves LOAN-456`).
*   **Reviewers:** Request reviews from appropriate team members.
*   **Version Control:** Ensure your branch is rebased onto the latest `main` before submitting the PR to avoid merge conflicts.

## 5. License

By contributing to this project, you agree that your contributions will be licensed under the MIT License.