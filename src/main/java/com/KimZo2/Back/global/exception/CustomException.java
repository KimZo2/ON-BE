package com.KimZo2.Back.global.exception;

import lombok.Getter;

@Getter
public class CustomException extends RuntimeException {

    private final ErrorCode errorCode;
    private final Object data;

    public CustomException(ErrorCode errorCode) {
        this(errorCode, null);
    }

    public CustomException(ErrorCode errorCode, Object data) {
        // 부모 생성자(RuntimeException)에 에러 메시지를 전달합니다.
        super(errorCode.getMessage());
        this.errorCode = errorCode;
        this.data = data;
    }
}
