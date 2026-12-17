# CLAUDE.md

This is the single instruction file for AI coding agents (Claude Code and GitHub Copilot) in this repository. `.github/copilot-instructions.md` is an exact copy, kept for Copilot clients that do not read `CLAUDE.md`. Edit only the root `CLAUDE.md` (never the copy), then run `cp CLAUDE.md .github/copilot-instructions.md`. A CI check fails the pull request if the two differ.

`izgw-hub` is the IZ Gateway Hub. It routes SOAP/HL7 V2 immunization messages between senders (national provider organizations, IIS) and state/territorial Immunization Information Systems, and it accepts CDC Automated Data Submission (ADS) report uploads. It is a Java 21 Spring Boot application on embedded Tomcat, with mutual TLS on every connection, Bouncy Castle FIPS for all crypto, and DynamoDB as its datastore. It runs as a Docker container on AWS ECS.

- **Build:** Maven 3.9+ (enforced by the parent). Parent POM `gov.cdc.izgw:izgw-bom` supplies most versions (currently Spring Boot 4.2, Spring Framework 7.1, Spring Security 7.2, Tomcat 11, AWS SDK v2, HAPI V2 2.6, BC-FIPS 2.1, Lombok, JUnit 5, Mockito). Shared code comes from `gov.cdc.izgw:izgw-core`. Both are SNAPSHOTs on GitHub Packages during development.
- **Main class:** `gov.cdc.izgateway.Application`. Configuration: `src/main/resources/application.yml` (`${ENV_VAR:default}` pattern). `CONFIGURATION.md` is the registry of environment variables.

## Rules

- **Public repo.** Never put secrets, credentials, keystore passwords, tokens, AWS account IDs or resource identifiers (EFS, ECS cluster/service, ECR repository, DynamoDB table, security group, Secrets Manager names), internal hostnames or URLs, people's names, or PHI in code, comments, commits, PR descriptions, or docs. Refer to environment variable names or say "the dev table" instead.
- **Definition of done:** state which build or tests you ran and the result. A full `mvn verify` needs AWS access (see Tests). Without it, run the affected test classes with `-Dtest=...` and say that the full-context tests were not run.
- **Dependencies:** ask before you add or change one. Prefer BOM-managed versions. A version the hub owns goes in a `<properties>` entry, not a literal `<version>`, so the Security Updates workflow can bump it (see the comment in `pom.xml`). `automation-exclusions.txt` lists what the bot never bumps (`gov.cdc.izgw:*`, the BC-FIPS jars, logstash-logback-encoder).
- **BC-FIPS:** all TLS and keystore work uses the `BCFIPS` provider and `bcfks` keystores. Don't use JKS/PKCS12 or default-provider `javax.crypto` where FIPS applies. BC-FIPS versions are manual: a new version must be checked for FIPS 140 certification, and the jars in `docker/data/lib/bcfips/` must match `pom.xml`.
- **`dependency-suppression.xml`:** false positives go here, never in `pom.xml`. Each entry needs a note (CVE, why it doesn't apply, ticket).
- **PHI and logging:** use `@Slf4j` and `Markers2.append(...)` (izgw-core) for structured JSON logs. `src/main` has no `System.out`; keep it that way. `PHIZ_MODE=prod` (the default) masks HL7 content in logs; don't add a log path around that masking. Test data must be synthetic.
- **No MySQL/JPA:** that backend is gone. Don't add MySQL or JPA code paths.
- **SOAP contracts:** the CDC 2011/2014 WSDLs are fixed. Don't make breaking changes to SOAP or REST APIs that partners call.
- **OpenSpec:** use the `/opsx:*` commands and `openspec-*` skills only when asked. Before you change behavior that a capability in `openspec/specs/` covers, read that spec and keep the code consistent with it.
- **Code style:** Lombok, constructor injection, `I`-prefixed interfaces. New packages get a `package-info.java`.
- **Git:** work on a branch off `develop` named after the Jira ticket (e.g. `IGDD-1234`). Commit only when asked. Message style follows the history: `IGDD-NNNN: summary` or a conventional commit such as `fix(ads): summary (IGDD-NNNN)`. Never push to `develop`, tag, or start a release.

## Commands

```bash
mvn -B -U clean verify -DskipDependencyCheck=true    # the CI build: compile, all tests, JaCoCo, jar. -U refreshes the bom/core SNAPSHOTs
mvn install -DskipDependencyCheck=true               # what buildiz.cmd runs
mvn test -Dtest=UseTypeTests                         # single test class
mvn test -Dtest='UseTypeTests#overlappingUseTypes_intersect'  # single test method
mvn -B site -DskipTests -DskipDependencyCheck=true   # reports into target/site. Run AFTER a verify, as a separate run without clean
mvn -DskipTests verify                               # also runs the OWASP dependency-check (fails at CVSS >= 7)
docker build --build-arg JAR_FILENAME=<jar in target/> --build-arg IZGW_VERSION=<tag> -t iz-gateway:<tag> .
```

- If Maven can't resolve `izgw-bom` or `izgw-core`, GitHub Packages credentials are missing from `~/.m2/settings.xml` (server ids `github-bom`, `github-core`, `github-hub`). Stop and tell the user.
- OWASP `dependency-check-maven` is bound to `verify`, so plain `verify`/`install` run it unless `-DskipDependencyCheck=true`. It has no NVD API key configured and is very slow. CI skips it and scans the jar with the Dependency-Check GitHub Action instead.
- Maven does not build the Docker image. The jar is `target/izgw-hub-<version>-<buildno>.jar` (`finalName` is `${image.tag}`; CI passes `-Dimage.tag=<image tag>`).
- `.mvn/jvm.config` loads `.mvn/lombok-bootstrap.jar` as a Maven JVM agent. `mvnw` is in the repo but `.mvn/wrapper/` is not; use an installed Maven.
- `AiCheckstyle.xml` is an Eclipse-CS config (Javadoc on public members, line length 128). Maven and CI don't run it.
- OpenSpec capabilities include access-control, api-key-credential, api-key-principal-provider, grace-period-revocation, cross-instance-messaging, circuit-breaker-reset, release-automation and ADS metadata. Spec format rules are in `openspec/config.yaml`.
- **Running locally** needs the same environment as the full-context tests below (`COMMON_PASS`, AWS credentials, `AMAZON_DYNAMODB_TABLE`, `JWT_ISSUER`). The JVM flags the container uses are in `docker/fatjar-run.sh`. Port 443 is HTTPS with `client-auth: need`; `server.local-port` (9081) is an extra plain-HTTP connector for local administration, e.g. `http://localhost:9081/rest/healthy`. The `local-jwt` profile (`application-local-jwt.yml`) sets `client-auth: want` and a local JWT test secret for API-key testing.
- `docker/docker-compose.yaml`, `docker/.env.example` (MySQL) and `testing/testiz.sh` (points at `collections/` and `env/`, which don't exist) predate DynamoDB. Don't treat them as a working local setup.

## Architecture

### Request flow

```
Sender (client cert, or API-key JWT bearer) → AWS ALB (mTLS) → Tomcat :443
  → izgw-core valves/filters (LoggingValve, AccessControlValve, IpAddressFilter)
  → HubWSDLController (/IISHubService) or CDCWSDLController (/izgw/{destinationId})
      both extend BaseGatewayController → SoapControllerBase (izgw-core)
  → AccessControlService.checkAccessToDestination → DestinationService (DynamoDB, cached)
  → MessageSender (izgw-core, outbound mTLS SOAP) → IIS, or the hub's own mock IIS
```

SOAP faults and their retry strategies (`NORMAL`, `CHECK_IIS_STATUS`, `CORRECT_MESSAGE`, `CONTACT_SUPPORT`) are configured under `soap.faults` in `application.yml`. `hub.ExceptionHandling` is the `@ControllerAdvice`.

### Packages (`gov.cdc.izgateway.*`)

| Package | Contents |
|---------|----------|
| (root) | `Application` (startup checks, extra HTTP connector), `AppController` (`/rest/health`, `/rest/healthy`, `/rest/build`), `LogController` (`/rest/logs`) |
| `hub` | SOAP controllers, `ExceptionHandling`, `SourceAttackExceptionController` (`/rest/sourceAttackExceptions`) |
| `hub.service` | `DestinationService`, `CertificateStatusService`, `JurisdictionService`, `MessageHeaderService`, `StatusCheckerService`, `HubPrincipalService` |
| `hub.service.accesscontrol` | `AccessControlService`, `OldModelHelper` / `NewModelHelper`, `AccessControlMigrator` |
| `hub.security` | API-key (JWT) auth: `ApiKeyPrincipalProvider`, `AuthenticationEnforcementFilter`, `JwtConfig`, `UseType`, `GracePeriodRevocationScheduler`, `ServerSslBundleReloadScheduler` |
| `hub.repository` | The hub's `I*Repository` interfaces and `RepositoryFactory` |
| `dynamodb` | `DynamoDbRepositoryFactory`, `model/` (table items), `repository/` (implementations) |
| `db` | `DbController` (`/rest/headers`, `/rest/config`, `/rest/refresh`, `/rest/hosts`, `/rest/maint`), `RefreshQueueService` |
| `ads` | `ADSController` (`POST /rest/ads/{destinationId}`), metadata building/validation, senders to DEX (TUS upload) or Azure Blob. `ads.mockdex` is a mock DEX API (`/rest/upload`) |
| `elastic` | Reads status history and the live host list from Elasticsearch. Log shipping is done by Filebeat/Metricbeat in the image, not here |
| `status` | `StatusController` (`/rest/status`, `/rest/statushistory`, `/rest/reset`), `StatusCheckScheduler` (destination checks, circuit breakers) |
| `soap.mock`, `soap.mock.perf` | Mock IIS served by the hub itself (`/dev/IISService`, `/dev/client_Service`) and performance simulators |

`gov.cdc.perf.histogram` holds latency histograms. **From `izgw-core`:** `MessageSender`, `SoapControllerBase`, the Tomcat valves and `IpAddressFilter`, principal providers, `Markers2`, `MemoryAppender`, `DynamoDbConfig`, `ServerSslBundleReloader`, and the `I*Service` interfaces the hub implements. A change to a shared type needs a coordinated izgw-core (and possibly izgw-bom) release.

### Authentication and access control

- mTLS is the default (`server.ssl.client-auth: need`). `HubPrincipalService` tries an API-key JWT first, then the client certificate. A Bearer header that fails validation is a hard failure; it does not fall back to the certificate.
- `ApiKeyPrincipalProvider` validates the JWT with a signing secret from AWS Secrets Manager (`jwt.*` in `application.yml`; secret name from `JWT_SECRET_NAME`). `JwtConfig` throws if `jwt.issuer` (`JWT_ISSUER`) is blank, and if `jwt.test-secret` is set outside a `local*` profile. When `client-auth` is `want`, `AuthenticationEnforcementFilter` returns 401 to anonymous callers.
- **Use types:** an API-key credential's `useTypes` must intersect the destination jurisdiction's `allowedUseTypes`, enforced in `AccessControlService.checkAccessToDestination`. This check has no warn mode, and an empty `allowedUseTypes` denies every API-key sender. `hub.access-control.action: warn` covers only the source/destination (AccessGroup/AllowedUser) check. mTLS callers are not affected.
- **Access-control model:** at startup `AccessControlService` uses `NewModelHelper` if `AccessControlMigrator.checkForMigration()` reports migrated data, otherwise `OldModelHelper`. The migration input is `hub.migration-data`.
- **Source attacks:** SecurityFault code 61. `HUB_SOURCE_ATTACK_LOCKOUT_ENABLED` controls only whether a detected attack adds the sender to the deny list.
- Keep `server.forward-headers-strategy: none`. izgw-core's `IpAddressFilter` allowlists internal CIDRs, so resolving the real client IP from `X-Forwarded-For` denies every request.

### Data layer

- DynamoDB only. `DynamoDbRepositoryFactory` (`@Primary`) is the only `RepositoryFactory` implementation. All entities share one table, named by `AMAZON_DYNAMODB_TABLE` (`amazon.dynamodb.table`). `AMAZON_DYNAMODB_ENDPOINT` (`amazon.dynamodb.endpoint`) can point at a DynamoDB Local instance.
- `DynamoDbConfig` (izgw-core) fails startup if the table doesn't exist. `Application` then fails startup if there are no destinations, unless `Application.setAbortOnNoIIS(false)` was called. Startup failures call `System.exit(1)`.
- `SPRING_DATABASE` / `spring.database` is read into `Application.databaseType` and not used. CI still sets `SPRING_DATABASE=jpa`; it has no effect.
- `RefreshQueueService` sends cache-refresh messages to the other hub instances over SQS and waits for their replies.

### Configuration and keystores

| Variable | Purpose |
|----------|---------|
| `COMMON_PASS` | Password for all keystores (server and client) |
| `AMAZON_DYNAMODB_TABLE` | DynamoDB table name |
| `JWT_ISSUER`, `JWT_SECRET_NAME` | API-key JWT issuer (required) and Secrets Manager secret name |
| `PHIZ_MODE` | `prod` (default) masks PHI in logs; `dev` shows HL7 content |
| `SSL_SHARE` | Path prefix for the keystore directory (`security.ssl-path` = `${SSL_SHARE}conf/ssl`) and `hub.migration-data` |
| `ELASTIC_API_KEY` | Elastic access; also turns on Filebeat/Metricbeat in the container |
| `PHIZ_SERVER_HOSTNAME` | Public hostname the hub reports |

`conf/ssl/` holds self-signed keystores for unit tests and local CI only (see `conf/ssl/Certificates.md`). Deployed keystores come from an EFS volume mounted into the container. Server TLS reload polls the keystore file mtime (`ServerSslBundleReloadScheduler`); Spring's `reload-on-update` stays off because inotify doesn't see EFS changes.

### Docker image

Base `ghcr.io/izgateway/alpine-node-openssl-fips:latest` plus `openjdk21-jre`. Entrypoint is `tini` → `docker/fatjar-run.sh`, which puts the BC-FIPS jars from `docker/data/lib/bcfips/` on the classpath with `-Dorg.bouncycastle.fips.approved_only=true`. Exposes 443 (HTTPS), 9081 (local admin HTTP), and 8000 (JDWP remote debug, enabled when `DEBUG` is set). Filebeat and Metricbeat start only when `ELASTIC_API_KEY` is set; if either stops, the script stops the hub.

## CI and release

- **`maven.yml` (development CI):** on push and PR to `develop` (skips `docs/**`-only changes), weekdays 06:00 UTC, and manual dispatch. `build` runs `mvn verify` and `mvn site` (dependency check skipped), the Dependency-Check GitHub Action on the jar (fails at CVSS >= 7), publishes the site to GitHub Pages `/develop/`, builds the image with `docker buildx`, pushes it to the dev ECR and GHCR, and deploys it to the dev ECS service. PR builds deploy to shared dev too. `verify` runs `.github/actions/verify-hub` (deployment stable, ECS running the exact image digest, logging connected, Newman suite) and then tags that digest `good`. Development CI publishes no release. A run started by Dependabot (`github.actor == 'dependabot[bot]'`) gets no Actions secrets and a read-only token, so it skips the AWS login, the three app-starting test classes (`ApplicationTests`, `SwaggerUiVersionIntegrationTests`, `TlsCertHotReloadTests`, which need `COMMON_PASS` for the keystores and the DynamoDB table in AWS), the site publish, registry logins, image push, dev deploy, `verify` and auto-merge. The build, the other unit tests, the site and Dependency-Check still run (IGDD-2320).
- All workflows that touch dev share the `dev` concurrency group, so only one run changes dev at a time.
- **Releases:** only through the manually dispatched **Release - Standard** (`release.yml`, from `develop`) and **Release - Hotfix** (`hotfix.yml`, from `hotfix/X.Y.Z`). Both call `_release_common.yml`, which runs the same gates as dev CI, delivers the verified image to APHL, merges to `main`, tags `vX.Y.Z`, back-merges to the base branch (a standard release also sets the next SNAPSHOT version), and publishes Pages and a GitHub Release. Runbook: `docs/release-automation.md`. A `dry-run` skips APHL but still deploys to shared dev and writes real `vX.Y.Z` tags and images. `main.yml` is retired; `Release*` branches are frozen and reference-only.
- **Release order:** `izgw-bom`, then `izgw-core`, then the hub. The hub release gate fails if the parent or `izgw-core` resolves to a SNAPSHOT; set the released versions in `pom.xml` first.
- **Versions:** `X.Y.Z-IZGW-SNAPSHOT` in development, `X.Y.Z-IZGW-RELEASE` set by the release workflow. Image tags: `X.Y.Z-SNAPSHOT-<run>` (dev CI), `X.Y.Z-RELEASE-<run>` (release).
- **`security-updates.yml`:** Mon–Fri 08:00 UTC, calls the shared `IZGateway/izg-dependency-scripts` workflow. It applies patch and minor bumps (never major; filters in `versions-rules.xml`, exclusions in `automation-exclusions.txt`) and opens a bot PR. The `auto-merge-security-update` job in `maven.yml` merges a nightly bot PR after `build` and `verify` pass. A failed scheduled run files a Jira bug through `report-ci-failure`.
- Composite actions in `.github/actions/`: `ecs-deploy`, `ecs-wait-healthy`, `verify-hub`. Dependabot updates GitHub Actions only, major versions only.

## Tests

- Surefire includes only `**/*Tests.java`. A class named `FooTest` or `TestFoo` silently does not run (`mock/perf/Test*` classes are examples).
- **Full-context tests** (`ApplicationTests`, `TlsCertHotReloadTests`, `SwaggerUiVersionIntegrationTests`) use `@SpringBootTest(useMainMethod = ALWAYS)` against real DynamoDB. CI runs them with AWS credentials, `COMMON_PASS`, `AMAZON_DYNAMODB_TABLE`, `JWT_ISSUER` and `ELASTIC_API_KEY`. Their static blocks call `Application.setAbortOnNoIIS(false)` and `Application.skipMigrations(true)`. Without a reachable table, startup calls `System.exit(1)`, which kills the whole test JVM. That is why locally you should run focused classes with `-Dtest`.
- For controller tests that must run without AWS, use `MockMvcBuilders.standaloneSetup` as `HubWSDLControllerSourceAttackTests` and `AppControllerHealthTests` do, not a new `@SpringBootTest`.
- All test classes run in one JVM (`reuseForks`) and share the in-memory log (`MemoryAppender`). `runOrder=alphabetical` keeps results stable, so a test that leaves state behind can break a class that runs after it.
- The Surefire `argLine` starts with `@{argLine}` (keeps the JaCoCo agent) and loads Mockito as a `-javaagent`. Keep both if you edit it.
- `AccessControlTests` is `@Disabled`; it was a one-time check of the access-control migration.
- `TlsTestKeystoreFactory` generates the certificates `TlsCertHotReloadTests` uses.
- **Newman integration tests** run only in CI, from `verify-hub`, against the deployed dev hub: `testing/scripts/IZGW_2.0_Integration_Test.postman_collection.json`, folders `Smoke Test` (warm-up) and `Working`, run from `testing/testdata`. They need the `TESTING_CERT` / `TESTING_KEY` / `TESTING_PASS` and `BEARER_TOKEN_*` secrets. `NODE_OPTIONS=--require .github/scripts/enable-keepalive.js` and `sysctl` keepalive settings stop long requests from timing out at the ALB's idle timeout on GitHub-hosted runners.
