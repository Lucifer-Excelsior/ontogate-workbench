// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.publishing;

public class ReleaseRejectedException extends RuntimeException {
    public ReleaseRejectedException(String message) {
        super(message);
    }

    public ReleaseRejectedException(String message, Throwable cause) {
        super(message, cause);
    }
}
