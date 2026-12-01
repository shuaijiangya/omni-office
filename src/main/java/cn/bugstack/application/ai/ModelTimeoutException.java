package cn.bugstack.application.ai;

/** No complete model response arrived before the deadline. */
public final class ModelTimeoutException extends IllegalStateException {
    public ModelTimeoutException(Throwable cause) {
        super("等待模型完整响应超时", cause);
    }
}
