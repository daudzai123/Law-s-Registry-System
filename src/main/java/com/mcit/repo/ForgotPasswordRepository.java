package com.mcit.repo;

import com.mcit.entity.ForgotPassword;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ForgotPasswordRepository extends JpaRepository<ForgotPassword, Long> {
    // Include v1 attempts and deliveries in the rolling limits during the transition.
    @org.springframework.data.jpa.repository.Query("""
            select f from ForgotPassword f where f.user.id = ?1 and f.createdDate > ?2
            and (f.otpCode like 'v1:%' or f.otpCode like 'v2:%') order by f.id desc
            """)
    List<ForgotPassword> recentChallenges(long userId, LocalDateTime since);
}
