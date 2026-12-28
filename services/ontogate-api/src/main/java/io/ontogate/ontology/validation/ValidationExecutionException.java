// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.validation;

public class ValidationExecutionException extends RuntimeException {
    public ValidationExecutionException(String message, Throwable cause) {
        super(message, cause);
    }
}
