package com.mcit.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.mcit.enums.LawType;
import com.mcit.enums.Status;
import lombok.Data;
import java.util.List;

@Data
public class LawDTO {
    private Long id;
    private Long sequenceNumber;
    private String collection;
    private String collection2;
    private String collection2Dr;
    private String collection2Eng;
    private String collectionListEng;
    private String collectionListDr;
    private String titleEng;
    private String titlePs;
    private String titleDr;
    private LawType type;
    private Status status;
    private String descriptionEng;
    private String descriptionPs;
    private String descriptionDr;
    private Long userId;
    private String publishDate;
    private String publishDateCalendar;
    private String createDate;
    private String updateDate;
    private List<AttachmentDTO> attachments;
    @JsonProperty("public")
     private boolean isPublic;

    // Called only for incoming multipart JSON, never while reading legacy records.
    public void validateInput(boolean creating) {
        if ((creating && type == null) || (sequenceNumber != null && sequenceNumber < 0)) {
            throw new IllegalArgumentException();
        }
        if (publishDateCalendar != null && !publishDateCalendar.isBlank()
                && !java.util.Set.of("shamsi", "hijri", "gregorian")
                        .contains(publishDateCalendar.toLowerCase(java.util.Locale.ROOT))) {
            throw new IllegalArgumentException();
        }
        if (publishDate == null || publishDate.isBlank()) return;
        if (!publishDate.matches("\\p{Nd}{4}-\\p{Nd}{1,2}-\\p{Nd}{1,2}")) throw new IllegalArgumentException();
        String[] parts = publishDate.split("-");
        int year = Integer.parseInt(parts[0]);
        int month = Integer.parseInt(parts[1]);
        int day = Integer.parseInt(parts[2]);
        if (year == 0 || month < 1 || month > 12 || day < 1 || day > 31) throw new IllegalArgumentException();
        if ("gregorian".equalsIgnoreCase(publishDateCalendar)) java.time.LocalDate.of(year, month, day);
        if ("hijri".equalsIgnoreCase(publishDateCalendar) && day > 30) throw new IllegalArgumentException();
    }
}
