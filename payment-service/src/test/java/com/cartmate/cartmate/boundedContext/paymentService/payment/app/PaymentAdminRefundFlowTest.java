package com.cartmate.cartmate.boundedContext.paymentService.payment.app;

import com.cartmate.cartmate.boundedContext.paymentService.payment.domain.Payment;
import com.cartmate.cartmate.boundedContext.paymentService.payment.domain.PaymentType;
import com.cartmate.cartmate.boundedContext.paymentService.payment.exception.PaymentErrorCode;
import com.cartmate.cartmate.boundedContext.paymentService.payment.out.PaymentRefundRepository;
import com.cartmate.cartmate.boundedContext.paymentService.payment.out.PaymentRepository;
import com.cartmate.cartmate.boundedContext.paymentService.payment.out.PaymentWalletClient;
import com.cartmate.cartmate.global.exception.ServiceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

// 관리자 수동 환불 멱등: 같은 요청 키는 몇 번 · 동시에 와도 환불 1건 (환불 키 UNIQUE는 실제 MySQL로 확인)
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 실제 커밋으로 별도 트랜잭션 · 동시성을 확인한다
@Import({PaymentFacade.class, PaymentRefundUseCase.class, PaymentAdminRefundFlowTest.Auditing.class})
class PaymentAdminRefundFlowTest {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @TestConfiguration
    @EnableJpaAuditing
    static class Auditing {
    }

    @MockitoBean PaymentWalletClient paymentWalletClient;
    @MockitoBean PaymentChargeUseCase paymentChargeUseCase;

    @Autowired PaymentFacade paymentFacade;
    @Autowired PaymentRepository paymentRepository;
    @Autowired PaymentRefundRepository paymentRefundRepository;

    private static final Long ADMIN = 99L;

    @AfterEach
    void clean() {
        paymentRefundRepository.deleteAllInBatch();
        paymentRepository.deleteAllInBatch();
    }

    @Test
    void 같은_요청_키로_동시에_여러_번_와도_환불은_한_번이다() throws Exception {
        Long paymentId = paid(1L, 10_000L);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(5);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    paymentFacade.refundByAdmin(ADMIN, paymentId, 3_000L, "두 번 클릭", "click-key");
                } catch (ServiceException e) {
                    // 동시에 들어온 나머지: 환불 키 UNIQUE에 걸림 → 409 처리 중
                    assertThat(e.getRsData().getResultCode())
                            .isEqualTo(PaymentErrorCode.PAYMENT_REFUND_IN_PROGRESS.resultCode());
                } catch (ConcurrencyFailureException e) {
                    // 또는 결제 @Version 충돌 → 409 PAYMENT_CONFLICT (PaymentConflictExceptionHandler)
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> future : futures) {
            future.get();
        }
        pool.shutdownNow();
        assertThat(paymentRefundRepository.count()).isEqualTo(1); // 동시 요청 중 하나만 환불

        // 끝난 뒤 같은 키로 다시 오면(재시도) 새로 환불하지 않고 성공
        paymentFacade.refundByAdmin(ADMIN, paymentId, 3_000L, "재시도", "click-key");

        assertThat(paymentRefundRepository.count()).isEqualTo(1);
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getRefundedAmount()).isEqualTo(3_000L);
        verify(paymentWalletClient, times(1)).refund(any(), eq(3_000L), eq(paymentId), any(), anyLong());
    }

    @Test
    void 다른_요청_키면_같은_결제를_나눠_환불할_수_있다() {
        Long paymentId = paid(2L, 10_000L);

        paymentFacade.refundByAdmin(ADMIN, paymentId, 3_000L, null, "first");
        paymentFacade.refundByAdmin(ADMIN, paymentId, 2_000L, null, "second");

        assertThat(paymentRefundRepository.count()).isEqualTo(2);
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getRefundedAmount()).isEqualTo(5_000L);
    }

    @Test
    void 같은_요청_키인데_금액이_다르면_거절한다() {
        Long paymentId = paid(3L, 10_000L);
        paymentFacade.refundByAdmin(ADMIN, paymentId, 3_000L, null, "reused");

        assertThatThrownBy(() -> paymentFacade.refundByAdmin(ADMIN, paymentId, 4_000L, null, "reused"))
                .isInstanceOf(ServiceException.class)
                .extracting(e -> ((ServiceException) e).getRsData().getResultCode())
                .isEqualTo(PaymentErrorCode.PAYMENT_REFUND_IDEMPOTENCY_CONFLICT.resultCode());
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getRefundedAmount()).isEqualTo(3_000L);
    }

    @Test
    void 요청_키가_없으면_거절한다() {
        Long paymentId = paid(4L, 10_000L);

        assertThatThrownBy(() -> paymentFacade.refundByAdmin(ADMIN, paymentId, 3_000L, null, " "))
                .isInstanceOf(ServiceException.class)
                .extracting(e -> ((ServiceException) e).getRsData().getResultCode())
                .isEqualTo(PaymentErrorCode.PAYMENT_REFUND_IDEMPOTENCY_KEY_REQUIRED.resultCode());
        assertThat(paymentRefundRepository.count()).isZero();
    }

    private Long paid(Long memberId, Long amount) {
        return paymentRepository.save(Payment.pay(100L + memberId, memberId, memberId, amount, PaymentType.INDIVIDUAL_GROUP))
                .getId();
    }
}
