package com.paymentlab.shared;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 앱 전체의 스케줄링 활성화. 복구 스케줄러 설정과 무관하게 항상 켠다
 * (라우팅 정책 갱신 등은 복구가 꺼져 있어도 돌아야 한다).
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
