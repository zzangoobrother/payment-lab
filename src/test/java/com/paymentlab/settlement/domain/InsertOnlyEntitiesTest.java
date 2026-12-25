package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.Column;
import jakarta.persistence.Id;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 삽입만 하는 테이블의 엔티티는 만든 뒤 값을 바꿀 길이 없어야 한다(4c 설계 5.2). */
class InsertOnlyEntitiesTest {

    @Test
    void insertOnlyEntitiesHaveNoUpdatableColumnOrMutator() {
        for (Class<?> entity : List.of(IssueClosure.class, SettlementAdjustment.class,
                SettlementItem.class, SettlementItemLine.class)) {
            List<Field> fields = Arrays.stream(entity.getDeclaredFields())
                    .filter(field -> !Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()
                            && !field.isAnnotationPresent(Id.class))
                    .toList();
            assertThat(fields).isNotEmpty().allSatisfy(field -> {
                Column column = field.getAnnotation(Column.class);
                assertThat(column).as("%s.%s의 @Column", entity.getSimpleName(), field.getName()).isNotNull();
                assertThat(column.updatable()).as("%s.%s", entity.getSimpleName(), field.getName()).isFalse();
            });
            List<Method> methods = Arrays.stream(entity.getDeclaredMethods())
                    .filter(method -> Modifier.isPublic(method.getModifiers()) && !method.isSynthetic())
                    .toList();
            assertThat(methods).isNotEmpty().allSatisfy(method -> {
                boolean factory = Modifier.isStatic(method.getModifiers()) && method.getReturnType() == entity;
                boolean accessor = !Modifier.isStatic(method.getModifiers()) && method.getParameterCount() == 0
                        && method.getReturnType() != void.class;
                assertThat(factory || accessor).as("%s.%s", entity.getSimpleName(), method.getName()).isTrue();
            });
        }
    }
}
