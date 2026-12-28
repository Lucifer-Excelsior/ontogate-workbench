// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
public class MaterializationLeaseConfiguration {
    /**
     * Dedicated non-TaskScheduler executor for materialization lease heartbeats so Spring's
     * {@code @Scheduled} tasks never contend with or starve active lock renewals.
     */
    @Bean(name = "materializationLeaseExecutor", destroyMethod = "shutdownNow")
    ScheduledExecutorService materializationLeaseExecutor() {
        return Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "materialization-lease-heartbeat-1");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Primary multi-worker scheduler for {@code @Scheduled} background tasks.
     */
    @Bean(name = "taskScheduler")
    @Primary
    ThreadPoolTaskScheduler applicationTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("ontogate-scheduled-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(5);
        scheduler.initialize();
        return scheduler;
    }
}
