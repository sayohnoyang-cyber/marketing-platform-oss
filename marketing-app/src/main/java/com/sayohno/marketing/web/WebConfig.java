package com.sayohno.marketing.web;

import com.sayohno.marketing.common.config.MarketingProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {
    private final MarketingProperties properties;

    public WebConfig(MarketingProperties properties) {
        this.properties = properties;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        // 放行 PATCH 方法，避免前后端分离跨域部署时活动局部更新等接口被浏览器预检拦截
        registry.addMapping("/api/**")
                .allowedOrigins(properties.getWeb().getCorsAllowedOrigins().toArray(String[]::new))
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("*");
    }
}
