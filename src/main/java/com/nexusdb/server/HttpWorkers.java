package com.nexusdb.server;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.apache.tomcat.util.threads.TaskThreadFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class HttpWorkers {
    @Bean(destroyMethod = "shutdown")
    ThreadPoolExecutor nexusHttpExecutor(@Value("${server.tomcat.threads.max}") int workers,
                                        @Value("${server.tomcat.accept-count}") int queue, MeterRegistry metrics) {
        var executor = new ThreadPoolExecutor(workers, workers, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue), new TaskThreadFactory("nexus-http-", true, Thread.NORM_PRIORITY));
        executor.allowCoreThreadTimeOut(true);
        metrics.gauge("nexus.http.workers.active", executor, ThreadPoolExecutor::getActiveCount);
        metrics.gauge("nexus.http.workers.queued", executor, value -> value.getQueue().size());
        return executor;
    }

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> boundedConnector(
            @Qualifier("nexusHttpExecutor") ThreadPoolExecutor executor) {
        return factory -> factory.addConnectorCustomizers(connector -> connector.getProtocolHandler().setExecutor(executor));
    }
}
