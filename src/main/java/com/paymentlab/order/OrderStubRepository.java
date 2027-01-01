package com.paymentlab.order;

import com.paymentlab.shared.Channel;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderStubRepository extends JpaRepository<OrderStub, Long> {

    /**
     * 주문의 ID와 소유자만 스칼라로 읽는다. 잠그지 않으므로 남의 요청이 주인의 잠금을 기다리지 않고,
     * 엔티티를 영속성 컨텍스트에 올리지 않으므로 이어지는 {@link #findForUpdateById}가 최초 로딩이 된다.
     */
    @Query("""
            select new com.paymentlab.order.OrderOwner(o.id, o.channel, o.memberId)
            from OrderStub o
            where o.channel = :channel and o.orderRef = :orderRef""")
    Optional<OrderOwner> findOwner(@Param("channel") Channel channel, @Param("orderRef") String orderRef);

    Optional<OrderStub> findByChannelAndOrderRef(Channel channel, String orderRef);

    /** 같은 주문에 대한 동시 결제 시작을 직렬화하기 위해 주문 행을 잠그고 조회한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OrderStub o where o.id = :id")
    Optional<OrderStub> findForUpdateById(@Param("id") long id);
}
