// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

/** Raised when an HTTP request body or ontology import payload exceeds configured byte limits (HTTP 413). */
public class PayloadTooLargeException extends RuntimeException {
    public PayloadTooLargeException(String message) {
        super(message);
    }
}
