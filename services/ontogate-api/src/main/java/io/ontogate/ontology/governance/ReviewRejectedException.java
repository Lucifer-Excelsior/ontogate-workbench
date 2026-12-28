// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.governance;

public class ReviewRejectedException extends RuntimeException {
    public ReviewRejectedException(String message) {
        super(message);
    }
}
