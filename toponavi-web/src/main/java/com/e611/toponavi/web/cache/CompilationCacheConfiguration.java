package com.e611.toponavi.web.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CompilationCacheProperties.class)
class CompilationCacheConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(CompilationCacheConfiguration.class);

    @Bean
    CompilationCache compilationCache(CompilationCacheProperties properties) {
        if (!properties.enabled()) {
            LOG.info("Compilation cache disabled");
            return (buildingId, files, params, compiler) -> compiler.get();
        }
        return switch (properties.mode()) {
            case DISK -> {
                LOG.info("Compilation cache mode=disk");
                yield new DiskCompilationCache();
            }
            case CAFFEINE -> new CaffeineCompilationCache(properties);
        };
    }
}
