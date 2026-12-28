// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.document;

import java.awt.image.BufferedImage;
import java.util.List;

public interface OcrAdapter {
    boolean configured();
    String name();
    List<String> supportedLanguages();
    String recognize(BufferedImage image, String language);
}
