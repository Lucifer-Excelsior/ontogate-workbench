// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

/**
 * SPI for deployment adapters such as Vault, cloud KMS/secret managers, or an
 * institution-managed credential service. Implementations return secret values
 * only at point of use and must never log or persist them.
 */
public interface SecretProvider {
    String providerName();
    boolean isConfigured(String key);
    String resolve(String key);
}
