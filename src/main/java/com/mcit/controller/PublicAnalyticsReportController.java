package com.mcit.controller;

import jakarta.validation.constraints.*;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

@RestController
@RequestMapping("/api/public-analytics")
@RequiredArgsConstructor
public class PublicAnalyticsReportController {
    private static final ZoneId KABUL = ZoneId.of("Asia/Kabul");
    private final JdbcTemplate jdbc;

    @org.springframework.transaction.annotation.Transactional(readOnly = true, timeoutString = "${lawmis.api-limits.query-seconds:90}")
    @GetMapping
    public Map<String, Object> report(@RequestParam(required = false) LocalDate from,
                                      @RequestParam(required = false) LocalDate to,
                                      @RequestParam(defaultValue = "0") int page,
                                      @RequestParam(required = false) @Size(max = 1024) String type,
                                      @RequestParam(defaultValue = "") String search) {
        LocalDate first = from == null ? LocalDate.of(2000, 1, 1) : from;
        LocalDate last = to == null ? LocalDate.now(KABUL) : to;
        if (first.getYear() < 1 || last.getYear() > 9999 || page < 0 || page > 1000 || first.isAfter(last) || search.length() > 150) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var start = first.atStartOfDay(KABUL).toOffsetDateTime();
        var end = last.plusDays(1).atStartOfDay(KABUL).toOffsetDateTime();
        String period = " occurred_at >= ? AND occurred_at < ? ";
        String downloads = " FROM lawmis_public_event WHERE kind = 'DOWNLOAD' AND " + period;
        return Map.of(
                "trend", jdbc.queryForList("SELECT (occurred_at AT TIME ZONE 'Asia/Kabul')::date AS day, kind, count(*) AS total "
                        + "FROM lawmis_public_event WHERE " + period + "GROUP BY 1, 2 ORDER BY 1", start, end),
                "types", jdbc.queryForList("""
                        SELECT law_type,
                               count(*) FILTER (WHERE kind = 'DOWNLOAD') AS total,
                               count(*) FILTER (WHERE kind = 'DOCUMENT_VIEW') AS views
                        FROM lawmis_public_event
                        WHERE kind IN ('DOWNLOAD', 'DOCUMENT_VIEW') AND
                        """ + period + "GROUP BY law_type ORDER BY total DESC, law_type", start, end),
                "languages", jdbc.queryForList("SELECT language, count(*) AS total" + downloads
                        + "GROUP BY language ORDER BY total DESC", start, end),
                "documents", jdbc.queryForList("""
                        WITH totals AS (
                            SELECT law_id,
                                   count(*) FILTER (WHERE kind = 'DOWNLOAD') AS total,
                                   count(*) FILTER (WHERE kind = 'DOCUMENT_VIEW') AS views
                            FROM lawmis_public_event
                            WHERE kind IN ('DOWNLOAD', 'DOCUMENT_VIEW') AND
                        """ + period + """
                            AND (CAST(? AS text) IS NULL OR law_type = ?) GROUP BY law_id
                        )
                        SELECT COALESCE(l.id, t.law_id) AS law_id, l.title_ps, l.title_dr, l.title_eng,
                               COALESCE(t.total, 0) AS total, COALESCE(t.views, 0) AS views
                        FROM laws l FULL JOIN totals t ON t.law_id = l.id
                        WHERE (t.law_id IS NOT NULL OR (l.is_public AND (CAST(? AS text) IS NULL OR l.type = ?)))
                          AND (? = '' OR strpos(lower(concat_ws(' ', l.title_ps, l.title_dr, l.title_eng,
                                   l.sequence_number, COALESCE(l.id, t.law_id))), lower(?)) > 0)
                        ORDER BY total DESC, views DESC, law_id LIMIT 26 OFFSET ?
                        """, start, end, type, type, type, type, search.trim(), search.trim(), page * 25));
    }
}
