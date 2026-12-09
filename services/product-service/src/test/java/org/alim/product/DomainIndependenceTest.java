package org.alim.product;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The domain layer must not depend on HTTP, persistence or any framework (services/product-service/AGENTS.md).
 * A {@code domain} package may import only the JDK, the shared kernel ({@code shared.domain}) and its own feature's
 * domain. This checks the source imports, so the rule holds without an extra architecture-testing dependency.
 */
class DomainIndependenceTest {

    private static final Path SOURCES = Path.of("src/main/java/org/alim/product");

    private static final Pattern IMPORT = Pattern.compile("^import\\s+(?:static\\s+)?([\\w.]+)", Pattern.MULTILINE);

    private static final Pattern FEATURE = Pattern.compile("org/alim/product/(\\w+)/domain/");

    @Test
    void domainPackagesImportOnlyTheJdkAndOtherDomainCode() throws IOException {

        List<String> violations = new ArrayList<>();
        List<Path> domainFiles;

        try (Stream<Path> files = Files.walk(SOURCES)) {
            domainFiles = files
                    .filter(path -> path.toString().endsWith(".java"))
                    .filter(path -> path.toString().replace('\\', '/').contains("/domain/"))
                    .toList();
        }

        assertThat(domainFiles).as("domain sources found").isNotEmpty();

        for (Path file : domainFiles) {

            String path = file.toString().replace('\\', '/');
            Matcher feature = FEATURE.matcher(path);
            String ownDomain = feature.find() ? "org.alim.product." + feature.group(1) + ".domain." : "<none>";

            Matcher imports = IMPORT.matcher(Files.readString(file));
            while (imports.find()) {
                String imported = imports.group(1);
                boolean allowed = imported.startsWith("java.")
                        || imported.startsWith("org.alim.product.shared.domain.")
                        || imported.startsWith(ownDomain);
                if (!allowed) {
                    violations.add(SOURCES.relativize(file) + " imports " + imported);
                }
            }
        }

        assertThat(violations).as("forbidden imports in domain packages").isEmpty();
    }
}
