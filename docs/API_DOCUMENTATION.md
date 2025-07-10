# API Documentation

## 1. Introduction

This document provides an overview of the Enhanced Loan Management System API. The API is designed to be RESTful and follows the OpenAPI 3.0 specification.

## 2. Authentication

The API uses the OAuth 2.1 protocol for authentication and authorization. All requests must be accompanied by a valid access token, which is obtained from the authorization server.

## 3. Resources

The API is organized around the following core resources:

*   **Customers:** Represents the customers of the financial institution.
*   **Loans:** Represents the loan accounts.
*   **Payments:** Represents the payment transactions.

## 4. Endpoints

For a detailed description of each endpoint, including request and response formats, please refer to the OpenAPI specification.

## 5. Error Handling

The API uses standard HTTP status codes to indicate the success or failure of a request. In the event of an error, the response body will contain a JSON object with a detailed error message.