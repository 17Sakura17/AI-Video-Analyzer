package com.example.server.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class FactCheckSettings {
    @Value("${FACT_CHECK_ENABLED:true}") boolean enabled;
    @Value("${DEEPSEEK_SEARCH_API_KEY:}") String key;
    @Value("${DEEPSEEK_SEARCH_URL:https://api.deepseek.com/v1/tools/search}") String searchUrl;
    @Value("${DEEPSEEK_FETCH_URL:https://api.deepseek.com/v1/tools/fetch}") String fetchUrl;
    @Value("${FACT_CHECK_MAX_FACTS:1}") int facts = 1;
    @Value("${FACT_CHECK_QUERIES_PER_FACT:1}") int queries = 1;
    @Value("${FACT_CHECK_MAX_SEARCHES:1}") int searches = 1;
    @Value("${FACT_CHECK_MAX_RESULTS:5}") int results = 5;
    @Value("${FACT_CHECK_MAX_FETCHES:1}") int fetches = 1;
    @Value("${FACT_CHECK_CONCURRENCY:3}") int concurrency = 3;
    @Value("${FACT_CHECK_CACHE_SECONDS:3600}") int cacheSeconds = 3600;
    @Value("${FACT_CHECK_TIMEOUT_MS:30000}") int timeoutMs = 30000;
    @Value("${FACT_CHECK_HTTP_TIMEOUT_MS:6000}") int httpMs = 6000;
    @Value("${FACT_CHECK_MAX_CHARS:500}") int chars = 500;
    @Value("${agent.budget.max-duration-ms:120000}") long duration = 120000;
    @Value("${agent.budget.max-estimated-tokens:50000}") long tokens = 50000;
    @Value("${agent.budget.max-estimated-cost:0}") double cost;
    @Value("${library.max-calls:12}") int calls = 12;
    @Value("${library.context-chars:24000}") int context = 24000;
    @Value("${ai.deepseek.input-price-per-million:0}") double inputPrice;
    @Value("${ai.deepseek.output-price-per-million:0}") double outputPrice;
}
