package com.mcit.repo;

import com.mcit.entity.Law;
import com.mcit.enums.LawType;

import org.springframework.data.domain.Page;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

public interface LawRepository extends JpaRepository<Law, Long>, JpaSpecificationExecutor<Law> {

    List<Law> findBySequenceNumber(Long sequenceNumber);

    /* ===============================
       Search Methods
       =============================== */
   @Query("""
    SELECT l FROM Law l
    WHERE (
        LOWER(l.titleEng) LIKE LOWER(CONCAT('%', :title, '%')) OR
        LOWER(l.titlePs) LIKE LOWER(CONCAT('%', :title, '%')) OR
        LOWER(l.titleDr) LIKE LOWER(CONCAT('%', :title, '%'))
    )
    AND (:type IS NULL OR l.type = :type)
""")
List<Law> searchByTitle(@Param("title") String title,
                        @Param("type") LawType type);

    @Query(value = """
        WITH search_words AS MATERIALIZED (
            SELECT DISTINCT word
            FROM regexp_split_to_table(:title, '[[:space:]]+') AS term(word)
            WHERE word <> ''
        ), candidates AS MATERIALIZED (
            SELECT l.id, ARRAY[
                REGEXP_REPLACE(TRANSLATE(TRANSLATE(LOWER(COALESCE(l.title_eng, '')), 'أإآٱىیۍېؤۀەک٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹ئ', 'ااااييييوههك01234567890123456789ي'), '_ـءًٌٍَُِّْٰٕٖٜٟٓٔٗ٘ٙٚٛٝٞۖۗۘۙۚۛۜ۝۞ۣ۟۠ۡۢۤۥۦۧۨ۩۪ۭ۫۬.‌‍', ''), 'ي+', 'ي', 'g'),
                REGEXP_REPLACE(TRANSLATE(TRANSLATE(LOWER(COALESCE(l.title_ps, '')), 'أإآٱىیۍېؤۀەک٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹ئ', 'ااااييييوههك01234567890123456789ي'), '_ـءًٌٍَُِّْٰٕٖٜٟٓٔٗ٘ٙٚٛٝٞۖۗۘۙۚۛۜ۝۞ۣ۟۠ۡۢۤۥۦۧۨ۩۪ۭ۫۬.‌‍', ''), 'ي+', 'ي', 'g'),
                REGEXP_REPLACE(TRANSLATE(TRANSLATE(LOWER(COALESCE(l.title_dr, '')), 'أإآٱىیۍېؤۀەک٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹ئ', 'ااااييييوههك01234567890123456789ي'), '_ـءًٌٍَُِّْٰٕٖٜٟٓٔٗ٘ٙٚٛٝٞۖۗۘۙۚۛۜ۝۞ۣ۟۠ۡۢۤۥۦۧۨ۩۪ۭ۫۬.‌‍', ''), 'ي+', 'ي', 'g')
            ] AS titles
            FROM laws l
            WHERE (:type IS NULL OR l.type = :type)
        )
        SELECT l.*
        FROM laws l
        JOIN candidates c ON c.id = l.id
        WHERE EXISTS (
            SELECT 1 FROM unnest(c.titles) AS heading(value)
            WHERE NOT EXISTS (
                SELECT 1 FROM search_words sw
                WHERE POSITION(sw.word IN heading.value) = 0
            )
        )
        ORDER BY l.publish_date DESC NULLS LAST, l.id DESC
        """, nativeQuery = true)
    List<Law> searchByTitleCandidate(@Param("title") String title,
                                     @Param("type") String type);

    @Query(value = """
        WITH search_words AS MATERIALIZED (
            SELECT DISTINCT word
            FROM regexp_split_to_table(:title, '[[:space:]]+') AS term(word)
            WHERE word <> ''
        ), candidates AS MATERIALIZED (
            SELECT l.id, ARRAY[
                REGEXP_REPLACE(TRANSLATE(TRANSLATE(LOWER(COALESCE(l.title_eng, '')), 'أإآٱىیۍېؤۀەک٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹ئ', 'ااااييييوههك01234567890123456789ي'), '_ـءًٌٍَُِّْٰٕٖٜٟٓٔٗ٘ٙٚٛٝٞۖۗۘۙۚۛۜ۝۞ۣ۟۠ۡۢۤۥۦۧۨ۩۪ۭ۫۬.‌‍', ''), 'ي+', 'ي', 'g'),
                REGEXP_REPLACE(TRANSLATE(TRANSLATE(LOWER(COALESCE(l.title_ps, '')), 'أإآٱىیۍېؤۀەک٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹ئ', 'ااااييييوههك01234567890123456789ي'), '_ـءًٌٍَُِّْٰٕٖٜٟٓٔٗ٘ٙٚٛٝٞۖۗۘۙۚۛۜ۝۞ۣ۟۠ۡۢۤۥۦۧۨ۩۪ۭ۫۬.‌‍', ''), 'ي+', 'ي', 'g'),
                REGEXP_REPLACE(TRANSLATE(TRANSLATE(LOWER(COALESCE(l.title_dr, '')), 'أإآٱىیۍېؤۀەک٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹ئ', 'ااااييييوههك01234567890123456789ي'), '_ـءًٌٍَُِّْٰٕٖٜٟٓٔٗ٘ٙٚٛٝٞۖۗۘۙۚۛۜ۝۞ۣ۟۠ۡۢۤۥۦۧۨ۩۪ۭ۫۬.‌‍', ''), 'ي+', 'ي', 'g')
            ] AS titles
            FROM laws l
            WHERE l.is_public = true
          AND (:type IS NULL OR l.type = :type)
          AND (:status IS NULL OR l.status = :status)
        )
        SELECT l.*
        FROM laws l
        JOIN candidates c ON c.id = l.id
        WHERE EXISTS (
            SELECT 1 FROM unnest(c.titles) AS heading(value)
            WHERE NOT EXISTS (
                SELECT 1 FROM search_words sw
                WHERE POSITION(sw.word IN heading.value) = 0
            )
        )
        ORDER BY l.publish_date DESC NULLS LAST, l.id DESC
        """, nativeQuery = true)
    List<Law> searchPublicByTitleCandidate(@Param("title") String title,
                                           @Param("type") String type,
                                           @Param("status") String status);

    @Query("""
        SELECT l FROM Law l
        WHERE (l.titleEng = :title OR l.titlePs = :title OR l.titleDr = :title)
          AND (:type IS NULL OR l.type = :type)
        """)
    List<Law> findByExactTitleFlexible(@Param("title") String title,
                                       @Param("type") LawType type);

    @Query("SELECT l FROM Law l WHERE l.isPublic = true")
    Page<Law> findAllPublic(Pageable pageable);

    @Query("""
        SELECT l FROM Law l
        WHERE l.isPublic = true
          AND (:type IS NULL OR l.type = :type)
          AND (:status IS NULL OR l.status = :status)
        """)
    Page<Law> findAllPublicByTypeAndStatus(@Param("type") LawType type,
                                           @Param("status") com.mcit.enums.Status status,
                                           Pageable pageable);
    
    // ✅ CORRECT - Using Spring's Pageable
    @Query("SELECT l FROM Law l WHERE l.isPublic = true AND l.type = :type")
    Page<Law> findAllPublicByType(@Param("type") LawType type, Pageable pageable);
    
    // For public search by title
    @Query("""
        SELECT l FROM Law l
        WHERE l.isPublic = true AND (
            LOWER(l.titleEng) LIKE LOWER(CONCAT('%', :title, '%')) OR
            LOWER(l.titlePs) LIKE LOWER(CONCAT('%', :title, '%')) OR
            LOWER(l.titleDr) LIKE LOWER(CONCAT('%', :title, '%'))
        )
        AND (:type IS NULL OR l.type = :type)
    """)
    List<Law> searchPublicByTitle(@Param("title") String title, @Param("type") LawType type);



    // public search by sequence number


@Query("""
SELECT l FROM Law l
WHERE l.sequenceNumber = :sequenceNumber
AND (:type IS NULL OR l.type = :type)
AND (:status IS NULL OR l.status = :status)
""")
List<Law> searchPublicBySequenceNumber(
    @Param("sequenceNumber") Long sequenceNumber,
    @Param("type") LawType type,
    @Param("status") com.mcit.enums.Status status
);
    /* ===============================
       Reporting / Statistics
       =============================== */
    @Query("SELECT l.status, COUNT(l) FROM Law l GROUP BY l.status")
    List<Object[]> countLawsByStatus();

    @Query("SELECT l.type, l.status, COUNT(l) FROM Law l GROUP BY l.type, l.status")
    List<Object[]> countByTypeAndStatus();

    @Query("SELECT l.type, COUNT(l) FROM Law l GROUP BY l.type")
    List<Object[]> countLawsByType();

    // Count laws by type for a year string (like '1448' or '2025')
    @Query("SELECT l.type, COUNT(l) FROM Law l " +
            "WHERE l.publishDate LIKE CONCAT(:year, '%') " +
            "GROUP BY l.type")
    List<Object[]> countLawsByTypeForYear(@Param("year") String year);

    // Count laws by type for a year and month string (like '1448-09')
    @Query("SELECT l.type, COUNT(l) FROM Law l " +
            "WHERE l.publishDate LIKE CONCAT(:yearMonth, '%') " +
            "GROUP BY l.type")
    List<Object[]> countLawsByTypeForYearAndMonth(@Param("yearMonth") String yearMonth);

    // Count laws by type for a quarter using string-based filtering (must be handled in Java)
    default List<Object[]> countByYearAndQuarter(String year, int quarter) {
        // Pull all laws of that year
        List<Law> laws = findAllByPublishDateStartingWith(year);
        // Filter by quarter in Java
        int startMonth = (quarter - 1) * 3 + 1;
        int endMonth = startMonth + 2;

        // Map type -> count
        Map<String, Long> map = laws.stream()
                .filter(law -> {
                    try {
                        String[] parts = law.getPublishDate().split("-");
                        int month = Integer.parseInt(parts[1]);
                        return month >= startMonth && month <= endMonth;
                    } catch (Exception e) {
                        return false; // skip malformed dates
                    }
                })
                .collect(Collectors.groupingBy(law -> law.getType().name(), Collectors.counting()));

        // Convert to Object[] list
        List<Object[]> result = map.entrySet().stream()
                .map(e -> new Object[]{LawType.valueOf(e.getKey()), e.getValue()})
                .toList();

        return result;
    }

    // Helper method
    List<Law> findAllByPublishDateStartingWith(String prefix);

    // Derived search by year+month string
    default List<Law> findByTypeAndYearAndMonth(String type, String yearMonth) {
        return findAllByTypeAndPublishDateStartingWith(type, yearMonth);
    }

    List<Law> findAllByTypeAndPublishDateStartingWith(String type, String yearMonth);

    default long countByTypeAndYearAndMonth(String type, String yearMonth) {
        return findAllByTypeAndPublishDateStartingWith(type, yearMonth).size();
    }

    @Query(value = """
    SELECT l.type, COUNT(*)
    FROM laws l
    WHERE EXTRACT(YEAR FROM TO_DATE(l.publish_date, 'YYYY-MM-DD')) = :year
    GROUP BY l.type
""", nativeQuery = true)
    List<Object[]> countByTypeAndYear(@Param("year") int year);


    @Query(value = """
    SELECT l.type, l.status, COUNT(*)
    FROM laws l
    WHERE EXTRACT(YEAR FROM TO_DATE(l.publish_date, 'YYYY-MM-DD')) = :year
      AND EXTRACT(MONTH FROM TO_DATE(l.publish_date, 'YYYY-MM-DD')) = :month
    GROUP BY l.type, l.status
""", nativeQuery = true)
    List<Object[]> countByTypeStatusYearMonth(
            @Param("year") int year,
            @Param("month") int month
    );

    // Count by Type for given year/month
    @Query("""
           SELECT l.type, COUNT(l)
           FROM Law l
           WHERE (:month IS NULL OR FUNCTION('MONTH', l.publishDate) = :month)
             AND FUNCTION('YEAR', l.publishDate) = :year
           GROUP BY l.type
           """)
    List<Object[]> countByTypeAndDate(@Param("year") int year, @Param("month") Integer month);

    // Count by Status for given year/month
    @Query("""
           SELECT l.status, COUNT(l)
           FROM Law l
           WHERE (:month IS NULL OR FUNCTION('MONTH', l.publishDate) = :month)
             AND FUNCTION('YEAR', l.publishDate) = :year
           GROUP BY l.status
           """)
    List<Object[]> countByStatusAndDate(@Param("year") int year, @Param("month") Integer month);

    // Count by Type + Status for given year/month
    @Query("""
           SELECT l.type, l.status, COUNT(l)
           FROM Law l
           WHERE (:month IS NULL OR FUNCTION('MONTH', l.publishDate) = :month)
             AND FUNCTION('YEAR', l.publishDate) = :year
           GROUP BY l.type, l.status
           """)
    List<Object[]> countByTypeAndStatusAndDate(@Param("year") int year, @Param("month") Integer month);


    



}
