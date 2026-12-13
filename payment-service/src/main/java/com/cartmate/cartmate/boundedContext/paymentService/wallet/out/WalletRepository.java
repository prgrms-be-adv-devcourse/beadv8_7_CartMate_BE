package com.cartmate.cartmate.boundedContext.paymentService.wallet.out;

import com.cartmate.cartmate.boundedContext.paymentService.wallet.domain.Wallet;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Optional;

public interface WalletRepository extends JpaRepository<Wallet, Long> {

    Optional<Wallet> findByMemberId(Long memberId);

    boolean existsByMemberId(Long MemberId);

    // 잔액이 충분할 때만 뺀다 (동시에 와도 음수가 되지 않음). version도 올려 엔티티로 고치는 다른 처리와 충돌을 알린다
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Wallet w set w.balance = w.balance - :amount, w.version = w.version + 1, w.updatedAt = :now
            where w.id = :id and w.balance >= :amount
            """)
    int decreaseBalance(@Param("id") Long id, @Param("amount") Long amount, @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Wallet w set w.balance = w.balance + :amount, w.version = w.version + 1, w.updatedAt = :now
            where w.id = :id
            """)
    int increaseBalance(@Param("id") Long id, @Param("amount") Long amount, @Param("now") LocalDateTime now);

    // 결제 차감 · 환불용 (WalletPaymentUseCase). 위 두 메서드와 같은 UPDATE지만 영속성 컨텍스트를 비우지 않는다:
    // 결제 · 환불 트랜잭션에 참여하므로 비우면 결제 모듈이 먼저 읽어 둔 엔티티(여러 결제를 차례로 환불하는 루프 등)가 분리돼 변경이 저장되지 않는다.
    // 그래서 UPDATE 뒤 지갑 잔액은 호출하는 쪽이 지갑만 다시 읽어(refresh) 맞춘다
    @Modifying(flushAutomatically = true)
    @Query("""
            update Wallet w set w.balance = w.balance - :amount, w.version = w.version + 1, w.updatedAt = :now
            where w.id = :id and w.balance >= :amount
            """)
    int deductForPayment(@Param("id") Long id, @Param("amount") Long amount, @Param("now") LocalDateTime now);

    @Modifying(flushAutomatically = true)
    @Query("""
            update Wallet w set w.balance = w.balance + :amount, w.version = w.version + 1, w.updatedAt = :now
            where w.id = :id
            """)
    int restoreForRefund(@Param("id") Long id, @Param("amount") Long amount, @Param("now") LocalDateTime now);
}
