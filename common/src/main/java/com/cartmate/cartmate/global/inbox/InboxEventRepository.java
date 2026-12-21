package com.cartmate.cartmate.global.inbox;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface InboxEventRepository extends JpaRepository<InboxEvent, Long> {

    List<InboxEvent> findByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
            InboxEventStatus status, LocalDateTime now, Limit limit);

    // 대기 지표(InboxBacklogMetrics)용. 둘 다 (status, id) 인덱스만 탄다: 건수는 NEW 구간만 세고, 가장 오래된 건은 NEW 첫 행 하나
    long countByStatus(InboxEventStatus status);

    Optional<ReceivedAt> findFirstByStatusOrderByIdAsc(InboxEventStatus status);

    interface ReceivedAt {
        LocalDateTime getReceivedAt();
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from InboxEvent e where e.id = :id")
    Optional<InboxEvent> findByIdForUpdate(@Param("id") Long id);
}
