package com.dorisjobs;

import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import jakarta.servlet.http.HttpServletRequest;

@RestControllerAdvice
public class ApiErrors {
    private static final Logger log=LoggerFactory.getLogger(ApiErrors.class);
    /** 将业务参数异常转换为可展示的 HTTP 400 错误。 */
    @ExceptionHandler(IllegalArgumentException.class) public ResponseEntity<Map<String,Object>> invalid(IllegalArgumentException e){return ResponseEntity.badRequest().body(Map.of("message",Objects.toString(e.getMessage(),"请求参数无效")));}
    /** 将请求体格式错误转换为 HTTP 400，不返回内部解析细节。 */
    @ExceptionHandler(HttpMessageNotReadableException.class) public ResponseEntity<Map<String,Object>> malformed(){return ResponseEntity.badRequest().body(Map.of("message","请求格式无效，请检查日期和必填字段"));}
    /** 将 Doris 异常转成带错误码和 SQLState 的接口响应。 */
    @ExceptionHandler(JdbcDorisGateway.RemoteError.class) public ResponseEntity<Map<String,Object>> remote(JdbcDorisGateway.RemoteError e){Map<String,Object> error=new LinkedHashMap<>();error.put("message",e.getMessage());error.put("errorCode",e.code);error.put("sqlState",e.sqlState);return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(error);}
    /** 将不存在的资源转换为 HTTP 404 响应。 */
    @ExceptionHandler(NoResourceFoundException.class) public ResponseEntity<Map<String,Object>> missing(){return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message","请求的页面或资源不存在"));}
    /** 记录未预期异常及请求标识，返回统一错误以避免泄漏内部细节。 */
    @ExceptionHandler(Exception.class) public ResponseEntity<Map<String,Object>> other(Exception e,HttpServletRequest request){String id=UUID.randomUUID().toString();log.error("请求异常 {} {} {} [{}]: {}",id,request.getMethod(),request.getRequestURI(),e.getClass().getSimpleName(),JdbcDorisGateway.redact(e.getMessage()));return ResponseEntity.internalServerError().body(Map.of("message","服务处理失败，请查看服务日志。错误编号："+id));}
}
