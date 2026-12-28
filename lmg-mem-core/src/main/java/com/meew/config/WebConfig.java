package com.meew.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 响应 Content-Type 显式带 charset=UTF-8。
 * JSON 默认就是 UTF-8（RFC 8259），规范上无需声明；但 PowerShell 5.1 的
 * Invoke-RestMethod 在响应头无 charset 时按 ISO-8859-1 解码，中文变乱码。
 * 显式声明兜住这类客户端，对现代客户端无副作用。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        for (HttpMessageConverter<?> c : converters) {
            if (c instanceof MappingJackson2HttpMessageConverter jackson) {
                jackson.setSupportedMediaTypes(List.of(
                        new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8),
                        // 通配 +json 子类型：覆盖 actuator 的 vnd.spring-boot.actuator.v3+json，
                        // 漏掉它 health 端点在无 Accept 头客户端下 500（No converter）
                        new MediaType("application", "*+json", StandardCharsets.UTF_8)));
            }
        }
    }
}
