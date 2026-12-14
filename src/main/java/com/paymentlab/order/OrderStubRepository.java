package com.paymentlab.order;

import com.paymentlab.shared.Channel;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderStubRepository extends JpaRepository<OrderStub, Long> {

    /** 같은 주문에 대한 동시 결제 시작을 직렬화하기 위해 주문 행을 잠그고 조회한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OrderStub o where o.channel = :channel and o.orderRef = :orderRef")
    Optional<OrderStub> findForUpdate(@Param("channel") Channel channel, @Param("orderRef") String orderRef);
}
