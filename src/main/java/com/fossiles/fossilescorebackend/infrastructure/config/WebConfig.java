package com.fossiles.fossilescorebackend.infrastructure.config;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final ProductionCenterCacheInvalidator productionCenterCacheInvalidator;
    private final OnlineSalesCacheInvalidator onlineSalesCacheInvalidator;
    private final StoreApiKeyInterceptor storeApiKeyInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Tienda en línea: va primero para que nada corra sin la llave X-Store-Key.
        registry.addInterceptor(storeApiKeyInterceptor)
                .addPathPatterns("/api/public/store", "/api/public/store/**");
        registry.addInterceptor(productionCenterCacheInvalidator)
                .addPathPatterns("/api/production-orders/**", "/api/tasks/**",
                        "/api/leather/**", "/api/product-variant-leathers/**",
                        // Dashboard de Producción y recetas de cuero (ver DASHBOARD_PATHS).
                        "/api/production/cinchos/**", "/api/production-order-groups/**",
                        "/api/production/desks-count/**", "/api/boms/**", "/api/materials/**",
                        "/api/products/**", "/api/colors/**", "/api/online-sales/**",
                        "/api/product-distributions/**", "/api/distribuciones/**",
                        "/api/internal-shipment-requests/**", "/api/partial-releases/**",
                        "/api/public/online-warehouse/**");
        registry.addInterceptor(onlineSalesCacheInvalidator)
                .addPathPatterns("/api/online-sales/**", "/api/tax-invoices/**", "/api/production-orders/**",
                        "/api/public/online-warehouse/**", "/api/partial-releases/**",
                        "/api/product-distributions/**", "/api/distribuciones/**",
                        "/api/internal-shipment-requests/**", "/api/tasks/**", "/api/products/**",
                        "/api/colors/**", "/api/product-categories/**", "/api/reconciliation/guides/**",
                        "/api/public/store/orders");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOrigins(
                    "http://localhost",
                    "https://localhost",
                    "http://localhost:3000", 
                    "http://localhost:3001",
                    "http://core.fossilescorp.com",
                    "https://core.fossilescorp.com",
                    "https://coretest.fossilescorp.com",
                    "http://coretest.fossilescorp.com"
                )
                .allowedMethods("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("*")
                .allowCredentials(true)
                .maxAge(3600);
    }
}

