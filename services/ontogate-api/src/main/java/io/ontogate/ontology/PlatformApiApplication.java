// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.EnableScheduling;

import io.ontogate.ontology.connector.NetworkAddressGuard;

@SpringBootApplication
@EnableScheduling
public class PlatformApiApplication {
    private static final Logger LOG = LoggerFactory.getLogger(PlatformApiApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(PlatformApiApplication.class, args);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void logJvmSecuritySpiReadiness() {
        LOG.info("OntoGate security SPI ready: jvmDnsRebindingGuardInstalled={}", NetworkAddressGuard.isJvmResolverInstalled());
    }
}
