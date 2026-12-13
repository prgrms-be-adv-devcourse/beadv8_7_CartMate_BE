package com.cartmate.cartmate.boundedContext.paymentService.wallet.app;

import com.cartmate.cartmate.boundedContext.paymentService.wallet.domain.Wallet;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.domain.WalletTransaction;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.exception.WalletErrorCode;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.out.HoldingRepository;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.out.WalletRepository;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.out.WalletTransactionRepository;
import com.cartmate.cartmate.global.exception.ServiceException;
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
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 지갑 결제 차감 · 환불: 같은 지갑에 동시에 와도 충돌(데드락 · 낙관적 락) 없이 잔액만큼 정확히 성공, 원장의 거래 후 잔액이 맞음.
// 홀딩 · 거래 내역은 지갑 외래 키가 있어 실제 MySQL로 확인한다 (외래 키 공유 락 데드락은 H2에서 재현되지 않음)
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "custom.wallet.withdraw.account-encryption-key=Y2FydG1hdGUtbG9jYWwtd2FsbGV0LWFjY3Qta2V5ISE="
})
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 실제 커밋으로 별도 트랜잭션 · 동시성을 확인한다
@Import({WalletFacade.class, WalletPaymentUseCase.class, LedgerRecorder.class, WalletPaymentFlowTest.Auditing.class})
class WalletPaymentFlowTest {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @TestConfiguration
    @EnableJpaAuditing
    static class Auditing {
    }

    // 이 테스트와 상관없는 WalletFacade 의존성
    @MockitoBean WalletCreateUseCase walletCreateUseCase;
    @MockitoBean WalletEnsureUseCase walletEnsureUseCase;
    @MockitoBean WalletQueryUseCase walletQueryUseCase;
    @MockitoBean WalletChargeUseCase walletChargeUseCase;
    @MockitoBean WalletSettlementUseCase walletSettlementUseCase;
    @MockitoBean WalletWithdrawUseCase walletWithdrawUseCase;
    @MockitoBean WalletWithdrawQueryUseCase walletWithdrawQueryUseCase;

    @Autowired WalletFacade walletFacade;
    @Autowired WalletRepository walletRepository;
    @Autowired WalletTransactionRepository walletTransactionRepository;
    @Autowired HoldingRepository holdingRepository;

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 2, 10, 0);
    private static final WalletPurchaseType TYPE = WalletPurchaseType.INDIVIDUAL_GROUP;

    @AfterEach
    void clean() {
        walletTransactionRepository.deleteAllInBatch();
        holdingRepository.deleteAllInBatch();
        walletRepository.deleteAllInBatch();
    }

    @Test
    void 같은_지갑에_동시에_결제가_몰려도_잔액만큼_정확히_성공하고_나머지는_잔액_부족이다() throws Exception {
        Long walletId = walletWithBalance(1L, 10_000L);

        List<String> results = concurrently(30, i -> () -> {
            try {
                walletFacade.use(walletId, 1_000L, 1_000L + i, 5_000L + i, TYPE, NOW);
                return "OK";
            } catch (ServiceException e) {
                return e.getRsData().getResultCode(); // 잔액 부족 말고 다른 실패가 섞이면 안 된다
            } catch (RuntimeException e) {
                return e.getClass().getSimpleName(); // 데드락 · 낙관적 락 실패
            }
        });

        assertThat(results).filteredOn("OK"::equals).hasSize(10);
        assertThat(results).filteredOn(r -> !"OK".equals(r))
                .containsOnly(WalletErrorCode.WALLET_INSUFFICIENT_BALANCE.resultCode());
        assertThat(balance(walletId)).isZero();
        assertLedgerMatchesBalance(walletId);
    }

    @Test
    void 같은_지갑에_결제와_환불이_동시에_와도_충돌_없이_모두_반영된다() throws Exception {
        Long walletId = walletWithBalance(2L, 20_000L);
        for (int i = 0; i < 10; i++) {
            walletFacade.use(walletId, 1_000L, 100L + i, 200L + i, TYPE, NOW); // 환불할 결제 10건
        }

        List<String> results = concurrently(20, i -> () -> {
            try {
                if (i < 10) {
                    walletFacade.refund(walletId, 1_000L, 100L + i, 200L + i, 900L + i, NOW);
                } else {
                    walletFacade.use(walletId, 1_000L, 300L + i, 400L + i, TYPE, NOW);
                }
                return "OK";
            } catch (RuntimeException e) {
                return e.getClass().getSimpleName();
            }
        });

        assertThat(results).containsOnly("OK");
        assertThat(balance(walletId)).isEqualTo(20_000L - 10_000L + 10_000L - 10_000L);
        assertLedgerMatchesBalance(walletId);
    }

    @Test
    void 홀딩이_환불을_거절하면_늘린_잔액도_되돌아간다() {
        Long walletId = walletWithBalance(3L, 5_000L);
        walletFacade.use(walletId, 2_000L, 10L, 20L, TYPE, NOW);

        assertThatThrownBy(() -> walletFacade.refund(walletId, 3_000L, 10L, 20L, 30L, NOW))
                .isInstanceOf(ServiceException.class)
                .extracting(e -> ((ServiceException) e).getRsData().getResultCode())
                .isEqualTo(WalletErrorCode.WALLET_HOLDING_REFUND_EXCEEDED.resultCode());

        assertThat(balance(walletId)).isEqualTo(3_000L);
        assertLedgerMatchesBalance(walletId);
    }

    @Test
    void 같은_결제_ID로_다시_오면_한_번만_차감한다() {
        Long walletId = walletWithBalance(4L, 5_000L);

        walletFacade.use(walletId, 2_000L, 11L, 21L, TYPE, NOW);
        walletFacade.use(walletId, 2_000L, 11L, 21L, TYPE, NOW);

        assertThat(balance(walletId)).isEqualTo(3_000L);
    }

    // 원장의 마지막 거래 후 잔액 = 지갑 잔액, 거래 후 잔액끼리 겹치지 않음 (다시 읽은 잔액으로 기록했는지)
    private void assertLedgerMatchesBalance(Long walletId) {
        List<WalletTransaction> ledger = walletTransactionRepository.findAll().stream()
                .filter(t -> t.getWallet().getId().equals(walletId))
                .sorted(Comparator.comparing(WalletTransaction::getId))
                .toList();
        assertThat(ledger.getLast().getBalanceAfter()).isEqualTo(balance(walletId));
        for (int i = 1; i < ledger.size(); i++) {
            WalletTransaction prev = ledger.get(i - 1);
            WalletTransaction cur = ledger.get(i);
            long delta = cur.getBalanceAfter() - prev.getBalanceAfter();
            assertThat(Math.abs(delta)).as("거래 %d의 거래 후 잔액", cur.getId()).isEqualTo(cur.getAmount());
        }
    }

    private Long walletWithBalance(Long memberId, Long balance) {
        Wallet wallet = Wallet.createWallet(memberId);
        wallet.charge(balance);
        return walletRepository.save(wallet).getId();
    }

    private long balance(Long walletId) {
        return walletRepository.findById(walletId).orElseThrow().getBalance();
    }

    private interface TaskFactory {
        Callable<String> create(int index);
    }

    private static List<String> concurrently(int threads, TaskFactory factory) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<String>> futures = IntStream.range(0, threads)
                    .mapToObj(i -> pool.submit(() -> {
                        start.await();
                        return factory.create(i).call();
                    }))
                    .toList();
            start.countDown();
            List<String> results = new ArrayList<>();
            for (Future<String> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
