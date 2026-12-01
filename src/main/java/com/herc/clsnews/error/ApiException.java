package com.herc.clsnews.error;

/**
 * 业务上「可预期」的失败：状态码 + 错误码 + 给用户看的中文原因。
 *
 * <p>合并自原先的 {@code agent.AgentException} 与 {@code ai.AnalysisException} ——
 * 两个类字段完全相同、只有包名不同，于是 6 个控制器各写一遍 try/catch 把
 * {@code (status, code)} 拼进 {@code {error, code}} 响应体。现在只有这一个类型，
 * 映射由 {@code web.ApiExceptionHandler} 统一做，控制器里不再出现 try/catch。
 *
 * <p>约定：
 * <ul>
 *   <li>{@code status} 是 HTTP 语义（400 参数、403 权限、429 限流/额度、502/503 上游不可用）</li>
 *   <li>{@code code} 给前端做分支，稳定字符串，不要随文案改</li>
 *   <li>message 是给人看的中文；会原样进模型上下文的那些（工具错误）另行处理，不走这里</li>
 * </ul>
 *
 * <p>放在独立的 {@code error} 包而不是 web：抛出方在 {@code ai} / {@code agent} 层，
 * 让它们依赖 web 会把分层倒过来。
 */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;

    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
