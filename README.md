# WindowOrAisle API

This Java 21 Spring Boot API creates passenger profiles. It is a local development prototype. The HTTP server and the PostgreSQL containers bind to the loopback interface.

## Local setup

Install a Java 21 JDK and Docker with the Compose plugin. Set `JAVA_HOME` to the JDK. Run commands from the repository root. On Linux/macOS, run `chmod +x mvnw` if the wrapper lacks execute permission. The Maven Wrapper downloads Maven and project dependencies on its first run.

1. Copy `.env.example` to `.env` with `Copy-Item .env.example .env` in PowerShell or `cp .env.example .env` on Linux/macOS.
2. Replace the example passwords in `.env` before starting the containers. Use simple unquoted values compatible with both Docker Compose and Java properties, such as randomly generated alphanumeric passwords. The credentials initialize a fresh PostgreSQL data directory on first startup.
3. Start PostgreSQL with `docker compose up -d --wait db`.
4. Start the API with `.\mvnw.cmd spring-boot:run` on Windows or `./mvnw spring-boot:run` on Linux/macOS. The base URL is `http://localhost:8080`. Use Ctrl+C to stop the API and `docker compose stop db` to stop PostgreSQL. The development database uses a named volume.

| Setting | Purpose |
| --- | --- |
| `DB_URL` | JDBC URL for the development database, normally `jdbc:postgresql://127.0.0.1:5432/window_or_aisle` |
| `DB_USERNAME`, `DB_PASSWORD` | Development database role and password |
| `TEST_DB_URL` | JDBC URL for a separate test database, normally `jdbc:postgresql://127.0.0.1:5433/window_or_aisle_test` |
| `TEST_DB_USERNAME`, `TEST_DB_PASSWORD` | Test database role and password |

The API reads environment variables or the local `.env` file. To use an existing PostgreSQL installation, create separate development and test databases, grant the corresponding roles schema creation privileges, and set the JDBC URLs and credentials for each. Flyway applies versioned migrations on startup, then Hibernate validates the entity mappings.

## Build and test

Start the isolated PostgreSQL test service from the same directory:

```sh
docker compose --profile test up -d --wait test-db
```

Run `.\mvnw.cmd verify` on Windows or `./mvnw verify` on Linux/macOS. The integration tests use the `TEST_DB_*` settings above. The test service stores its data in memory and discards it when stopped. Stop it with `docker compose --profile test stop test-db`. A successful build produces `target/window-or-aisle-api-0.0.1-SNAPSHOT.jar`.

## API and Swagger UI

Open `http://localhost:8080/swagger-ui/index.html` to create a profile interactively. The OpenAPI document is at `http://localhost:8080/v3/api-docs`.

The creation endpoint is `POST /api/v1/profiles` with JSON content. It returns HTTP 201 with a generated UUID and UTC creation time. For example:

```json
{
  "name": "Alex Sharma",
  "age": 25,
  "gender": "Male",
  "profession": "Software Engineer",
  "interests": ["Travel", "Technology", "Music"]
}
```

Invalid fields return HTTP 400 with an `errors` object keyed by field name. `gender`, `profession`, and `interests` are optional. This prototype has no profile retrieval endpoint.
