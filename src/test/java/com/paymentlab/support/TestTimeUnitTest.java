package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class TestTimeUnitTest {

    private final MutableClock clock = new MutableClock(TestTime.BASE_TIME);
    private final MockGatewayClient mockGateway = mock(MockGatewayClient.class);
    private final TestTime testTime = new TestTime(clock, mockGateway);

    @Test
    void setKeepsAppClockWhenMockRejects() {
        doThrow(new IllegalStateException("mock 거절")).when(mockGateway).setClock(any());

        assertThatThrownBy(() -> testTime.set(TestTime.BASE_TIME.plusSeconds(30)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(clock.instant()).isEqualTo(TestTime.BASE_TIME);
    }

    @Test
    void advanceKeepsAppClockWhenMockRejects() {
        doThrow(new IllegalStateException("mock 거절")).when(mockGateway).setClock(any());

        assertThatThrownBy(() -> testTime.advance(Duration.ofSeconds(7)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(clock.instant()).isEqualTo(TestTime.BASE_TIME);
    }

    @Test
    void setRejectsNullWithoutCallingMock() {
        assertThatThrownBy(() -> testTime.set(null)).isInstanceOf(NullPointerException.class);

        assertThat(clock.instant()).isEqualTo(TestTime.BASE_TIME);
        verifyNoInteractions(mockGateway);
    }

    @Test
    void setMovesBothOnSuccess() {
        testTime.set(TestTime.BASE_TIME.plusSeconds(5));

        verify(mockGateway).setClock(TestTime.BASE_TIME.plusSeconds(5));
        assertThat(clock.instant()).isEqualTo(TestTime.BASE_TIME.plusSeconds(5));
    }
}
