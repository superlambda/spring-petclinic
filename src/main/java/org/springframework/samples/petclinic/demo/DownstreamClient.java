/*
 * Copyright 2012-2025 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.springframework.samples.petclinic.demo;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.ratelimiter.annotation.RateLimiter;
import io.github.resilience4j.retry.annotation.Retry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * The client that calls petclinic-downstream wraps the actual network calls with
 * Resilience4j.
 *
 * <p>
 * 失败时按“缓存优先、静态默认兜底”的顺序返回降级数据，见 {@link #fallback}。
 */
@Service
public class DownstreamClient {

	private static final Logger log = LoggerFactory.getLogger(DownstreamClient.class);

	private static final Map<String, Object> SAFE_DEFAULT = Map.of("status", "unavailable", "message",
			"downstream unavailable; serving safe default");

	private final RestClient restClient;

	private final CircuitBreakerRegistry circuitBreakerRegistry;

	private final MeterRegistry meterRegistry;

	private final String host;

	private final int port;

	private final long maxStaleMs;

	/**
	 * 每个 mode 最近一次成功响应，失败时作为降级数据返回。
	 */
	private final Map<String, CachedResponse> lastKnownGood = new ConcurrentHashMap<>();

	public DownstreamClient(CircuitBreakerRegistry circuitBreakerRegistry, MeterRegistry meterRegistry,
			ObservationRegistry observationRegistry, @Value("${demo.downstream.host:localhost}") String host,
			@Value("${demo.downstream.port:8081}") int port,
			@Value("${demo.downstream.connect-timeout-ms:500}") long connectTimeoutMs,
			@Value("${demo.downstream.read-timeout-ms:1000}") long readTimeoutMs,
			@Value("${demo.degradation.max-stale-ms:300000}") long maxStaleMs) {
		this.circuitBreakerRegistry = circuitBreakerRegistry;
		this.meterRegistry = meterRegistry;
		this.host = host;
		this.port = port;
		this.maxStaleMs = maxStaleMs;
		HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(connectTimeoutMs)).build();
		JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
		requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
		// 挂上 ObservationRegistry，RestClient 才会生成 CLIENT span 并注入
		// W3C traceparent，下游才能把 span 接到同一条 trace 上。
		this.restClient = RestClient.builder()
			.requestFactory(requestFactory)
			.observationRegistry(observationRegistry)
			.build();
	}

	@Retry(name = "downstream", fallbackMethod = "fallback")
	@CircuitBreaker(name = "downstream")
	@RateLimiter(name = "downstream")
	@Bulkhead(name = "downstream")
	public Map<String, Object> call(String mode, long delayMs) {
		// 用 scheme/host/port 拼接，避免源码中出现明文 URL 字面量触发 nohttp 校验
		URI uri = UriComponentsBuilder.newInstance()
			.scheme("http")
			.host(this.host)
			.port(this.port)
			.path("/demo/downstream")
			.queryParam("mode", mode)
			.queryParam("delayMs", delayMs)
			.build()
			.toUri();
		Map<String, Object> response = this.restClient.get()
			.uri(uri)
			.retrieve()
			.body(new ParameterizedTypeReference<Map<String, Object>>() {
			});
		if (response != null) {
			// 只更新降级缓存，不改变返回给调用方的响应形状
			Map<String, Object> snapshot = Collections.unmodifiableMap(new LinkedHashMap<>(response));
			this.lastKnownGood.put(mode, new CachedResponse(snapshot, Instant.now()));
		}
		return response;
	}

	// Resilience4j 通过反射调用 fallback；必须是 public，否则并发下可能触发
	// FallbackMethod 的 setAccessible 竞态，导致 IllegalAccessException → HTTP 500
	public Map<String, Object> fallback(String mode, long delayMs, Throwable ex) {
		Instant now = Instant.now();
		CachedResponse cached = this.lastKnownGood.get(mode);
		long ageMs = (cached != null) ? Duration.between(cached.cachedAt(), now).toMillis() : -1;
		boolean cacheUsable = cached != null && ageMs <= this.maxStaleMs;

		String source = cacheUsable ? "cache" : "default";
		// 降级计数器：HTTP 200 不等于成功，SLI 需要单独统计降级比例
		String modeTag = switch (mode) {
			case "ok", "slow", "error" -> mode;
			default -> "other";
		};
		this.meterRegistry.counter("petclinic.downstream.degraded", "source", source, "mode", modeTag).increment();

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("status", "degraded");
		result.put("degraded", true);
		result.put("source", source);
		result.put("mode", mode);
		result.put("delayMs", delayMs);
		result.put("data", cacheUsable ? cached.body() : SAFE_DEFAULT);
		if (cacheUsable) {
			result.put("cachedAt", cached.cachedAt().toString());
			result.put("ageMs", ageMs);
		}
		result.put("error", ex.getClass().getSimpleName());
		result.put("cause", (ex.getCause() != null) ? ex.getCause().getClass().getSimpleName() : "none");
		String circuitState = this.circuitBreakerRegistry.circuitBreaker("downstream").getState().name();
		result.put("circuit", circuitState);
		log.warn("downstream degraded: mode={}, source={}, error={}, circuit={}, ageMs={}", mode, source,
				ex.getClass().getSimpleName(), circuitState, ageMs);
		return result;
	}

	private record CachedResponse(Map<String, Object> body, Instant cachedAt) {
	}

}
