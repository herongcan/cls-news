package com.herc.clsnews.web;

import com.herc.clsnews.error.ApiException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 所有「带状态码的业务失败」的唯一出口。
 *
 * <p>之前每个控制器各自 try/catch 并手拼 {@code {error, code}}，加一个新接口就要再抄一遍，
 * 抄错一处就是「这个接口的错误码前端认不出来」。现在：
 * <ul>
 *   <li>业务层只管 {@code throw new ApiException(...)}，不关心 HTTP</li>
 *   <li>控制器不再出现 try/catch（SSE 例外，见下）</li>
 *   <li>响应体形状由这里决定，一个地方改，全站一致</li>
 * </ul>
 *
 * <p>两种形状并存是有意的：{@link ApiException} 走 {@code {error, code}}（前端按 code 分支）；
 * {@link ResponseStatusException} 是 Spring 自己的类型、当前只有 rag 用，历史上返回
 * {@code {error, message}}，前端已按 message 解析 —— 搬到一个文件里管，但不改它的形状。
 * 新代码一律用 {@code ApiException}。
 *
 * <p>SSE 流（{@code /api/agent/research/stream}）不走这里：响应一旦开流就固定是 200，
 * 之后的错误只能作为事件推给前端，那边由 {@code AgentController} 自己处理。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handle(ApiException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getMessage());
        body.put("code", e.code());
        return ResponseEntity.status(e.status()).body(body);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handle(ResponseStatusException e) {
        // Spring 默认不把 reason 写进响应体（include-message=never），前端只会拿到一句
        // 笼统的兜底文案；而这几条 429/503 的原因（限几次、等多久、开关没开）恰恰是
        // 使用者唯一能自救的信息
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getStatusCode().toString());
        body.put("message", e.getReason() == null ? "" : e.getReason());
        return ResponseEntity.status(e.getStatusCode()).body(body);
    }
}
