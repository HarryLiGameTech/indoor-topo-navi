package com.e611.toponavi.web.cache;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CompilationCacheProperties.class)
class CompilationCacheConfiguration {
    @Bean
    CompilationCache compilationCache(CompilationCacheProperties properties) {
        if (!properties.enabled()) return (buildingId, files, params, compiler) -> compiler.get();
        return switch (properties.mode()) {
            case DISK -> new DiskCompilationCache();
            case CAFFEINE -> new CaffeineCompilationCache(properties);
        };
    }
}
