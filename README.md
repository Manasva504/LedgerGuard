# LedgerGuard

[![CI](https://github.com/Manasva504/LedgerGuard/actions/workflows/ci.yml/badge.svg)](https://github.com/Manasva504/LedgerGuard/actions/workflows/ci.yml)

A payments backend that never loses or double-applies money, and scores every payment for fraud in real time with a model trained and measured in this project.

> **Status: M0, the skeleton.** The app starts, connects to PostgreSQL, runs its database migrations and reports its health. There is no ledger yet: it arrives in M1. See the [roadmap](#roadmap).

## Stack

| Part | Choice |
|---|---|
| Language | Java 25 (LTS) |
| Framework | Spring Boot 4.2.0: Spring MVC, Actuator, JDBC |
| Database | PostgreSQL 18.7, run in Docker |
| Migrations | Flyway 12.11 |
| Tests | JUnit 6 (Jupiter) and Testcontainers 2.0: the tests run against a real PostgreSQL |
| Build | Maven wrapper: Maven 3.10.2 is downloaded automatically |
| CI | GitHub Actions |

## Prerequisites

- JDK 25, for example [Eclipse Temurin 25](https://adoptium.net/), with `JAVA_HOME` pointing at it
- [Docker Desktop](https://www.docker.com/products/docker-desktop/) (on Windows, with WSL 2), running
- Git

You don't need to install Maven: `mvnw` downloads the right version the first time it runs.

## Run it locally

The commands are for Windows PowerShell. On macOS or Linux, use `./mvnw` instead of `.\mvnw` and `curl` instead of `curl.exe`.

```powershell
git clone https://github.com/Manasva504/LedgerGuard.git
cd LedgerGuard
docker compose up -d --wait   # start PostgreSQL on localhost:5432 and wait until it is ready
.\mvnw spring-boot:run        # start the app on http://localhost:8080
```

If port 8080 is already in use, choose another port for this terminal session first: `$env:SERVER_PORT = '8081'`.

In a second terminal, check the app's health:

```powershell
curl.exe http://localhost:8080/health
```

```json
{
  "components": {
    "db": { "details": { "database": "PostgreSQL", "validationQuery": "isValid()" }, "status": "UP" },
    "livenessState": { "status": "UP" },
    "ping": { "status": "UP" },
    "readinessState": { "status": "UP" }
  },
  "groups": ["liveness", "readiness"],
  "status": "UP"
}
```

`/health` returns HTTP 200 with `"status": "UP"` when the app can reach its database, and HTTP 503 with `"status": "DOWN"` when it cannot.

To stop, press `Ctrl+C` in the app's terminal, then run `docker compose down`. Add `-v` to also delete the database's data.

## Run the tests

```powershell
.\mvnw test
```

Docker must be running. The tests start their own throwaway PostgreSQL 18.7 container with Testcontainers, so they don't use or change the `docker compose` database. The first run downloads Maven, the dependencies and the PostgreSQL image, so it takes a few minutes; later runs take seconds.

CI runs the same tests on every push and every pull request.

## Project layout

```
src/main/java/com/ledgerguard/       application code
src/main/resources/
  application.properties             database connection and /health settings
  db/migration/                      Flyway migrations (V1 is intentionally empty)
src/test/java/com/ledgerguard/       tests, run against a Testcontainers PostgreSQL
docker-compose.yml                   local PostgreSQL for running the app
.github/workflows/ci.yml             CI: the tests on every push and pull request
```

## Roadmap

| Milestone | Scope |
|---|---|
| **M0 (current)** | Skeleton: Spring Boot, PostgreSQL, Flyway, `/health`, Testcontainers, CI |
| M1 | Ledger core: double-entry accounts and postings, safe concurrent transfers, reconciliation |
| M2 | Payments API: idempotency keys, crash and retry safety |
| M3 | Fraud model: Python service trained on PaySim, measured by precision, recall and PR-AUC |
| M4 | Real-time scoring: fallback rules when the risk service is down, review queue, live dashboard |
| M5 | Release v1.0.0: architecture docs, benchmarks, demo |
