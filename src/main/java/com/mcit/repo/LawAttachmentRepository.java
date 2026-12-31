package com.mcit.repo;

import com.mcit.entity.LawAttachment;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Collection;
import java.util.Optional;

public interface LawAttachmentRepository extends JpaRepository<LawAttachment, Long> {
    
    List<LawAttachment> findByLawId(Long lawId);

    Optional<LawAttachment> findByIdAndLawId(Long id, Long lawId);

    List<LawAttachment> findByLawIdIn(Collection<Long> lawIds);
    
    List<LawAttachment> findByLawIdAndLanguage(Long lawId, String language);
    
    Optional<LawAttachment> findByLawIdAndIsPrimaryTrue(Long lawId);
    
    long countByLawId(Long lawId);
    long countByFilePath(String filePath);
    
    
}
