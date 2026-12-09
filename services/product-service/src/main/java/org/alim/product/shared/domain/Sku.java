package org.alim.product.shared.domain;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Stock-keeping unit code: the identifier other services use for a sellable item (docs/adr/0005). Immutable and never
 * reused once assigned.
 * <p>
 * Normalized to upper case without surrounding whitespace. 3 to 64 characters: letters and digits, in groups
 * separated by single hyphens or underscores (e.g. {@code TSHIRT-RED-M}, {@code MUG_001}).
 */
public record Sku(String value) {

    public static final int MIN_LENGTH = 3;

    public static final int MAX_LENGTH = 64;

    private static final Pattern FORMAT = Pattern.compile("[A-Z0-9]+(?:[-_][A-Z0-9]+)*");

    public Sku {

        if (value == null || value.isBlank()) {
            throw new InvalidSkuException("SKU is required");
        }

        value = value.strip().toUpperCase(Locale.ROOT);

        if (value.length() < MIN_LENGTH || value.length() > MAX_LENGTH) {
            throw new InvalidSkuException(
                    "SKU must be " + MIN_LENGTH + " to " + MAX_LENGTH + " characters long");
        }

        if (!FORMAT.matcher(value).matches()) {
            throw new InvalidSkuException(
                    "SKU may only contain letters and digits, separated by single hyphens or underscores");
        }
    }

    public static Sku of(String value) {
        return new Sku(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
