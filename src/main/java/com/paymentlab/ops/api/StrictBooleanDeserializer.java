package com.paymentlab.ops.api;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/**
 * JSON의 true·false만 받는다. 전역 설정(JsonStrictnessConfig)은 불리언 대상의 암묵 변환을 막지 않아 "true"나 1이
 * 불리언이 된다. 전역 설정을 바꾸면 기존 API의 동작이 달라지므로 필드에만 붙여 쓴다. null은 Jackson이 이 클래스를
 * 부르지 않고 null로 둔다.
 */
class StrictBooleanDeserializer extends ValueDeserializer<Boolean> {

    @Override
    public Boolean deserialize(JsonParser parser, DeserializationContext context) {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.VALUE_TRUE) {
            return Boolean.TRUE;
        }
        if (token == JsonToken.VALUE_FALSE) {
            return Boolean.FALSE;
        }
        return context.reportInputMismatch(Boolean.class, "true 또는 false만 받습니다");
    }
}
