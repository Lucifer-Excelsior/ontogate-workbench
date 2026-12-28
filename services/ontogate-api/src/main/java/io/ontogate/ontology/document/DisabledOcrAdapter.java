// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.document;

import java.awt.image.BufferedImage;
import java.util.List;

import org.springframework.stereotype.Component;

@Component
public class DisabledOcrAdapter implements OcrAdapter {
    @Override public boolean configured() { return false; }
    @Override public String name() { return "not-configured"; }
    @Override public List<String> supportedLanguages() { return List.of(); }
    @Override public String recognize(BufferedImage image, String language) {
        throw new IllegalStateException("OCR adapter is not configured");
    }
}
