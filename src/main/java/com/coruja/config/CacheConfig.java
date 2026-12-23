package com.coruja.config;

import com.coruja.dto.RadarLocationDTO;
import com.coruja.dto.RodoviaDTO;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.cache.RedisCacheManagerBuilderCustomizer;
import org.springframework.cache.Cache;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.interceptor.SimpleCacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Configuration
@EnableCaching
public class CacheConfig implements CachingConfigurer {

    /**
     * ObjectMapper base para serializadores tipados (sem DefaultTyping/@class):
     * suporta LocalDate/LocalTime (JSR-310) e ignora propriedades desconhecidas.
     */
    private ObjectMapper createTypedCacheObjectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return mapper;
    }

    /**
     * ObjectMapper para o serializer genérico de fallback (caches sem tipo fixo).
     */
    private ObjectMapper createGenericCacheObjectMapper() {
        ObjectMapper mapper = createTypedCacheObjectMapper();
        mapper.activateDefaultTyping(
                BasicPolymorphicTypeValidator.builder()
                        .allowIfBaseType(Object.class)
                        .build(),
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY
        );
        return mapper;
    }

    /**
     * Configuração padrão para todos os caches:
     * - TTL padrão de 60 minutos
     * - Não armazena valores nulos
     * - Chaves em UTF-8 (StringRedisSerializer)
     * - Valores em JSON com suporte a java.time.*
     */
    @Bean
    public RedisCacheConfiguration cacheConfiguration() {
        GenericJackson2JsonRedisSerializer genericSerializer =
                new GenericJackson2JsonRedisSerializer(createGenericCacheObjectMapper());

        return RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(Duration.ofMinutes(60))
                .disableCachingNullValues()
                .serializeKeysWith(RedisSerializationContext.SerializationPair.fromSerializer(new StringRedisSerializer()))
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(genericSerializer));
    }

    /**
     * Garante que falhas pontuais de rede/serialização no Redis nunca derrubem a requisição.
     */
    @Override
    @Bean
    public CacheErrorHandler errorHandler() {
        return new SimpleCacheErrorHandler() {
            private final Logger log = LoggerFactory.getLogger("CacheErrorHandler");

            @Override
            public void handleCacheGetError(RuntimeException e, Cache cache, Object key) {
                log.warn("⚠️ Cache GET falhou [{}::{}]: {}", cache.getName(), key, e.getMessage());
            }

            @Override
            public void handleCachePutError(RuntimeException e, Cache cache, Object key, Object value) {
                log.warn("⚠️ Cache PUT falhou [{}::{}]: {}", cache.getName(), key, e.getMessage());
            }

            @Override
            public void handleCacheEvictError(RuntimeException e, Cache cache, Object key) {
                log.warn("⚠️ Cache EVICT falhou [{}::{}]: {}", cache.getName(), key, e.getMessage());
            }

            @Override
            public void handleCacheClearError(RuntimeException e, Cache cache) {
                log.warn("⚠️ Cache CLEAR falhou [{}]: {}", cache.getName(), e.getMessage());
            }
        };
    }

    /**
     * Define TTLs e serializadores JSON tipados por cache.
     *
     * IMPORTANTE: Todas as entradas partem de {@link #cacheConfiguration()} ou de um
     * {@link Jackson2JsonRedisSerializer} explícito — nunca de defaultCacheConfig() puro
     * (que usaria JdkSerializationRedisSerializer e exigiria Serializable nos DTOs).
     */
    @Bean
    public RedisCacheManagerBuilderCustomizer redisCacheManagerBuilderCustomizer(
            RedisCacheConfiguration defaultCacheConfig) {
        return builder -> builder.withInitialCacheConfigurations(buildCacheConfigurations(defaultCacheConfig));
    }

    Map<String, RedisCacheConfiguration> buildCacheConfigurations(RedisCacheConfiguration defaultCacheConfig) {
        ObjectMapper typedMapper = createTypedCacheObjectMapper();
        Map<String, RedisCacheConfiguration> configurationMap = new HashMap<>();

        // Caches genéricos (herdam StringRedisSerializer + GenericJackson2JsonRedisSerializer + disableCachingNullValues)
        configurationMap.put("radares-bff-filtros", defaultCacheConfig.entryTtl(Duration.ofMinutes(30)));
        configurationMap.put("opcoes-filtro-cart-v2", defaultCacheConfig.entryTtl(Duration.ofHours(1)));
        configurationMap.put("kms-rodovia-cart-v2", defaultCacheConfig.entryTtl(Duration.ofHours(1)));

        // Caches tipados em JSON puro (imunes a listas imutáveis, ausência de Serializable e JsonNode -> LinkedHashMap)
        JavaType listRodoviaType = typedMapper.getTypeFactory()
                .constructCollectionType(List.class, RodoviaDTO.class);
        configurationMap.put("lista-rodovias-bff",
                typedCacheConfig(defaultCacheConfig, Duration.ofHours(1),
                        new Jackson2JsonRedisSerializer<>(typedMapper, listRodoviaType)));

        JavaType listLocationType = typedMapper.getTypeFactory()
                .constructCollectionType(List.class, RadarLocationDTO.class);
        configurationMap.put("locais-radares-bff",
                typedCacheConfig(defaultCacheConfig, Duration.ofHours(24),
                        new Jackson2JsonRedisSerializer<>(typedMapper, listLocationType)));

        configurationMap.put("cache-detran-placas",
                typedCacheConfig(defaultCacheConfig, Duration.ofHours(1),
                        new Jackson2JsonRedisSerializer<>(typedMapper, JsonNode.class)));

        return configurationMap;
    }

    private RedisCacheConfiguration typedCacheConfig(
            RedisCacheConfiguration base,
            Duration ttl,
            Jackson2JsonRedisSerializer<?> serializer) {
        return base.entryTtl(ttl)
                .disableCachingNullValues()
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(serializer));
    }
}
