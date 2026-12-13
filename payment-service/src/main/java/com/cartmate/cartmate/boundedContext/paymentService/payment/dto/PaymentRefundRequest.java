package com.cartmate.cartmate.boundedContext.paymentService.payment.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

// 관리자 수동 환불. idempotencyKey: 화면이 환불 요청(모달을 열 때)마다 새로 만드는 키 (UUID 등). 재시도 · 두 번 클릭은 같은 키를 보낸다
public record PaymentRefundRequest(
        @NotNull(message = "환불 금액을 입력해주세요.")
        @Positive(message = "환불 금액은 0보다 커야 합니다.")
        Long amount,

        @Size(max = 300)
        String memo,

        @NotBlank(message = "환불 요청 키가 필요합니다.")
        @Size(max = 64, message = "환불 요청 키는 64자 이하여야 합니다.")
        @Pattern(regexp = "[A-Za-z0-9_-]*", message = "환불 요청 키는 영문 · 숫자 · - · _만 쓸 수 있습니다.")
        String idempotencyKey
) {
}