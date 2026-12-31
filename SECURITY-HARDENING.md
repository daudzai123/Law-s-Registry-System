# LawMIS authentication hardening

## Phase 1

The Spring Security chain applies per-IP limits to login and recovery POSTs. Login reserves a slot before BCrypt for the submitted identifier and the resolved user ID. Username lookup still runs first, followed by email. Account-wide restrictions use the generic HTTP 401 response, while IP and submitted-identifier restrictions return HTTP 429 with Retry-After in seconds. Failed and throttled authentication events are sampled in application logs. Successful logins continue to use the activity log with the verified client IP.

| Configuration under lawmis.auth-abuse | Default |
| --- | --- |
| login-failures, login-window | 5 failures in 15m, applied to account and submitted identifier |
| backoff-after, initial-backoff, max-backoff | From the third failure, 2s doubling up to 1m |
| login-per-ip, ip-window | 20 requests in 1m |
| reset-requests-per-ip, reset-requests-per-account, reset-request-window | 20 per IP in 1m, 3 per caller and 3 per submitted email in 1h |
| otp-per-ip, otp-per-account, otp-window | 40 per IP in 1m, 5 per authenticated caller in 5m across resends |
| reset-completions-per-ip, reset-completions-per-account, reset-completion-window | 20 per IP in 1m, 5 per authenticated caller in 5m |
| max-keys, log-interval | 20,000 counter slots across partitions, 1m per log category |
| trusted-proxies | Empty, with client IP derived from the socket peer |

The five-failure ceiling lasts until a failure ages out of the rolling window. Reservations count against the ceiling while verification is in flight. An ordinary successful login clears its own failure history. Partitioned maps sweep expired counters on traffic. At capacity, new submitted login identifiers fall back to the IP and known-account limits. Other partitions use bounded keyed overflow buckets, which can group unrelated clients under sustained saturation. Counters clear on restart. Run one backend instance for deployment-wide limits. The live replica count is unverified. Multiple replicas require a shared atomic limiter before rollout.

The account-wide rejection has the same status, body, and header behavior as incorrect credentials. Rejected requests skip BCrypt, so response timing can differ. Recovery initiation returns the same response for known and unknown addresses. Legacy synchronous mail delivery can also produce timing differences. Recovery endpoints still require authentication. The OTP budget uses the caller's stable account ID because the legacy OTP request carries only the code. Phase 6 adds account and challenge binding.

## Nginx and Spring Boot

For Nginx connecting over IPv4 loopback, set these backend properties. For another topology, use the directly connected proxy's actual IP and restrict the backend listener to trusted ingress.

```properties
server.forward-headers-strategy=none
lawmis.auth-abuse.trusted-proxies=127.0.0.1
```

Merge the following into the existing HTTPS API location and adjust the upstream port to match the deployed Spring profile.

```nginx
location /api/ {
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For "";
    proxy_set_header Forwarded "";
    proxy_intercept_errors off;
    proxy_pass http://127.0.0.1:8081;
}
```

Nginx must overwrite X-Real-IP. If another proxy or CDN is in front, configure Nginx real-IP handling only for its trusted addresses. Keep the backend's socket peer visible to the filter. With an empty trust list, clients behind the proxy share the proxy's IP budget. Verify the configured peer and Retry-After in staging. Spring exposes Retry-After to the existing approved CORS origins.

### Law PDF upload limits

Law PDFs are limited to 100 MiB each by the storage service. A request can contain up to three language files plus form fields. The Next.js development rewrite allows 320 MiB per law upload request.

For the production Nginx locations forwarding `/api/laws` and its subpaths to Spring, set `client_max_body_size 320m;`. Preserve the existing authentication and proxy headers. If there is an outer proxy or CDN, confirm it permits the same request size for those paths. Verify a 100 MiB PDF and a three-file submission through the production ingress in staging.

### Backup restore uploads

Add this exact location in the existing HTTPS server block. It streams the archive directly to Spring and permits large packages. The timeouts are inactivity timers, so an upload can take longer as long as data continues to arrive.

```nginx
location = /api/backup/restore/upload {
    client_max_body_size 0;
    client_body_timeout 30m;
    proxy_request_buffering off;
    proxy_buffering off;
    proxy_http_version 1.1;
    proxy_send_timeout 30m;
    proxy_read_timeout 24h;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For "";
    proxy_set_header Forwarded "";
    proxy_intercept_errors off;
    proxy_pass http://127.0.0.1:8081;
}
```

For the other `/api/backup/` routes, use `proxy_read_timeout 24h;` and `proxy_buffering off;` so stored restores can finish and progress events arrive as they are sent. Copy the existing API proxy headers into that location. Apply equivalent settings on any outer proxy that handles these requests. Run `nginx -t` before reloading Nginx.

## Compatibility and Phase 2 prerequisites

Phase 1 uses in-memory counters. Existing account identifiers, BCrypt hashes, roles and business records are preserved. Shared offices may need an IP limit tuned against legitimate traffic.

## Phase 2

Access JWTs use HS512 and validate signature, algorithm, issuer, audience, expiration and purpose. The subject is the existing user ID. Each authenticated request checks the session and reads the user's current role and active status. Access JWTs expire in 15 minutes by default. Refresh sessions last a fixed seven days from login. Refresh credentials are random and only their keyed hashes are stored. Concurrent duplicate refreshes within five seconds receive HTTP 409 without credentials. Reuse after that window revokes the affected session. Logout revokes the current session. Password changes, resets, and account disablement revoke sessions for the user.

The browser uses HttpOnly, SameSite=Strict cookies. Production cookies are Secure. Access is scoped to /api, refresh to / so Next.js can identify a candidate session for protected pages, and reset to /api/users/reset-password. Only Spring grants access after checking the session. All API writes require the exact configured Origin and X-LawMIS-Request: 1. Browsers should reach the frontend and API through the same HTTPS origin. JavaScript receives account profile data from /api/auth/account and never receives the authentication or reset credentials.

The authenticated recovery endpoints retain Phase 1 limits. Reset credentials expire in ten minutes by default and are separate opaque credentials bound to the user and the issuing session. PostgreSQL consumes them once in the password update and session revocation transaction. Signed-out recovery remains disabled. Phase 6 replaces legacy OTP storage while retaining authenticated recovery and existing email delivery.

### Runtime configuration

For local development on Windows, put these settings in the backend root's ignored `.env.local` file:

```dotenv
SPRING_PROFILES_ACTIVE=local
LAWMIS_SESSION_BROWSERORIGIN=http://localhost:3000
LAWMIS_SESSION_SECURECOOKIES=false
LAWMIS_JWT_SECRET=<local-only Base64 key>
```

Generate the key once from 64 random bytes. If the file already contains the other settings, replace the placeholder with a generated key without printing it:

```powershell
$bytes = New-Object byte[] 64
$rng = [Security.Cryptography.RandomNumberGenerator]::Create()
try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
$settings = Get-Content -LiteralPath .env.local
$settings -replace '^LAWMIS_JWT_SECRET=<local-only Base64 key>$', ('LAWMIS_JWT_SECRET=' + [Convert]::ToBase64String($bytes)) |
    Set-Content -LiteralPath .env.local -Encoding ascii
```

Select **LawMIS (local)** in VS Code and press F5, or run `.\dev.ps1` from the backend root. Both use the same local key across restarts. Keep this file on the development machine. The production service should inject its own settings and signing key through the deployment environment or secret store. If the backend is managed by systemd, configure a server-only EnvironmentFile outside the checkout with restricted permissions, for example /etc/lawmis/backend.env. Keep local account setup variables out of the production environment.

- Launch the backend with SPRING_PROFILES_ACTIVE=server and SPRING_DATASOURCE_URL set to the existing production PostgreSQL JDBC URL. Preserve the existing database credentials, attachment settings, and backup paths. Remove any stale profile selection from deployed config/application.properties. Startup requires exactly one of local or server and rejects a missing server database URL before database initialization. Local development explicitly selects SPRING_PROFILES_ACTIVE=local. Production has no staff account initializer. Local development can opt into creating one new development administrator on a loopback PostgreSQL database using LAWMIS_LOCAL_SEED_ENABLED=true and LAWMIS_LOCAL_SEED_USERNAME, LAWMIS_LOCAL_SEED_EMAIL, and LAWMIS_LOCAL_SEED_PASSWORD in .env.local. The initializer leaves existing usernames, emails, and passwords alone. After the account is created, set LAWMIS_LOCAL_SEED_ENABLED=false and keep the credentials in a password manager or the ignored local file.

- Backend requires LAWMIS_JWT_SECRET. Use at least 64 cryptographically random bytes encoded as standard Base64. Inject it from the runtime secret store. No default signing key is provided.
- Set Spring properties lawmis.session.browser-origin to the exact public HTTPS origin without a trailing slash and lawmis.session.secure-cookies to true. Equivalent direct environment names are LAWMIS_SESSION_BROWSERORIGIN and LAWMIS_SESSION_SECURECOOKIES. For local HTTP only, use the exact loopback frontend origin, for example http://localhost:3000, and set secure-cookies=false in local runtime configuration.
- Optional Spring properties are lawmis.session.issuer, audience, access-lifetime, refresh-lifetime, refresh-overlap, and reset-lifetime under that prefix. Defaults are https://lawmis, lawmis-api, 15m, 7d, 5s, and 10m respectively. Keep the same values across backend instances. Phase 1 still requires a single backend instance for deployment-wide limiter counts.
- Set frontend LAWMIS_BACKEND_URL to the trusted backend origin without /api, for example http://127.0.0.1:8081. Next.js development can proxy /api with this setting. Production browser requests use relative /api paths. Set LAWMIS_PUBLIC_ORIGIN for public canonical URLs and retain NEXT_PUBLIC_API_BASE_URL at build time for the existing public documents page, using the public HTTPS /api URL.

### Manual migration and backup behavior

Apply src/main/resources/db/manual/V002__auth_sessions.sql to the target PostgreSQL database with ON_ERROR_STOP before enabling the Phase 2 backend. It is additive and can be applied again safely. It creates the dedicated lawmis_auth schema and session, refresh, and reset tables plus their indexes. The application database role needs schema USAGE plus SELECT, INSERT, UPDATE and DELETE on those tables. These JDBC tables are managed by the SQL migration. Set production SPRING_JPA_HIBERNATE_DDL_AUTO=validate after validating the existing business schema in staging. The migration does not change users, password hashes or business records.

LawMIS business dumps exclude the lawmis_auth schema. The managed restore flow checks the PostgreSQL archive catalog and rejects archives containing authentication entries before restoring. It revokes sessions before and after the database restore. This covers archives from before Phase 2 and prevents restored credential rows from regaining access. Apply the manual migration when bringing up a clean database from a business backup. For restores outside the app, keep traffic in maintenance mode, exclude lawmis_auth, and revoke existing session families before returning the app to traffic. Never restore credential tables from an infrastructure snapshot into a serving environment. If a full database snapshot must be restored, keep it offline, retire the signing key and revoke every restored session before opening ingress.

### Coordinated rollout, key rotation and rollback

1. Take the normal business backup and apply the additive migration. Verify privileges and the production schema configuration in staging. Prepare a fresh key in the secret store and the matching frontend and backend release.
2. Place public API ingress in maintenance mode. Retire the exposed legacy key. For subsequent rotations, revoke every session with an administrative update to lawmis_auth.session, setting revoked_at for all active rows. The new key invalidates old access signatures and changes the lookup hashes for refresh and reset credentials. Never configure the retired key as a fallback.
3. Serve Next.js and Spring under one HTTPS origin. Use the Phase 1 proxy directives above for /api/, preserving the browser Origin, Cookie, X-LawMIS-Request and upstream Set-Cookie and Retry-After. Route the more specific /api/staff-attachments/ prefix to Next.js, and route other /api/ requests to Spring. Route page requests to Next.js. Disable proxy caching for session and private API traffic and for the attachment-session handoff. Preserve Sec-Fetch-Site and Sec-Fetch-Mode. Pages include the localized attachment-session handoff. Direct staff attachment links with expired access use the existing browser POST refresh, followed by a single retry. Cross-site links and clients without fetch site metadata need a click on the handoff page before refresh. Keep the /api/staff-attachments/ location routed to Next.js. Restrict Spring to trusted ingress. Existing upload limits and restore stream settings still apply.
4. Release both artifacts while ingress is closed. In staging, verify the real proxy path with login, refresh across two tabs, logout, a protected upload, and staff attachments in a new tab after access expiry. Check the signed-out and revoked-session cases too. Validate Nginx configuration before opening ingress. Inform users that one sign-in is required and any in-progress reset must start again. Existing passwords and accounts still work.
5. Roll back only to a Phase 2-compatible artifact with cookie authentication, purpose checks, revocation, and no production staff provisioning, using the current key or a new key. Leave the additive schema in place. If such an artifact is unavailable, keep authenticated ingress closed and roll forward with a fix. Never reconnect the pre-Phase-2 backend to public ingress or restore the retired key. Repeat revocation and coordinated deployment if a fresh key is needed.

### Verification

The backend run passed 37 tests, including three PostgreSQL integration tests on a disposable loopback database. The database-backed application-context test was excluded to avoid using the configured database. The final Next.js production build passed. A disposable PostgreSQL archive confirmed the catalog guard identifies authentication entries. Live proxy and staging browser checks remain deployment checks.
Focused compatibility follow-up covered explicit startup configuration, absence of demo provisioning, existing username and email BCrypt login, and mocked attachment resume, streaming, and session denial. Validate the actual HTTPS browser and Nginx handoff in staging.

## Phase 3 authorization

| Operation | Public | Law manager | Administrator |
| --- | --- | --- | --- |
| Published laws and public document files | Yes | Yes | Yes |
| Staff laws and attachments, law creation and editing, publication, law and attachment deletion | No | Yes | Yes |
| Own account, profile image and existing password flows | No | Yes | Yes |
| User creation, staff directory, role and status changes, account deletion and activity logs | No | No | Yes |
| Backup listing, creation, download, deletion and download tickets | No | No | Yes |
| Restore stored or uploaded backup | No | No | Yes, with the administrator?s current password |

LawMIS defines `ROLE_ADMIN` and `ROLE_LAW_MANAGER`. Both staff interfaces expose law management, publication and deletion. The administrator-only account and backup grants follow existing LawMIS workflows and the corresponding IMIS route guards. Spring enforces these grants. Account mutations use explicit input fields and take the actor from the session. Role changes and deactivation revoke the affected account?s sessions. Staff attachment downloads and previews resolve the attachment ID together with its law ID.

Create backups with `POST /api/backup/create`. Download ticket issuance and redemption both use POST and require the same active administrator session. Tickets are single-use and expire after ten minutes. The browser uses the authenticated streaming download URL for large archives. Both restore endpoints accept the administrator?s current password in the multipart request body. Spring rechecks the administrator session, applies the existing account-level password-attempt limiter and verifies the password before invoking restore. Backup writes use the Phase 2 Origin and request-header checks. Restore progress is scoped to the issuing session.

### Runtime database configuration

Provision the existing production JDBC URL, username and password as `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD` via the protected runtime environment or secret store before releasing the server profile. Local development also requires its own `SPRING_DATASOURCE_PASSWORD`; place it in the ignored backend `.env.local` when using the development launcher. Use the existing Phase 2 session settings and deploy the corresponding frontend with the backend. Phase 3 requires no database migration or backup format change.

If the previously embedded password was used on any server, treat that credential as exposed. Coordinate rotation with the database administrator and service owners. Identify every consumer, arrange a maintenance window, change the password on the affected PostgreSQL role, update the secret for the application and backup/restore consumers, and verify database connectivity and backup access before reopening traffic. Keep the new credential in the runtime secret store and retire artifacts and configuration that carry the old value.

### Phase 3 verification

The focused backend suite passed 43 tests. It exercised the Spring security chain with test sessions and used temporary files and mocked database operations. The Next.js production build passed. An end-to-end restore against PostgreSQL through the deployed proxy remains a staging check.



## Phase 4 - File security

### Scope and behavior

Only new law PDFs and new JPEG/PNG profile images enter validation, including replacements. The backend checks the extension and declared MIME against byte detection using Apache Tika Core 3.4.0. Apache PDFBox 3.0.8 parses PDFs in strict mode. Inspection follows reachable objects and rejects JavaScript, embedded files, launch actions, rich media, XFA, form submissions/imports and encrypted documents. No text extraction, OCR, font allowlist, rewriting or language check is used. Older well-formed PDFs, scans, embedded fonts and Unicode names are supported. Files needing parser repair may fail on new upload. No background scan or changes to stored documents occur.

ImageIO checks dimensions before decoding. Limits are 10,000 pixels per axis and 16 million pixels overall. The existing 100 MiB default per file can be lowered with file.storage.max-bytes (FILE_STORAGE_MAX_BYTES). Keep servlet and proxy limits aligned. Two validations may run concurrently per JVM. The PDF walk limits references and entries to one million, checks elapsed time against 15 seconds between objects and permits up to 25,000 pages. These checks cannot interrupt individual parser calls or guarantee a heap or CPU ceiling. Monitor heap, request latency and temporary disk usage. Keep Java and libraries patched.

Staged bytes are checked before exclusive creation under a UUID name. Original law names remain in the database. Reads enforce containment and log unsafe or incompatible paths without printing document paths. Legacy reads bypass content validation. Keep temporary and storage directories private to the service, with no untrusted local writers or linked ancestors. Path checks alone cannot prevent a privileged local process swapping directories during access.

Replacements update matching language rows in place across the sequence group. Unchanged languages are left alone. Ambiguous duplicate matches fail safely. Serializable law updates and deletions can abort under contention. Reload before retrying. Explicit deletion removes authorized database records only. No physical cleanup of shared, superseded or unreferenced completed uploads is performed, including after rollback or a later upload failure. Monitor retained storage and backup growth. Cleanup needs separate approval.

### Deployment and rollback

No schema, frontend, backup format, service or port changes are required. Verify a consistent database and complete attachment backup, checksums and isolated restore before release. Retain the previous application artifact. On staging with synthetic data, verify PostgreSQL concurrent replacement/deletion and rollback, legacy paths, public IDs, sequence groups, multilingual signed and scanned PDFs, proxy range requests, permissions, symlink rejection, backup restore and peak resources. Stop writes during cutover. Roll back the backend artifact with writes paused and verify reads before reopening. The previous version can physically delete files and change IDs, so keep attachment mutations disabled until safe. Never automatically restore over live data or prune retained files.

Tika and structural validation cannot establish that a file is malware-free. A separate optional phase could use a local ClamAV daemon over a private socket before publication, with signature updates, bounded queues, timeouts and an explicit failure policy. No scanning service was added. Never send documents to external scanners.

### Changed files and verification

Backend changes cover pom.xml, AccountController, LawController, UserController, LawAttachmentRepository, LawService, FileStorageService and UploadValidator. Tests cover BackupControllerTest and UploadSecurityTest. H2 is test-only and uses an isolated in-memory database with mocked repository adapters. The backup controller test uses a valid PNG and checks the existing incorrect-password response.

Local verification passed 46 focused tests with zero skips on JDK 23, targeting Java 17. H2 2.3.232 exercised rollback. Coverage included embedded multilingual text, Unicode names, image-only PDFs, active content, MIME and size checks, image limits, traversal, retained shared files, stable IDs and URLs, range requests, session and role checks, and backup/restore fixtures. Windows denied symlink creation, so the link test simulated the filesystem link response. PostgreSQL concurrency and native symlink tests remain staging checks. No frontend files changed.


## Phase 5 - Injection prevention and input validation

### Findings and fixes

- High impact, administrator access required. Zero or negative manual log retention could select nearly all logs for deletion. The service rejects nonpositive and out-of-range intervals before calling the repository. Scheduled retention is unchanged.
- Medium. Law, user and activity endpoints accepted unchecked sort properties and unbounded page sizes. RequestPages allowlists each domain's fields, validates direction and array shape, caps pages at 500 rows and rejects negative or overflowing offsets. The existing law search default, ID tiebreaker and 200-row public request remain supported.
- Medium. Exception responses and failed progress snapshots could expose SQL, process diagnostics and paths. Safe responses preserve HTTP status for explicit status exceptions. New validation errors use the request locale for Pashto, Dari or English. Existing file and authentication messages remain separate.
- Medium. Invalid dates, identifiers, numeric ranges and oversized input could reach conversion or persistence. Incoming requests now check positive IDs, nonnegative sequence numbers, report months and years, ordered dates, calendar names and publication date components. Shamsi conversion rejects rollover. Hijri validation allows days 1 through 30 without imposing a specific lunar observation calendar. Law JSON is limited to 16,777,216 characters and title searches to 8,192. Account fields allow 1,024 characters and password fields 65,536. No character stripping or new legal-text normalization is used.
- Low. Backup filename handling now rejects blank names, control characters and paths outside the configured parent. Backup formats, executable configuration, fixed options and staging remain unchanged.

Review found no confirmed request-driven SQL or shell injection. Native SQL, JPQL, Criteria and JDBC use bound values or fixed identifiers. PostgreSQL tools use ProcessBuilder argument lists with server-controlled tool names and dump paths. Uploaded names do not select executables or flags. Trusted configuration and PATH are still required. Restore packages must come from a trusted source. Archive checksums do not establish provenance or make database restore scripts safe.

### Files and release

Changed controllers include Account, ActivityLog, Backup, Law, PublicAnalyticsReport, PublicDocuments and User. Request changes cover LoginForm, LawDTO, LawSearchCriteriaDTO, CreateUserRequest, UpdateUserRequest, ChangePasswordRequest, ResetPasswordRequest and ResetPasswordOTPRequest. Other changes cover GlobalExceptionHandler, RequestPages, DateConversionService, LawService, MyUserDetailService, LogCleanupService, DbBackupService and RestoreProgressService. Tests include InputValidationTest, BackupControllerTest, DbBackupServiceTest and RestoreProgressServiceTest.

No new configuration, dependencies, migrations, historical revalidation, frontend build or changes to stored documents are required. Verify a restorable database and attachment backup before rollout. Stage the backend with synthetic PostgreSQL data and trusted test archives. Check multilingual search and sorting, report totals, historical date formats, request limits, authorized log cleanup and a disposable end-to-end restore. Verify proxy body limits since application validation runs after request binding. Monitor expensive unpaginated title searches and validation failures. Deploy the backend artifact alone. For rollback redeploy the prior Phase 4A artifact, retain all data and restrict manual cleanup until fixed.

Local Maven verification passed 40 tests with zero failures, errors or skips across InputValidationTest, BackupControllerTest, PublicDocumentsControllerTest, AccountControllerLoginTest, DbBackupServiceTest and RestoreProgressServiceTest. Checks included mocked JDBC argument binding, simulated PostgreSQL commands, temporary archives, multilingual input and errors, date and page bounds, retention, role checks and public file access. No production database or live restore was used.


## Phase 6 - Authenticated recovery

Recovery remains available only to authenticated callers. The existing UI accepts six alphanumeric characters. SecureRandom selects six from a 32-character alphabet. A locked user row serializes issuance, verification and password changes. The server checks the active session and the registered email, returns the same initiation response for unknown or mismatched addresses and delivers only to the registered address after commit. Email names are HTML escaped. No code or reset token is returned in a response body. The existing HttpOnly reset cookie remains the credential transport.

The existing runtime LAWMIS_JWT_SECRET supplies the input for the dedicated OTP key described below. Keep the same protected random key of at least 64 decoded bytes across instances. No new secret, dependency or migration is required. Each MAC binds the password recovery purpose, account ID, issuing session, database challenge ID, registered email and code. Comparison uses MessageDigest.isEqual. A transaction allocates the challenge ID using a non-secret placeholder, then writes the versioned digest before commit. Only v2 records are eligible. Pending plaintext codes are ignored without modifying old data. Affected users must request a fresh code.

Codes expire after five minutes and allow at most five verification attempts each. Existing IP, target, account and reset limits remain in force. The versioned field includes up to five attempt timestamps. Account-locked checks also count recent attempts across superseded rows and limit deliveries across JVMs using the existing policy windows. Resending retires previous codes and outstanding reset grants for that account. Verification consumes the challenge in the same transaction as issuing the session-bound grant. Reset consumes that grant, writes BCrypt and revokes all sessions for that user atomically.

Changed files include ForgotPasswordService, ForgotPasswordRepository, ForgotPassword, ResetPasswordRequest, UserController, AuthSessions, OtpPostgresTest and BackupControllerTest. Existing authorization, browser routes, translations, SMTP settings and password hashes remain unchanged.

### Release and rollback

Verify backups and stage with synthetic accounts and a mail sink. Check the existing OTP column supports at least 147 characters (the entity default is 255), synchronized clocks and consistent JVM time zones. Test resend ordering, registered-address delivery, browser cookie flags, rate limits and session revocation through the proxy. Keep credential-bearing request, cookie and SMTP debugging disabled. Pause recovery during cutover, drain existing requests and allow prior short-lived reset grants to expire. Deploy all instances together. Avoid mixing legacy and versioned verifiers. Roll back the artifact with recovery blocked until a secure verifier is restored. No record rewrite, password reset, key rotation or global session invalidation is needed.

Residual risks include synchronous mail timing, delayed or out-of-order delivery, shared key compromise, and historical plaintext records in old data and backups. An interrupted post-commit send can require a fresh request. Existing IP limits remain per instance. Signed-out recovery needs a separate reviewed workflow and explicit approval.

Local verification passed 21 tests with no skips or failures across OtpPostgresTest, AuthAbuseGuardTest, SessionSecurityTest and BackupControllerTest. A disposable PostgreSQL 17 cluster used synthetic users and mocked mail. Coverage included signed-out denial, generic responses, incorrect, expired, legacy and superseded codes, resend budgets, account and session isolation, replay, concurrent verification and reset, BCrypt compatibility and selective session revocation. No real mail was sent. No frontend changes or build were needed.


## Phase 7 - XSS prevention and browser security

### Findings and changes

No confirmed executable stored or reflected XSS was found in the reviewed React text, search, notification, preview or report flows. Preserve React escaping and the multilingual source data. The PDF export creates a local HTML frame. Table values were already escaped. The language attribute now uses the same output encoding. The home preview isolates the opener and encodes the language parameter. The proxy chooses login destinations from configured locales. Attachment resumption additionally rejects credentials and non-HTTP schemes before session refresh. Existing same-origin path checks remain in place.

Credentialed Spring CORS previously included hardcoded IP and localhost origins and accepted any header. SecurityConfiguration now trusts only the existing SessionPolicy browser origin. Allowed request headers are Accept, Content-Type, X-LawMIS-Request, Range and If-Range. Existing origin checks, CSRF request header, cookies and roles remain unchanged. The edge continues to hide upstream CORS grants for the same-origin deployment.

### Policy ownership

Next.js 16.5.1 production proxy supplies Content-Security-Policy-Report-Only to the App Router and browser on matched localized pages. It replaces caller CSP input with a fresh nonce per request. The evaluated routes already render dynamically. No force-dynamic setting, new dependency or data rewrite was added. The candidate policy is

    default-src 'self'; script-src 'self' 'nonce-<per-request>'; script-src-attr 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self'; worker-src 'self' blob:; frame-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'self'; form-action 'self'; report-uri /_csp-report

Inline styles support component styling, charts and the print frame. Local images, profile previews, report assets and fonts remain available. PDF previews are separate navigations. No script unsafe-inline, eval, wildcard origin or external report service is configured. Reports are discarded locally with HTTP 204 and edge access logging disabled for that path. Inspect browser consoles in staging. Report-Only does not block script execution.

Nginx templates suppress duplicate upstream headers and set DENY framing, nosniff, strict-origin-when-cross-origin and a Permissions-Policy denying camera, microphone, geolocation, payment and USB. Only the HTTPS server emits HSTS with the existing 86400 second lifetime. No preload or subdomain coverage. Keep upstream ports private. Direct Next.js access bypasses the edge protections.

### Verification and release

- Frontend files in Law-MIS-1 include src/proxy.ts, src/lib/browser-policy.js, src/lib/report-html.js, src/lib/staff-attachment-navigation.js, src/app/[locale]/page.js, src/app/[locale]/admin/reports/reportExport.js and tests/browser-security.test.mjs.
- Backend and template files include SecurityConfiguration.java, BackupControllerTest.java and deployment-review/etc/nginx/snippets/lawmis-proxy.conf and lawmis-routes.conf.
- 20 focused Maven tests and 8 Node tests passed. One isolated production build passed. Local production HTTP checks with synthetic documents verified fresh matching script nonces, no enforced policy, escaped title markup, preview links, RTL/LTR pages and signed-out admin redirection. Both Nginx templates passed static header checks. Nginx was unavailable locally.
- Stage matching frontend, backend and reviewed templates. Confirm the configured browser origin exactly matches the HTTPS site. Run nginx -t on the staged configuration. Check headers once each on HTML, API, downloads, redirects and errors as applicable. Verify HSTS only on HTTPS. Keep HTML and nonce headers together and avoid shared caching. Check hard reloads and client navigation, login/refresh/CSRF, console violations, charts, fonts, profile images, PDF range requests, report export, public metadata, canonical links, robots and sitemap in supported browsers.
- After a clean staging review, change cspHeader in src/lib/browser-policy.js to Content-Security-Policy, rebuild and retest enforcement on staging before a limited rollout. Keep the header single-owned. Revert to the report-only artifact on unexpected violations. For full rollback restore prior application artifacts and reviewed templates together, validate configuration and recheck origin and session behavior. No database or document rollback is needed.

### Phase 6 key separation finding (resolved after Phase 7)

The original ForgotPasswordService used the password-recovery-otp-v1 purpose label. That version reused the JWT signing bytes for OTP HMAC. The following change resolves the finding.

JwtUtilityClass now derives a 32-byte OTP-only key once at startup using RFC 5869 HKDF-SHA256 with the existing decoded runtime secret, absent salt (32 zero bytes) and ASCII info LawMIS/password-recovery/otp-hmac/v2. Java Mac performs extract and the single expansion block. The OTP MAC uses password-recovery-otp-v2. HS512 signing, JWT validation, refresh and reset credentials retain their prior keys and formats. The root secret still requires protection since its compromise affects both uses.

ForgotPasswordService accepts only v2 challenges. ForgotPasswordRepository includes recent v1 activity for account-wide delivery and attempt budgets. No old-key fallback, historical conversion, migrations, new configuration or dependencies are required. Keep the existing secret unchanged. Pause recovery during coordinated backend replacement so no v1 verifier remains available. Request fresh codes after rollout. If reverting, keep OTP recovery paused until the v2 verifier is restored. No global session revocation or password changes are required.

Seven focused tests passed in SessionSecurityTest and OtpPostgresTest with disposable PostgreSQL and mocked email. Coverage included an independent Node HKDF fixture, direct-key separation, an independently signed legacy JWT, v1 rejection with retained attempt history, fresh OTPs, expiry, binding, concurrent single use and session revocation.


## Phase 8 - API abuse and resource protection

### Findings and limits

Authentication budgets, page-size limits, upload parsing limits and backup locks already existed. Expensive business requests lacked separate admission limits. Download tickets could grow without a hard cap, and long-lived progress streams could accumulate scheduled work.

ApiAbuseFilter runs after authorization and before MVC processing. Each group has independent fixed 60-second windows starting at the first admitted request per IP and per signed-in account ID. Both limits apply when signed in. Anonymous traffic uses the IP limit. Larger IP allowances accommodate shared offices. Only accepted requests consume counters. There is no application waiting queue at these gates. Concurrent work is limited per group across the instance. Saturation returns HTTP 429 with Retry-After in seconds and a generic English, Pashto or Dari message selected by request locale. Busy gates advise a one-second retry. Do not blindly retry writes.

| Group | Requests/IP/min | Requests/account/min | Concurrent | Scope |
| --- | ---: | ---: | ---: | --- |
| search | 600 | 120 | 8 | Title, sequence, staff law filters and user lists/search |
| report | 240 | 60 | 6 | Law reports and activity log |
| analytics | 120 | 30 | 4 | Public analytics reports |
| event | 360 | 120 | 12 | Page-view submissions |
| catalog | 2400 | 300 | 24 | Public listing, document metadata, index and remaining law routes |
| download | 900 | 180 | 32 | Full PDF views and downloads |
| range | 6000 | 1800 | 48 | PDF requests carrying Range |
| upload | 120 | 24 | 4 | Law create/edit, registration and profile uploads |
| backup | 20 | 6 | 1 | Backup creation, restore and deletion |
| archive | 120 | 30 | 4 | Backup lists, tickets, downloads and password verification |
| progress | 1200 | 240 | 32 | Progress creation and polling |
| stream | 120 | 20 | 32 | Progress SSE until async completion |

These are starting values for staging. To override a group, supply all three positive values using Spring properties, for example

    lawmis.api-limits.rules.search.ip=600
    lawmis.api-limits.rules.search.account=120
    lawmis.api-limits.rules.search.concurrent=8
    lawmis.api-limits.keys-per-scope=4096
    lawmis.api-limits.query-seconds=90

Each group has separate bounded IP and account maps (4096 keys each by default, 1 to 100000 allowed). Expired entries are removed in insertion order. At capacity new keys wait for expiry via 429 responses without evicting live entries. A distributed flood can deny new clients within that scope. Fixed windows permit bursts across boundaries. Limits reset on restart and multiply across instances. Backup locks, tickets and progress remain local. Use a single backup operator instance and session affinity for progress and tickets. No shared limiter or new infrastructure was added.

The query setting is a Spring transaction timeout on selected law searches, listings, summaries and the analytics report. Verify driver cancellation in staging. It does not impose a wall-clock deadline on file streams or backup processes. Existing archive locks, process and proxy timeouts, pagination, upload bounds, authentication budgets and SSE lifetime remain intact. The ticket map now caps at 1024 entries. Existing 100-job progress capacity returns 429 when full. A Range header selects its own bounded budget, not a byte quota. Protect bandwidth and upstream connection capacity separately.

### Proxy, staging and rollback

Reuse Phase 1 server.forward-headers-strategy=none and lawmis.auth-abuse.trusted-proxies with exact directly connected proxy IPs only. Restrict direct backend access. Nginx must overwrite X-Real-IP with the client address and discard forwarded chains. Requests from untrusted peers use the socket address. Server-side Next.js fetches may share a loopback bucket. Existing Nginx page-view protection remains 60 requests/min/IP with burst 30. Local templates add localized 429 JSON and Retry-After for edge rejections without overriding upstream retries.

No mandatory configuration or schema changes. Stage with synthetic data, test trusted and untrusted ingress, spoofed headers, shared offices, independent accounts, crawler/index bursts, PDF seeking, concurrent uploads, database timeouts, polling, SSE disconnects and long backup/restore runs. Measure latency, 429 rates, heap, thread and connection pools and adjust limits before deployment. Validate the three Nginx templates together with nginx -t and check 429 headers through the proxy. No live Nginx changes or production load tests were performed. Drain active jobs before replacing the backend. Roll back by restoring the prior artifact and matching templates, removing overrides and verifying sessions and downloads. No record or file rewrite is needed.

Backend changes cover ApiAbuseFilter, SecurityConfiguration, AuthAbuseFilter, AuthAbuseGuard, GlobalExceptionHandler, LawService, PublicAnalyticsReportController, DbBackupService and RestoreProgressService. Local templates are lawmis-http-context.conf, lawmis-proxy.conf and lawmis-routes.conf. Test changes cover ApiAbuseFilterTest and BackupControllerTest. All 47 focused tests passed across those suites plus AuthAbuseGuardTest, DbBackupServiceTest, RestoreProgressServiceTest and PublicDocumentsControllerTest. Tests used mock requests, controlled clocks, isolated files and mocked database/backup operations. No frontend change or build was needed.


## Phase 9 - Dependencies and configuration (2026-12-22)

### Scope and results

Compared direct and transitive package versions against [OSV](https://osv.dev/), npm audit and vendor advisories. The Maven application/test graph had 127 entries per pass, with matches on 19 artifacts before and two after. The npm lock went from 1,141 entries to 989. npm audit went from 35 affected packages (6 critical, 19 high, 7 moderate, 3 low) to four (1 critical, 2 high, 1 moderate), including dependent ExcelJS. OSV matched three remaining npm packages directly. These are package matches, including development tools, without proof of exploitability. Feeds can lag. Build plugins, bundled code and deployed runtimes need separate release checks.

Backend pom.xml updates the Boot parent from 3.5.4 to 3.5.16, Framework from 6.2.9 to 6.2.19 and Security from 6.5.2 to 6.5.11. See table for managed libraries and overrides. Pinned JetBrains annotations at resolved 26.1.0 and retained effective ICU 74.2 once. [pgJDBC](https://jdbc.postgresql.org/security/) updated. [Tika Core](https://tika.apache.org/download.html) 3.4.0 and [PDFBox](https://pdfbox.apache.org/security.html) 3.0.8 had no feed matches. Keep tracking parser updates. ClamAV stays deferred.

Frontend package.json and package-lock.json pin Next 16.5.1 to 16.5.3. [GHSA-rq6j-fh97-5944](https://github.com/vercel/next.js/security/advisories/GHSA-rq6j-fh97-5944) is high, fixed from 16.5.2. Build output already sits outside public. [Next 16](https://nextjs.org/support-policy) is active LTS. React and React DOM 19.1.1 unchanged. Track [Server Components advisories](https://react.dev/blog/2025/12/11/denial-of-service-and-source-code-exposure-in-react-server-components) through Next as well as standalone packages. Removed unused body-parser, express, formidable, js-cookie, mongodb, mongoose, multer, sqlite3 and the npm fs placeholder. Its package flag alone does not establish compromise.

### Original version matches and resulting resolutions

Severity comes from advisory metadata. Remaining matches are detailed below.

| Package | Before | After | OSV advisory severity and identifiers |
|---|---|---|---|
| ch.qos.logback:logback-core | 1.5.18 | 1.5.38 | MODERATE CVE-2025-11226 / LOW CVE-2026-10532, CVE-2026-1225, CVE-2026-9828 |
| org.apache.logging.log4j:log4j-api | 2.24.3 | 2.25.5 | MODERATE CVE-2026-49844 |
| org.apache.tomcat.embed:tomcat-embed-core | 10.1.43 | 10.1.63 | HIGH CVE-2025-48989, CVE-2025-55752, CVE-2026-24734, CVE-2026-24880, CVE-2026-34483, CVE-2026-34487, CVE-2026-41284, CVE-2026-42498, CVE-2026-43513, CVE-2026-53404 / CRITICAL CVE-2026-118028, CVE-2026-41293, CVE-2026-43512, CVE-2026-43515, CVE-2026-55276, CVE-2026-65182, CVE-2026-65905, CVE-2026-68525 / MODERATE CVE-2025-66614, CVE-2026-25854, CVE-2026-55956 / LOW CVE-2025-55754, CVE-2025-61795, CVE-2026-43514 |
| org.springframework:spring-web | 6.2.9 | 6.2.19 | MODERATE CVE-2026-41854, CVE-2026-59281 |
| org.springframework:spring-webmvc | 6.2.9 | 6.2.19 | HIGH CVE-2026-41842, CVE-2026-41845 / MODERATE CVE-2025-41242, CVE-2026-22737, CVE-2026-22745, CVE-2026-41841, CVE-2026-41843, CVE-2026-41844, CVE-2026-41846, CVE-2026-41853 / LOW CVE-2026-22735, CVE-2026-22741 / CRITICAL CVE-2026-47884, CVE-2026-47890 |
| org.springframework:spring-expression | 6.2.9 | 6.2.19 | LOW CVE-2026-41852 / HIGH CVE-2026-41850 / MODERATE CVE-2026-41851 |
| org.springframework.data:spring-data-commons | 3.5.2 | 3.5.13 | MODERATE CVE-2026-41711, CVE-2026-41721 / HIGH CVE-2026-41695, CVE-2026-41716 |
| org.postgresql:postgresql | 42.7.7 | 42.7.15 | HIGH CVE-2026-42198, CVE-2026-54291 |
| org.assertj:assertj-core | 3.27.3 | 3.27.7 | HIGH CVE-2026-24400 |
| org.springframework:spring-core | 6.2.9 | 6.2.19 | LOW CVE-2026-41848 / HIGH CVE-2025-41249 |
| org.springframework.security:spring-security-core | 6.5.2 | 6.5.11 | HIGH CVE-2025-41248 / LOW CVE-2026-22746 / MODERATE CVE-2026-22751 |
| org.springframework.security:spring-security-web | 6.5.2 | 6.5.11 | MODERATE CVE-2026-41706, CVE-2026-47838 / CRITICAL CVE-2026-22732 |
| org.apache.commons:commons-lang3 | 3.17.0 | 3.18.0 | MODERATE CVE-2025-48924 |
| org.springframework.boot:spring-boot-starter-mail | 3.5.4 | 3.5.16 | MODERATE CVE-2026-40992 |
| com.fasterxml.jackson.core:jackson-databind | 2.19.2 | 2.21.10 | MODERATE CVE-2026-19032, CVE-2026-54514, CVE-2026-54515, CVE-2026-59888, CVE-2026-59889, CVE-2026-77310, CVE-2026-83557 / HIGH CVE-2026-54512, CVE-2026-54513, CVE-2026-68497, CVE-2026-91776, CVE-2026-91777 |
| com.fasterxml.jackson.core:jackson-core | 2.19.2 | 2.21.10 | MODERATE CVE-2026-18401 / HIGH CVE-2026-68494, CVE-2026-89407, CVE-2026-89425 |
| org.springframework.boot:spring-boot-devtools | 3.5.4 | 3.5.16 | HIGH CVE-2026-40972 |
| org.springframework.boot:spring-boot | 3.5.4 | 3.5.16 | HIGH CVE-2026-40973 |
| org.springframework.boot:spring-boot-autoconfigure | 3.5.4 | 3.5.16 | MODERATE CVE-2026-41001 |
| @babel/runtime | 7.26.9 | 7.29.20 | MODERATE CVE-2025-27789 |
| @tootallnate/once | 1.1.2 | Removed | LOW CVE-2026-3449 |
| body-parser | 1.20.3 | Removed | HIGH CVE-2026-111181 / LOW CVE-2026-12590 |
| brace-expansion | 1.1.11 | 5.1.6, 1.1.22, 2.1.8 | HIGH CVE-2026-102276, CVE-2026-102278, CVE-2026-13149, CVE-2026-14257, CVE-2026-69152 / MODERATE CVE-2026-102277, CVE-2026-33750 / LOW CVE-2025-5889 |
| browserslist | 4.25.3 | 4.30.0 | HIGH CVE-2026-73088, CVE-2026-73089 |
| yaml | 1.10.2 | 1.10.3 | MODERATE CVE-2026-33532 |
| cross-spawn | 7.0.6 | 7.1.2 | CRITICAL CVE-2026-137199 / HIGH CVE-2026-137197, CVE-2026-137198 |
| dompurify | 3.2.5 | 3.5.2 | MODERATE CVE-2025-15599, CVE-2026-0540, CVE-2026-140391, CVE-2026-41238, CVE-2026-41239, CVE-2026-41240, CVE-2026-49458, CVE-2026-49459, CVE-2026-49978, CVE-2026-65898, CVE-2026-65902, CVE-2026-65903, CVE-2026-65912, CVE-2026-65913, CVE-2026-65914, CVE-2026-75838 / LOW CVE-2026-109345, CVE-2026-116802, CVE-2026-116803, CVE-2026-65899, CVE-2026-65900, CVE-2026-65901, CVE-2026-66010 / HIGH CVE-2026-144292 |
| uuid | 8.3.2 | 8.3.2, 11.1.1 | MODERATE CVE-2026-41907, CVE-2026-41988 |
| fflate | 0.8.2 | 0.8.4 | MODERATE CVE-2026-45820 |
| formidable | 3.5.2 | Removed | LOW CVE-2025-46653 |
| fs | 0.0.1-security | Removed | Unrated MAL-2025-21003 |
| http-cache-semantics | 4.1.1 | Removed | HIGH CVE-2026-93750 |
| ip-address | 9.0.5 | Removed | MODERATE CVE-2026-101911, CVE-2026-101912, CVE-2026-101913, CVE-2026-111997, CVE-2026-42338 / HIGH CVE-2026-69192 |
| js-cookie | 3.0.5 | Removed | HIGH CVE-2026-46625 |
| jspdf | 3.0.1 | 3.0.4 | HIGH CVE-2025-57810, CVE-2026-24133, CVE-2026-24737, CVE-2026-25535, CVE-2026-25755, CVE-2026-25940, CVE-2026-31898 / MODERATE CVE-2026-24040, CVE-2026-24043 / CRITICAL CVE-2025-68428, CVE-2026-31938 |
| jws | 3.2.2 | 3.2.3 | HIGH CVE-2025-65945 |
| lodash | 4.17.21 | 4.18.1 | HIGH CVE-2026-4800 / MODERATE CVE-2025-13465 |
| lodash-es | 4.17.21 | 4.18.1 | HIGH CVE-2026-4800 / MODERATE CVE-2025-13465 |
| moment | 2.30.1 | 2.31.0 | MODERATE CVE-2026-17495 |
| mongodb | 6.14.2 | Removed | HIGH CVE-2026-119179 / MODERATE CVE-2026-126835 / CRITICAL CVE-2026-126837 |
| mongoose | 8.12.1 | Removed | MODERATE CVE-2026-125116, CVE-2026-125118, CVE-2026-142595, CVE-2026-142597, CVE-2026-73562 / HIGH CVE-2026-125117, CVE-2026-125119, CVE-2026-142596, CVE-2026-42334 / CRITICAL CVE-2026-125120 |
| multer | 1.4.5-lts.1 | Removed | HIGH CVE-2025-47935, CVE-2025-47944, CVE-2025-48997, CVE-2025-7338, CVE-2026-2359, CVE-2026-3304, CVE-2026-3520, CVE-2026-5079, CVE-2026-77078, CVE-2026-82333 / LOW CVE-2026-77063 |
| path-to-regexp | 0.1.12 | Removed | HIGH CVE-2024-45296, CVE-2026-4867 |
| proxy-addr | 2.0.7 | Removed | CRITICAL CVE-2026-90711 |
| qs | 6.13.0 | Removed | MODERATE CVE-2025-15284, CVE-2026-110816, CVE-2026-82417, CVE-2026-8723 / LOW CVE-2026-2391 |
| tar | 6.2.1 | Removed | CRITICAL CVE-2026-59873 / HIGH CVE-2026-140118, CVE-2026-140119, CVE-2026-140229, CVE-2026-140230, CVE-2026-140231, CVE-2026-140234, CVE-2026-140236, CVE-2026-140238, CVE-2026-140239, CVE-2026-140240, CVE-2026-140244, CVE-2026-140246, CVE-2026-140247, CVE-2026-23745, CVE-2026-23950, CVE-2026-24842, CVE-2026-26960, CVE-2026-29786, CVE-2026-31802, CVE-2026-59874, CVE-2026-73566 / MODERATE CVE-2026-53655, CVE-2026-59871, CVE-2026-59875 |
| tar-fs | 2.1.2 | 2.1.6 | HIGH CVE-2025-48387, CVE-2025-59343 |
| unzipper | 0.10.14 | 0.10.14 | HIGH CVE-2026-59972 |


### Outstanding risks and approvals

- [Boot 3.5.16](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/) ends community maintenance for this line. Arrange vendor coverage for Boot, Framework and Security or approve a supported major upgrade. Framework 6.2.19 retains critical [CVE-2026-47884](https://spring.io/security/cve-2026-47884/) and [CVE-2026-47890](https://spring.io/security/cve-2026-47890/) and moderate [CVE-2026-59281](https://spring.io/security/cve-2026-59281/). No XsltView, SSE view fragments or EscapedErrors usage found. Keep progress events JSON only. Check commercial 6.2.20 or later against each advisory.
- jsPDF 3.0.4 still matches ten advisories in the row above excluding CVE-2025-57810. Critical CVE-2025-68428 and CVE-2026-31938 remain. Preserve browser canvas export and save only. Avoid server file input, untrusted URLs, HTML and new-window output. [Review vendor fixes](https://github.com/parallax/jsPDF/security/advisories/GHSA-wfv2-pwc8-crg5) and approve 4.2.1 or newer after export compatibility testing.
- ExcelJS 4.4.0 pulls vulnerable unzipper and uuid 8 (identifiers above). Direct uuid 11.1.1 is separate. Keep export only, avoid archive imports and review upstream fixes or approve a tested replacement. No forced overrides. Deprecated glob 7, fstream and uuid 8 and end-of-life ESLint 9 require follow-up.
- [Java](https://www.oracle.com/java/technologies/java-se-support-roadmap.html) target remains 17 LTS. Local 23.0.2 is obsolete. Verify supported vendor patches in staging and obtain approval before changing Java versions.

### Configuration and exposure

Backend src/main/resources/application.properties, application-local.properties and application-server.properties now read SPRING_MAIL_PASSWORD without a credential fallback. dev.ps1 honors process configuration, local environment file then an ignored Windows user-bound .mail-password.local.dpapi copy verified locally. Never distribute that file. Supply the existing value through protected runtime configuration elsewhere before rollout. Server profile validates schema, disables API docs, debug, trace and development tooling and suppresses detailed errors and management exposure. Actuator absent. Keep only server active outside development. Both .gitignore files updated. Frontend .env.example provides non-secret settings. Removed .env.local from the index only. Preserve every deployment's protected copy before checkout because Git can remove previously tracked files. No secret identified in public variables. Keep backend credentials out of NEXT_PUBLIC settings, build logs and client bundles.

Restrict repository access immediately. Treat committed SMTP, historical database and MongoDB credentials and frontend SECRET_KEY as exposed. Arrange coordinated rotation and session impact review separately. Git still tracks 19 SQL backups by filename under src/main/resources/backups. Contents untouched and excluded from Maven resources. Obtain separate approval for repository cleanup and history handling. No rotation, history rewrite, production access or data migration performed.

### Verification and release

49 focused Maven tests passed across StartupConfigurationTest, SessionSecurityTest, BackupControllerTest, PublicDocumentsControllerTest, UploadSecurityTest, DbBackupServiceTest and ApiAbuseFilterTest. Checked packaged resource settings and PowerShell syntax. Eight frontend tests passed. Synthetic PDF and XLSX buffers generated. One isolated Next production build passed with a parent lockfile root warning. The developer installation was left unchanged.

Stage a fresh checkout with protected environment values, existing datasource and signing keys and the server profile. Run npm ci --legacy-peer-deps --ignore-scripts from the committed lock, then build in isolation. Recheck advisories and verify schema validation on a disposable database, SMTP with a test sink, sanitized errors, closed docs and management routes, authentication, cookies, rate limits, multilingual search, RTL exports, PDF downloads and isolated backup/restore. Inspect logs and bundles for leakage. Resolve or explicitly accept remaining risks before promotion. Deploy matched artifacts after draining jobs. Roll back to previously verified artifacts with protected environment overrides retained, docs disabled and schema validation enforced. Never restore tracked secrets or overwrite data.

### One-time frontend transition before the first pull that removes `.env.local`

Git can delete a previously tracked file on pull even when the incoming revision ignores it. For each existing checkout using this file, run the following from the frontend root as the deployment user in a POSIX shell. Use a protected home directory outside both repositories. Keep the backup location private and available for recovery. If the file is absent, managed as a link or supplied externally, first confirm the existing provisioning method and preserve that source. Do not create a replacement from `.env.example`.

```sh
(
  set -eu
  umask 077
  test -f .env.local && test ! -L .env.local || exit 1
  saved=$(mktemp -d "$HOME/lawmis-env.XXXXXXXX")
  printf 'Keep this backup directory for recovery: %s\n' "$saved"
  cp -p .env.local "$saved/.env.local"
  cmp -s "$saved/.env.local" .env.local
  git pull --ff-only
  if [ ! -e .env.local ] && [ ! -L .env.local ]; then
    cp -p "$saved/.env.local" .env.local
  fi
  test -f .env.local && test ! -L .env.local || exit 1
  cmp -s "$saved/.env.local" .env.local
  test -z "$(git ls-files -- .env.local)"
  git check-ignore -q .env.local
  printf 'Environment preserved and ignored.\n'
)
```

**Stop before building unless the success message appears.** A locally modified tracked file can block the pull. Do not force checkout, reset, clean or overwrite differing files. Keep the verified backup and resolve the conflict separately. If interrupted after deletion, set `saved` to the recorded directory in the frontend root, repeat the guarded restoration and checks above without another pull. Never commit the backup.

### Routine frontend updates

After this transition, use the usual pull, dependency install when needed, build and release process. No recurring manual restore is needed in the same checkout. Provision fresh release directories through the existing protected environment mechanism before building. Keep future temporary verification directories outside both repositories.

Preserve the exact existing API addresses and environment precedence. Load the usual build environment, including `/etc/lawmis/frontend.env` where used. Next embeds `NEXT_PUBLIC_API_BASE_URL` and `NEXT_PUBLIC_BACKUP_PATH` at build time. Keep `LAWMIS_BACKEND_URL` and `LAWMIS_PUBLIC_ORIGIN` available to server code at build and runtime. Do not substitute example URLs or switch between absolute and relative API paths. Verify existing proxy routing, public documents and sign-in in staging.

### Backend checks before deployment

- **SMTP.** The service template reads `/etc/lawmis/backend.env`. If `SPRING_MAIL_PASSWORD` already supplies the working credential, keep it. Otherwise have the authorized operator enter the same SMTP password through the protected environment file or existing secret manager using its quoting rules. Preserve host, port, username and TLS settings. Check for overrides in `SPRING_APPLICATION_JSON` and launch arguments without printing values. Keep secrets out of shell history, Git and logs. Verify configuration in staging with isolated mail delivery. Rotation is a separate decision.
- **Hibernate.** The server profile now defaults to `spring.jpa.hibernate.ddl-auto=validate`. Before deploying it, start the candidate against a disposable schema-only copy matching the deployed PostgreSQL schema, version, search path and application privileges. Isolate scheduled jobs and external integrations. Verify the effective setting including `SPRING_JPA_HIBERNATE_DDLAUTO`, confirm Hibernate starts without mapping errors and check mapped tables, column types and sequences. Validation can block startup. On mismatch hold deployment, retain the working release and request separate review. Do not switch to automatic schema updates or alter production data.

### Separate critical advisory review before production

Review Spring Web MVC 6.2.19 (CVE-2026-47884 and CVE-2026-47890) and jsPDF 3.0.4 (CVE-2025-68428 and CVE-2026-31938) against the vendor guidance and usage restrictions above. Record reachability, available patches and the release decision for each. Hold production promotion until remediated or explicitly accepted by the responsible owner. Phase 9 completion does not authorize major upgrades or production deployment.
