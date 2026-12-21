package com.cartmate.cartmate.boundedContext.paymentService.payment.app;

import com.cartmate.cartmate.boundedContext.paymentService.payment.domain.Payment;
import com.cartmate.cartmate.boundedContext.paymentService.payment.domain.PaymentType;
import com.cartmate.cartmate.boundedContext.paymentService.payment.out.PaymentRefundRepository;
import com.cartmate.cartmate.boundedContext.paymentService.payment.out.PaymentRepository;
import com.cartmate.cartmate.boundedContext.paymentService.payment.out.WalletFacadePaymentWalletClient;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.app.LedgerRecorder;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.app.WalletChargeUseCase;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.app.WalletCreateUseCase;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.app.WalletEnsureUseCase;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.app.WalletFacade;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.app.WalletPaymentUseCase;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.app.WalletQueryUseCase;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.app.WalletSettlementUseCase;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.app.WalletWithdrawQueryUseCase;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.app.WalletWithdrawUseCase;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.domain.Wallet;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.out.HoldingRepository;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.out.WalletRepository;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.out.WalletTransactionRepository;
import com.cartmate.cartmate.shared.wallet.WalletPurchaseType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// 결제 · 지갑을 한 트랜잭션으로 묶은 환불: 결제 여러 건을 한 번에 환불할 때 결제마다 환불액 · 지갑 잔액이 모두 반영되는지.
// 지갑 잔액 UPDATE가 영속성 컨텍스트를 비우면 앞서 읽은 결제들이 분리돼 환불액이 저장되지 않는다 (그것을 막는 테스트)
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({PaymentFacade.class, PaymentRefundUseCase.class, WalletFacadePaymentWalletClient.class,
        WalletFacade.class, WalletPaymentUseCase.class, LedgerRecorder.class, PaymentWalletRefundFlowTest.Auditing.class})
class PaymentWalletRefundFlowTest {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @TestConfiguration
    @EnableJpaAuditing
    static class Auditing {
    }

    // 이 테스트와 상관없는 의존성
    @MockitoBean PaymentChargeUseCase paymentChargeUseCase;
    @MockitoBean WalletCreateUseCase walletCreateUseCase;
    @MockitoBean WalletEnsureUseCase walletEnsureUseCase;
    @MockitoBean WalletQueryUseCase walletQueryUseCase;
    @MockitoBean WalletChargeUseCase walletChargeUseCase;
    @MockitoBean WalletSettlementUseCase walletSettlementUseCase;
    @MockitoBean WalletWithdrawUseCase walletWithdrawUseCase;
    @MockitoBean WalletWithdrawQueryUseCase walletWithdrawQueryUseCase;

    @Autowired PaymentFacade paymentFacade;
    @Autowired WalletFacade walletFacade;
    @Autowired PaymentRepository paymentRepository;
    @Autowired PaymentRefundRepository paymentRefundRepository;
    @Autowired WalletRepository walletRepository;
    @Autowired WalletTransactionRepository walletTransactionRepository;
    @Autowired HoldingRepository holdingRepository;

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 2, 10, 0);
    private static final Long SHARED_ORDER_ID = 700L;

    @AfterEach
    void clean() {
        walletTransactionRepository.deleteAllInBatch();
        holdingRepository.deleteAllInBatch();
        walletRepository.deleteAllInBatch();
        paymentRefundRepository.deleteAllInBatch();
        paymentRepository.deleteAllInBatch();
    }

    @Test
    void 공동_주문이_취소되면_결제한_사람마다_환불액과_지갑_잔액이_모두_반영된다() {
        List<Long> walletIds = new ArrayList<>();
        List<Long> paymentIds = new ArrayList<>();
        for (long member = 1; member <= 3; member++) {
            Long walletId = walletWithBalance(member, 10_000L);
            Payment payment = paymentRepository.save(
                    Payment.pay(SHARED_ORDER_ID, member, walletId, 4_000L, PaymentType.SHARED_GROUP));
            walletFacade.use(walletId, 4_000L, payment.getId(), SHARED_ORDER_ID, WalletPurchaseType.SHARED_GROUP, NOW);
            walletIds.add(walletId);
            paymentIds.add(payment.getId());
        }

        int refunded = paymentFacade.refundCanceledSharedGroupOrder(SHARED_ORDER_ID, "무산", List.of());

        assertThat(refunded).isEqualTo(3);
        for (Long paymentId : paymentIds) {
            assertThat(paymentRepository.findById(paymentId).orElseThrow().getRefundedAmount())
                    .as("결제 %d의 환불액", paymentId).isEqualTo(4_000L);
        }
        for (Long walletId : walletIds) {
            Wallet wallet = walletRepository.findById(walletId).orElseThrow();
            assertThat(wallet.getBalance()).isEqualTo(10_000L);
            Long lastBalanceAfter = walletTransactionRepository.findAll().stream()
                    .filter(t -> t.getWallet().getId().equals(walletId))
                    .reduce((a, b) -> b.getId() > a.getId() ? b : a).orElseThrow().getBalanceAfter();
            assertThat(lastBalanceAfter).isEqualTo(wallet.getBalance());
        }
    }

    private Long walletWithBalance(Long memberId, Long balance) {
        Wallet wallet = Wallet.createWallet(memberId);
        wallet.charge(balance);
        return walletRepository.save(wallet).getId();
    }
}
