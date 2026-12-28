package com.meew.exception;

/** body 面频控超限（/memories/get 防刷：全局固定窗口计数）。HTTP 层映射 429。 */
public class TooManyRequestsException extends RuntimeException {

    public TooManyRequestsException(String message) {
        super(message);
    }
}
