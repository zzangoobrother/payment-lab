package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.PaymentCancelItem;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentCancelItemRepository extends JpaRepository<PaymentCancelItem, Long> {

    List<PaymentCancelItem> findByCancelId(long cancelId);
}
