package com.cartmate.cartmate.boundedContext.paymentService.payment.out;

import com.cartmate.cartmate.boundedContext.paymentService.payment.domain.PaymentRefund;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;


public interface PaymentRefundRepository extends JpaRepository<PaymentRefund, Long> {
    boolean existsByRefundKey(String refundKey);

    Optional<PaymentRefund> findByRefundKey(String refundKey);

}