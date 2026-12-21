package com.cartmate.cartmate.boundedContext.paymentService.config;

import com.cartmate.cartmate.boundedContext.paymentService.payment.exception.PaymentErrorCode;
import com.cartmate.cartmate.global.exception.ServiceException;
import com.cartmate.cartmate.global.rsData.RsData;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 같은 지갑에 요청이 동시에 들어와 생기는 충돌을 500 대신 409(PAYMENT_CONFLICT)로 돌려준다.
 *
 * <p>ConcurrencyFailureException 하나로 두 경우를 잡는다.
 * <ul>
 *   <li>낙관적 락 실패(OptimisticLockingFailureException): 엔티티 @Version이 먼저 커밋한 요청 때문에 맞지 않음
 *       (예: 같은 결제 · 같은 홀딩을 동시에 환불, 정산 입금과 결제가 같은 지갑에 겹침)</li>
 *   <li>데드락(CannotAcquireLockException): MySQL이 서로 기다리는 두 트랜잭션 중 하나를 실패시킴</li>
 * </ul>
 * 두 경우 모두 트랜잭션 전체가 롤백되어 잔액은 그대로다. 그래서 "확실한 실패"이고 다시 시도하면 된다.
 *
 * <p>같은 지갑 결제 차감 · 환불끼리의 충돌은 2026-12에 없앴다: 잔액을 조건부 UPDATE로 홀딩 · 거래 내역 INSERT보다 먼저 바꿔
 * 같은 지갑 요청이 지갑 행 락에서 줄을 선다(WalletPaymentUseCase). 이 처리는 그 밖의 충돌을 위해 남겨 둔다.
 */
@Slf4j
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PaymentConflictExceptionHandler {

    @ExceptionHandler(ConcurrencyFailureException.class)
    public ResponseEntity<RsData<Void>> handle(ConcurrencyFailureException e) {
        log.atWarn().addKeyValue("event", "payment.conflict")
                .addKeyValue("exception", e.getClass().getSimpleName())
                .setCause(e)
                .log("같은 지갑 요청 충돌로 롤백, 409로 응답");
        RsData<Void> rsData = new ServiceException(PaymentErrorCode.PAYMENT_CONFLICT).getRsData();
        return ResponseEntity.status(rsData.getStatusCode()).body(rsData);
    }
}
