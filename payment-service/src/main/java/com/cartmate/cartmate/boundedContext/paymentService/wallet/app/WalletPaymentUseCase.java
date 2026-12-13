package com.cartmate.cartmate.boundedContext.paymentService.wallet.app;

import com.cartmate.cartmate.boundedContext.paymentService.wallet.domain.*;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.exception.WalletErrorCode;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.out.HoldingRepository;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.out.HoldingSettlementRepository;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.out.WalletRepository;
import com.cartmate.cartmate.boundedContext.paymentService.wallet.out.WalletTransactionRepository;
import com.cartmate.cartmate.global.exception.ServiceException;
import com.cartmate.cartmate.shared.wallet.WalletPurchaseType;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class WalletPaymentUseCase {

    private final WalletRepository walletRepository;
    private final WalletTransactionRepository walletTransactionRepository;
    private final HoldingRepository holdingRepository;
    private final HoldingSettlementRepository holdingSettlementRepository;
    private final LedgerRecorder ledgerRecorder;
    private final EntityManager entityManager;

    // 지갑 잔액을 차감하고 홀딩 · 사용 거래 내역을 저장한다.
    // 잔액은 조건부 UPDATE(잔액 >= 금액일 때만)로 뺀다. 이 UPDATE를 홀딩 · 거래 내역 INSERT보다 먼저 해서 지갑 행 배타 락을 먼저 잡는다.
    // INSERT를 먼저 하면 외래 키 검사가 지갑 행에 공유 락을 잡고, 같은 지갑 요청끼리 서로의 공유 락 때문에 UPDATE를 못 해 데드락이 난다.
    // 엔티티 수정(@Version)이 아니라 같은 지갑 요청은 행 락에서 줄을 서고, 낙관적 락 실패도 없다
    public void use(Long walletId, Long amount, Long paymentId, Long orderId, WalletPurchaseType purchaseType,
                    LocalDateTime now) {
        validatePaymentRequest(walletId, amount, paymentId, orderId);

        Optional<WalletTransaction> existing = walletTransactionRepository.findByTypeAndOrderIdAndReferenceIdAndReferenceType(
                WalletTransactionType.USE, orderId, paymentId, ReferenceType.PAYMENT
        );

        if (existing.isPresent()) {
            WalletTransaction transaction = existing.get();

            if (!transaction.getWallet().getId().equals(walletId)) {
                throw new ServiceException(WalletErrorCode.WALLET_ACCESS_DENIED);
            }

            if (!transaction.getAmount().equals(amount)) {
                throw new ServiceException(WalletErrorCode.WALLET_TRANSACTION_AMOUNT_MISMATCH);
            }

            return;
        }

        if (walletRepository.deductForPayment(walletId, amount, now) == 0) {
            if (!walletRepository.existsById(walletId)) {
                throw new ServiceException(WalletErrorCode.WALLET_NOT_FOUND);
            }
            throw new ServiceException(WalletErrorCode.WALLET_INSUFFICIENT_BALANCE);
        }

        Wallet wallet = reloadWallet(walletId); // 차감 뒤 잔액 (원장의 거래 후 잔액)

        Holding holding = Holding.create(
                wallet, orderId, purchaseType, amount, paymentId
        );

        holdingRepository.save(holding);

        ledgerRecorder.record(
                wallet, WalletTransactionType.USE, orderId,
                paymentId, ReferenceType.PAYMENT, null, amount);
    }

    // 결제 취소 금액을 지갑에 복구하고 환불 거래 내역을 저장한다. 같은 결제에 대해 refundId 단위로 여러 번 부분 환불할 수 있다.
    // 차감과 같은 이유로 잔액은 조건부 UPDATE로 먼저 늘리고(지갑 행 락 먼저), 홀딩 환불 누적 · 거래 내역은 그 뒤에 한다.
    // 홀딩이 환불을 거절하면(이미 닫힘, 남은 금액 초과) 예외로 트랜잭션 전체가 롤백되어 늘린 잔액도 되돌아간다
    public void refund(Long walletId, Long amount, Long paymentId, Long orderId, Long refundId, LocalDateTime now) {
        validatePaymentRequest(walletId, amount, paymentId, orderId);

        if (refundId == null) {
            throw new ServiceException(WalletErrorCode.WALLET_REFUND_ID_REQUIRED);
        }

        Optional<WalletTransaction> existing = walletTransactionRepository.findByTypeAndOrderIdAndReferenceIdAndReferenceType(
                WalletTransactionType.REFUND, orderId, refundId, ReferenceType.REFUND
        );

        if (existing.isPresent()) {
            WalletTransaction transaction = existing.get();

            if (!transaction.getWallet().getId().equals(walletId)) {
                throw new ServiceException(WalletErrorCode.WALLET_ACCESS_DENIED);
            }

            if (!transaction.getAmount().equals(amount)) {
                throw new ServiceException(WalletErrorCode.WALLET_TRANSACTION_AMOUNT_MISMATCH);
            }

            return;
        }

        Holding holding = findOwnedHolding(walletId, orderId, paymentId);

        if (walletRepository.restoreForRefund(walletId, amount, now) == 0) {
            throw new ServiceException(WalletErrorCode.WALLET_NOT_FOUND);
        }

        holding.addRefund(amount, holdingSettlementRepository.sumAmountByHoldingId(holding.getId()));
        Wallet wallet = reloadWallet(walletId); // 늘린 뒤 잔액 (원장의 거래 후 잔액)

        ledgerRecorder.record(
                wallet, WalletTransactionType.REFUND, orderId,
                refundId, ReferenceType.REFUND, null, amount);
    }

    private Holding findOwnedHolding(Long walletId, Long orderId, Long paymentId) {
        Holding holding = holdingRepository.findByOrderIdAndPaymentId(orderId, paymentId)
                .orElseThrow(() -> new ServiceException(WalletErrorCode.WALLET_HOLDING_NOT_FOUND));

        if (!holding.getWallet().getId().equals(walletId)) {
            throw new ServiceException(WalletErrorCode.WALLET_ACCESS_DENIED);
        }
        return holding;
    }

    // 조건부 UPDATE 뒤 지갑을 DB 값으로 다시 읽는다. 같은 트랜잭션에서 지갑을 먼저 읽어 뒀으면(결제가 지갑 ID를 찾을 때 등)
    // findById는 UPDATE 전 값을 그대로 돌려주므로 refresh한다. 엔티티를 고쳐 저장하지 않는다 (잔액은 UPDATE로만 바꾼다)
    private Wallet reloadWallet(Long walletId) {
        Wallet wallet = walletRepository.findById(walletId)
                .orElseThrow(() -> new ServiceException(WalletErrorCode.WALLET_NOT_FOUND));
        entityManager.refresh(wallet);
        return wallet;
    }

    private void validatePaymentRequest(
            Long walletId, Long amount, Long paymentId, Long orderId
    ) {
        if (walletId == null) {
            throw new ServiceException(WalletErrorCode.WALLET_ID_REQUIRED);
        }

        if (amount == null || amount <= 0) {
            throw new ServiceException(WalletErrorCode.WALLET_INVALID_AMOUNT);
        }

        if (paymentId == null) {
            throw new ServiceException(WalletErrorCode.WALLET_PAYMENT_ID_REQUIRED);
        }

        if (orderId == null) {
            throw new ServiceException(WalletErrorCode.WALLET_ORDER_ID_REQUIRED);
        }
    }
}
