package com.paymentlab;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 핸들러 인자의 이름은 애너테이션에 직접 적는다. 이름이 없으면 Spring이 첫 요청 때 매개변수 이름을 읽는데,
 * MethodParameter.getParameterName()은 동시 호출에서 null을 돌려줄 수 있어 기동 직후 드물게 500이 난다.
 * -parameters 컴파일 옵션으로는 막히지 않는다.
 */
class HandlerArgumentNameTest {

    @Test
    void everyNamedHandlerArgumentDeclaresItsName() throws ClassNotFoundException {
        int handlers = 0;
        List<String> unnamed = new ArrayList<>();
        for (Class<?> controller : restControllers()) {
            for (Method method : ReflectionUtils.getUniqueDeclaredMethods(controller,
                    ReflectionUtils.USER_DECLARED_METHODS)) {
                if (!AnnotatedElementUtils.hasAnnotation(method, RequestMapping.class)) {
                    continue;
                }
                handlers++;
                Annotation[][] parameters = method.getParameterAnnotations();
                for (int index = 0; index < parameters.length; index++) {
                    for (Annotation annotation : parameters[index]) {
                        if ("".equals(declaredName(annotation))) {
                            unnamed.add("%s#%s 의 %d번째 인자 @%s".formatted(controller.getSimpleName(),
                                    method.getName(), index + 1, annotation.annotationType().getSimpleName()));
                        }
                    }
                }
            }
        }

        assertThat(handlers).as("훑은 핸들러 메서드 수").isPositive();
        assertThat(unnamed).as("이름이 빠진 핸들러 인자").isEmpty();
    }

    private static List<Class<?>> restControllers() throws ClassNotFoundException {
        AnnotationTypeFilter filter = new AnnotationTypeFilter(RestController.class);
        var scanner = new ClassPathScanningCandidateComponentProvider(false) {
            // 기본 구현은 @ConditionalOnProperty가 붙은 컨트롤러를 빼므로 조건은 따지지 않는다
            @Override
            protected boolean isCandidateComponent(MetadataReader reader) throws java.io.IOException {
                return filter.match(reader, getMetadataReaderFactory());
            }

            @Override
            protected boolean isCandidateComponent(AnnotatedBeanDefinition definition) {
                return definition.getMetadata().isConcrete();
            }
        };
        List<Class<?>> controllers = new ArrayList<>();
        for (var definition : scanner.findCandidateComponents("com.paymentlab")) {
            controllers.add(ClassUtils.forName(definition.getBeanClassName(), null));
        }
        return controllers;
    }

    /** 이름을 받는 애너테이션이 아니면 null, 이름이 비어 있으면 빈 문자열 */
    private static String declaredName(Annotation annotation) {
        return switch (annotation) {
            case PathVariable a -> a.name() + a.value();
            case RequestParam a -> a.name() + a.value();
            case RequestHeader a -> a.name() + a.value();
            case RequestAttribute a -> a.name() + a.value();
            case CookieValue a -> a.name() + a.value();
            default -> null;
        };
    }
}
