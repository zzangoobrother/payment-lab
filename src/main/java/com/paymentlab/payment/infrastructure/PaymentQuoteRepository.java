package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.PaymentQuote;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentQuoteRepository extends JpaRepository<PaymentQuote, Long> {
}
