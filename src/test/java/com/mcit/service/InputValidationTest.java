package com.mcit.service;

import com.mcit.controller.PublicAnalyticsReportController;
import com.mcit.dto.LawDTO;
import com.mcit.enums.LawType;
import com.mcit.repo.ActivityLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InputValidationTest {
    @Test void sortsAndBounds() {
        assertEquals("titleDr", RequestPages.LAWS.page(0, 200, "titleDr", "asc").getSort().iterator().next().getProperty());
        assertTrue(RequestPages.LOGS.page(1, 10, "timestamp", "desc").getSort().isSorted());
        for (String key : List.of("password", "user.password", "id; DROP TABLE users", "lower(id)"))
            assertThrows(IllegalArgumentException.class, () -> RequestPages.USERS.page(0, 10, key, "asc"));
        assertThrows(IllegalArgumentException.class, () -> RequestPages.LAWS.page(0, 10, "id"));
        assertThrows(IllegalArgumentException.class, () -> RequestPages.LAWS.page(0, 10, "id", "asc --"));
        assertThrows(IllegalArgumentException.class, () -> RequestPages.LAWS.page(Integer.MAX_VALUE, 10, "id", "asc"));
    }

    @Test void cleanupRejectsFutureCutoff() {
        var repo = mock(ActivityLogRepository.class);
        var service = new LogCleanupService();
        ReflectionTestUtils.setField(service, "activityLogRepository", repo);
        for (int value : new int[]{-1, 0, Integer.MAX_VALUE})
            assertThrows(IllegalArgumentException.class, () -> service.manualCleanup(value, "DAYS"));
        verifyNoInteractions(repo);
        service.manualCleanup(1, "YEARS");
        verify(repo).deleteLogsOlderThan(any());
    }

    @Test void analyticsBindsValues() {
        var jdbc = mock(JdbcTemplate.class);
        String search = "پښتو O'Brien ' OR 1=1 --";
        String type = "x'; --";
        new PublicAnalyticsReportController(jdbc).report(null, null, 2, type, search);
        verify(jdbc).queryForList(argThat((String sql) -> sql.contains("OFFSET ?")
                        && !sql.contains(search) && !sql.contains(type)),
                any(java.time.OffsetDateTime.class), any(java.time.OffsetDateTime.class), eq(type), eq(type), eq(type), eq(type), eq(search), eq(search), eq(50));
    }

    @Test void preservesTextAndValidatesIncomingDates() {
        var law = new LawDTO();
        law.setType(LawType.JARIDA);
        String text = "پښتو، فارسی، دری، العربية «O'Brien»".repeat(10000);
        law.setCollection(text);
        law.setPublishDateCalendar("hijri");
        law.setPublishDate("۱۴۴۸-۰۱-۳۰");
        law.validateInput(true);
        assertEquals(text, law.getCollection());
        for (String bad : List.of("1448-13-02", "1448-02-31", "1448-01-01;")) {
            law.setPublishDate(bad);
            assertThrows(IllegalArgumentException.class, () -> law.validateInput(false));
        }
        var dates = new DateConversionService();
        assertThrows(IllegalArgumentException.class, () -> dates.toHijriQamari("1403-08-31", "shamsi"));
        assertNotNull(dates.toHijriQamari("1403-08-30", "shamsi"));
    }
}
