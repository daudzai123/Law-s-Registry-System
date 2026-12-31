package com.mcit.dto;

import com.mcit.enums.LawType;
import com.mcit.enums.Status;
import lombok.Data;
import jakarta.validation.constraints.*;
import java.util.List;

@Data
public class LawSearchCriteriaDTO {
    private LawType type;  // Keep for backward compatibility
    @Size(max = 100) private List<LawType> types;  // Add for multiple types support
    @PositiveOrZero private Long sequenceNumber;
    @Size(max = 8192) private String titleEng;
    @Size(max = 8192) private String titlePs;
    @Size(max = 8192) private String titleDr;
    @Size(max = 32) private String publishDate;
    private Status status;
    @Positive private Long userId;
    
    // Helper method to get effective types (prioritizes 'types' over 'type')
    public List<LawType> getEffectiveTypes() {
        if (types != null && !types.isEmpty()) {
            return types;
        }
        if (type != null) {
            return List.of(type);
        }
        return null; // null means return ALL types
    }
}