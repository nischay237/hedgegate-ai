package com.hedgegate.gateway.hedging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class HedgeBudgetLimiterTest {

    @Test
    void accruesFractionalTokensAndCapsAtMaxTokens() {
        HedgeBudgetLimiter limiter = new HedgeBudgetLimiter(10, 2, 0);

        // 9 requests = 0.90 tokens -> cannot consume yet
        for (int i = 0; i < 9; i++) {
            limiter.recordRequest();
        }
        assertThat(limiter.tryConsume()).isFalse();

        // 10th request reaches 1.00 token -> consume succeeds once
        limiter.recordRequest();
        assertThat(limiter.tryConsume()).isTrue();
        assertThat(limiter.tryConsume()).isFalse();

        // 50 requests accrue 5.0 tokens, clamped at maxTokens = 2
        for (int i = 0; i < 50; i++) {
            limiter.recordRequest();
        }
        assertThat(limiter.availableWholeTokens()).isEqualTo(2);
        assertThat(limiter.tryConsume()).isTrue();
        assertThat(limiter.tryConsume()).isTrue();
        assertThat(limiter.tryConsume()).isFalse();
    }

    @Test
    void disablesHedgingWhenBudgetPercentIsZero() {
        HedgeBudgetLimiter limiter = new HedgeBudgetLimiter(0, 10, 5);
        for (int i = 0; i < 100; i++) {
            limiter.recordRequest();
        }
        assertThat(limiter.availableWholeTokens()).isZero();
        assertThat(limiter.tryConsume()).isFalse();
    }

    @Test
    void remainsExactUnderConcurrentConsumption() throws Exception {
        HedgeBudgetLimiter limiter = new HedgeBudgetLimiter(10, 50, 50);
        int threads = 16;
        int attemptsPerThread = 10;
        AtomicInteger granted = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < attemptsPerThread; i++) {
                        if (limiter.tryConsume()) {
                            granted.incrementAndGet();
                        }
                    }
                }));
            }
            ready.await();
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertThat(granted.get()).isEqualTo(50);
        assertThat(limiter.availableWholeTokens()).isZero();
    }
}
