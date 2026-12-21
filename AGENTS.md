# WindowOrAisle API — Agent Instructions

## Project scope
- This repository contains the Spring Boot backend for WindowOrAisle, a platform for connecting passengers on the same flight.
- Read `PLAN.md` before implementing a milestone. Treat it as the source of truth for feature scope and acceptance criteria.
- Do not implement authentication, flight matching, chat or other features unless explicitly requested.

## Technology stack
- Java 21, Spring Boot, Maven and PostgreSQL.
- Spring Web, Spring Data JPA, Jakarta Bean Validation, Flyway and Springdoc OpenAPI.
- Use mutually compatible dependency versions and the Maven wrapper (`mvnw`, `mvnw.cmd`).
- Do not introduce additional frameworks or dependencies without justification and approval.

## Architecture
- Use a modular monolith with base package `com.windoworaisle.api`.
- Organize related code by feature; keep controllers, services, repositories, entities and DTOs clearly separated within each feature.
- Controllers handle HTTP requests and responses; services own business logic and transaction boundaries; repositories handle persistence.
- Use constructor injection. Avoid field injection and unnecessary interfaces or abstractions.
- Use request and response DTOs; never expose JPA entities directly through REST APIs.
- Follow existing conventions once established. Prefer simple, maintainable code over premature optimization.

## REST API and validation
- Use `/api/v1` as the API prefix and resource-oriented URLs.
- Use appropriate HTTP methods and status codes (201 for successful creation).
- Validate request DTOs using Jakarta Bean Validation and `@Valid`.
- Centralize exception handling using `@RestControllerAdvice`; return consistent, meaningful error responses without stack traces or internal details.
- Keep OpenAPI documentation accurate and Swagger UI usable in local development. Document request bodies, responses and validation errors.

## Persistence and configuration
- Use Flyway for versioned schema migrations. Do not modify migrations already applied to shared environments.
- Use JPA schema validation rather than automatic schema mutation in deployed environments.
- Enforce important data invariants with database constraints as well as application validation.
- Use transactions for operations that must succeed or fail together.
- Externalize database credentials and environment-specific settings. Never commit secrets or real personal data.
- Avoid logging sensitive profile information or credentials.

## Testing and verification
- Use JUnit 5 and Mockito where appropriate; use Spring integration tests for API and persistence behavior.
- Cover successful requests, invalid input, boundary conditions and relevant failure scenarios.
- Use isolated test data and a test database; never run destructive tests against production.
- Run `./mvnw verify` (Linux/macOS) or `.\mvnw.cmd verify` (Windows) after relevant changes.
- Do not claim that a build or test passed unless it was actually executed successfully. Report environmental blockers and unverified behavior.

## Execution workflow
1. Read applicable instructions and inspect the existing repository.
2. Follow the current milestone in `PLAN.md`. Ask before making material changes to scope, architecture or API contracts.
3. Implement the smallest coherent change that satisfies the requirements.
4. Run relevant tests and verify acceptance criteria.
5. Update plan checkboxes only for verified completed work.
6. Summarize changes, test results, assumptions and remaining blockers.

## Git and safety
- Preserve existing user changes and avoid unrelated refactoring.
- Do not commit, push, deploy or perform destructive operations without explicit approval.
- Keep documentation and setup commands consistent with the implementation.
