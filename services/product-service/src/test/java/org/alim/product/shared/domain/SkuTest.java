package org.alim.product.shared.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SkuTest {

    @ParameterizedTest
    @CsvSource({
            "TSHIRT-RED-M, TSHIRT-RED-M",
            "tshirt-red-m, TSHIRT-RED-M",
            "'  mug_001  ', MUG_001",
            "ABC, ABC",
            "A1-B2_C3, A1-B2_C3"
    })
    void acceptsAndNormalizesValidCodes(String input, String expected) {
        assertThat(Sku.of(input).value()).isEqualTo(expected);
    }

    @Test
    void acceptsMaximumLength() {
        assertThat(Sku.of("A".repeat(Sku.MAX_LENGTH)).value()).hasSize(Sku.MAX_LENGTH);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t"})
    void rejectsMissingCode(String input) {

        assertThatThrownBy(() -> Sku.of(input))
                .isInstanceOf(InvalidSkuException.class)
                .hasMessage("SKU is required");
    }

    @ParameterizedTest
    @ValueSource(strings = {"AB", "A"})
    void rejectsTooShortCode(String input) {
        assertThatThrownBy(() -> Sku.of(input)).isInstanceOf(InvalidSkuException.class).hasMessageContaining("3 to 64");
    }

    @Test
    void rejectsTooLongCode() {

        assertThatThrownBy(() -> Sku.of("A".repeat(Sku.MAX_LENGTH + 1)))
                .isInstanceOf(InvalidSkuException.class)
                .hasMessageContaining("3 to 64");
    }

    @ParameterizedTest
    @ValueSource(strings = {"-ABC", "ABC-", "AB--C", "A_-BC", "AB C", "ÄBC", "AB.C", "AB/C", "A\nBC"})
    void rejectsMalformedCode(String input) {

        assertThatThrownBy(() -> Sku.of(input))
                .isInstanceOf(InvalidSkuException.class)
                .extracting(exception -> ((InvalidSkuException) exception).code())
                .isEqualTo("INVALID_SKU");
    }

    @Test
    void equalityIsByNormalizedValue() {
        assertThat(Sku.of("mug-001")).isEqualTo(Sku.of(" MUG-001 ")).hasSameHashCodeAs(Sku.of("MUG-001"));
    }

    @Test
    void toStringIsTheCode() {
        assertThat(Sku.of("mug-001")).hasToString("MUG-001");
    }
}
