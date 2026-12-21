# Public documents and analytics

Public document pages use the existing law ID and publication flag. Next.js reads
the current public record at request time. No SEO fields or law data backfill are
required. The frontend retains the public catalog and adds direct document links.

## Rollout

1. On a restored database copy, apply `src/main/resources/db/manual/V001__public_analytics.sql`
   once with PostgreSQL's `ON_ERROR_STOP` enabled. Compare law and attachment counts
   before and after. The script only creates an analytics table and its indexes.
2. Set build-time `NEXT_PUBLIC_API_BASE_URL` to the same-origin public HTTPS API
   ending in `/api`. Set `LAWMIS_BACKEND_URL` in Next.js to the internal Spring
   origin without `/api`, and `LAWMIS_PUBLIC_ORIGIN` to the official HTTPS frontend
   origin without a trailing slash. Set Spring's `LAWMIS_SESSION_BROWSERORIGIN` to
   the browser origin. In staging, leave the public SEO origin unset and use
   deployment access controls.
3. Deploy Spring Boot and Next.js together. Existing staff screens forward private
   attachment requests through the authenticated Next.js route. Anonymous users
   use the public attachment API, which checks publication and file ownership.
4. Rate limit the public page-view POST route at the reverse proxy. Forward its
   same-origin `Origin` and `X-LawMIS-Request: 1` headers to Spring. Avoid caching
   public file responses at the proxy so unpublication and download reporting
   are effective. Configure document HTML and the sitemap to respect no-store.
5. Check one record per document type and available language. Confirm an anonymous
   visitor can open the page, preview and download a public file, and cannot open
   a hidden record. Confirm staff can still preview private records and only
   admins can load analytics. Download a file and confirm the admin count increases.
6. Verify the production property in Google Search Console and Bing Webmaster
   Tools, submit `/sitemap.xml`, and inspect representative document URLs.

## Metrics

- Home, catalog and document views are browser page events with UUID deduplication.
  They require HTTPS or localhost. They do not represent unique people.
- Downloads started count eligible non-range GET requests after file lookup.
  Previews, known crawler user agents and range requests are excluded. A new
  full GET counts again. The metric does not confirm receipt of the entire file.
- Reports use Asia/Kabul calendar days, with an inclusive through date.
  Counts start after the table is installed. They do not include earlier activity.
- No names, IP addresses, user identifiers or browser fingerprints are stored.
  Set a retention period with the system owner before scheduling event deletion.
