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

The account-wide rejection has the same status, body, and header behavior as incorrect credentials. Rejected requests skip BCrypt, so response timing can differ. Recovery initiation returns the same response for known and unknown addresses. Legacy synchronous mail delivery can also produce timing differences. Recovery endpoints still require authentication. The OTP budget uses the caller's stable account ID because the legacy OTP request carries only the code. It does not bind that code to the target account.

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

The authenticated recovery endpoints retain Phase 1 limits. Reset credentials expire in ten minutes by default and are separate opaque credentials bound to the user and the issuing session. PostgreSQL consumes them once in the password update and session revocation transaction. Keep signed-out recovery disabled until OTP challenge binding, secure OTP storage, full issuance/resend lifecycle handling, and atomic verification of a challenge are implemented. Phase 2 checks the latest unused OTP for the authenticated caller under the account lock. It still uses the legacy OTP storage and email infrastructure.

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

