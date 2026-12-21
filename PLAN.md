# WindowOrAisle API — Milestone 1

## Objective
Initialize a Spring Boot REST API, implement user profile creation and enable interactive API testing through Swagger UI.

## Execution instructions
- Read applicable AGENTS.md files before making changes.
- Inspect the repository and preserve existing user changes.
- Execute the steps in order. Mark a checkbox complete only after verification.
- Keep the architecture simple. Do not implement authentication, flight matching, chat or microservices in this milestone.
- Do not commit or push without approval.

## Step 1 — Initialize Spring Boot

- [ ] Initialize a Maven project in the existing repository root (avoid a nested project directory).
- [ ] Use Java 21 and a stable Spring Boot release compatible with all dependencies.
- [ ] Group: `com.windoworaisle`; artifact: `window-or-aisle-api`; package: `com.windoworaisle.api`; packaging: JAR.
- [ ] Include Spring Web, Spring Data JPA, Bean Validation, PostgreSQL driver, Spring Boot Test and Maven Wrapper.
- [ ] Configure PostgreSQL using environment variables `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`. Do not commit secrets.
- [ ] Use Flyway with the PostgreSQL support module if required by the selected version; create versioned schema migrations and configure Hibernate to validate the schema.
- [ ] Provide a local PostgreSQL Docker Compose configuration and `.env.example` with placeholder values. Document startup instructions and ignore local secret files.
- [ ] Verify application startup and Maven build.

Suggested package structure:

```text
src/main/java/com/windoworaisle/api/
  WindowOrAisleApplication.java
  controller/
  service/
  repository/
  entity/
  dto/
  exception/
  config/
src/main/resources/
  application.yml
  db/migration/
src/test/java/com/windoworaisle/api/
```

## Step 2 — Implement user profile API

### Data model

| Field | Type | Validation |
|---|---|---|
| id | UUID | Server-generated primary key |
| name | String | Required, nonblank, max 100 characters |
| age | Integer | Required, 18–120 (proposed adult-only MVP rule) |
| gender | String | Optional, max 50 characters |
| profession | String | Optional, max 100 characters |
| interests | List<String> | Optional, default empty; max 20 entries, each nonblank and max 50 characters |
| createdAt | Instant | Server-generated UTC timestamp |

- [ ] Create a `UserProfile` JPA entity and migration. Store interests using an element collection in a separate table with a foreign key.
- [ ] Create `UserProfileRepository` using Spring Data JPA.
- [ ] Create request and response DTOs; do not expose the JPA entity directly.
- [ ] Create `UserProfileService` with constructor injection and a transactional create operation.
- [ ] Create `UserProfileController` with Bean Validation.
- [ ] Implement consistent validation errors using `@RestControllerAdvice` and Spring `ProblemDetail` (include field-level errors).
- [ ] Do not impose uniqueness on names or profiles; identity and authentication are deferred.

### API contract

`POST /api/v1/profiles`

Request (`application/json`):

```json
{
  "name": "Alex Sharma",
  "age": 25,
  "gender": "Male",
  "profession": "Software Engineer",
  "interests": ["Travel", "Technology", "Music"]
}
```

Success: `201 Created`

```json
{
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "name": "Alex Sharma",
  "age": 25,
  "gender": "Male",
  "profession": "Software Engineer",
  "interests": ["Travel", "Technology", "Music"],
  "createdAt": "2026-12-22T00:00:00Z"
}
```

Invalid request: `400 Bad Request`, with field-level validation details. Unexpected failures: `500 Internal Server Error`, without internal stack traces or sensitive details.

### Verification
- [ ] Test valid profile creation and persistence, including interests.
- [ ] Test missing name, missing age, out-of-range age and invalid interests.
- [ ] Test omitted optional fields.
- [ ] Add controller tests and a PostgreSQL integration test (Testcontainers or documented local test database).
- [ ] Run the full Maven test suite and report actual results.

## Step 3 — Swagger / OpenAPI

- [ ] Add `org.springdoc:springdoc-openapi-starter-webmvc-ui` using a version compatible with the selected Spring Boot release.
- [ ] Configure API title `WindowOrAisle API`, version `v1` and a short description.
- [ ] Document the profile endpoint, request fields, example payload and response codes.
- [ ] Verify Swagger UI at `http://localhost:8080/swagger-ui/index.html` and OpenAPI JSON at `http://localhost:8080/v3/api-docs`.
- [ ] Execute the profile creation endpoint through Swagger UI and verify the response and database persistence.

## Definition of done
- [ ] Application builds and starts with documented commands.
- [ ] PostgreSQL schema is initialized through migrations.
- [ ] Profile creation returns HTTP 201 and persists the supplied data.
- [ ] Invalid requests return HTTP 400 with useful validation errors.
- [ ] Swagger UI and OpenAPI JSON are accessible locally.
- [ ] Tests pass, or any blockers and unexecuted checks are explicitly reported.
- [ ] README includes prerequisites, environment variables, startup, test and Swagger instructions.

## Scope and security notes
This milestone is a local development prototype, not a production-ready public API. Do not deploy it publicly without authentication, authorization, privacy controls and abuse prevention. Profile retrieval, editing, deletion, user accounts and flight features are deferred. Age limits and optional field choices are proposed product defaults and should be confirmed before production use.

## Final execution report
Summarize files changed, dependency versions, commands executed, test results, Swagger URL, assumptions and remaining blockers. Update this plan's checkboxes to reflect verified progress.
