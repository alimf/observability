package org.alim.product.catalogue.domain;

import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.alim.product.catalogue.domain.ProductStatus.ACTIVE;
import static org.alim.product.catalogue.domain.ProductStatus.ARCHIVED;
import static org.alim.product.catalogue.domain.ProductStatus.DRAFT;
import static org.alim.product.catalogue.domain.ProductStatus.INACTIVE;
import static org.assertj.core.api.Assertions.assertThat;

class ProductStatusTest {

    private static final Set<String> ALLOWED = Set.of(
            "DRAFT->ACTIVE",
            "DRAFT->ARCHIVED",
            "ACTIVE->INACTIVE",
            "INACTIVE->ACTIVE",
            "INACTIVE->ARCHIVED"
    );

    // Every (from, to) pair, so a new status or transition can't slip in untested.
    static Stream<Arguments> allPairs() {
        return EnumSet.allOf(ProductStatus.class).stream()
                .flatMap(from -> EnumSet.allOf(ProductStatus.class).stream().map(to -> Arguments.of(from, to)));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("allPairs")
    void transitionMatrix(ProductStatus from, ProductStatus to) {
        assertThat(from.canTransitionTo(to)).isEqualTo(ALLOWED.contains(from + "->" + to));
    }

    @Test
    void noStatusTransitionsToItself() {
        for (ProductStatus status : ProductStatus.values()) {
            assertThat(status.canTransitionTo(status)).as(status.name()).isFalse();
        }
    }

    @Test
    void archivedIsTerminal() {
        assertThat(EnumSet.allOf(ProductStatus.class)).noneMatch(ARCHIVED::canTransitionTo);
    }

    @Test
    void onlyActiveIsSellable() {
        assertThat(EnumSet.allOf(ProductStatus.class).stream().filter(ProductStatus::isSellable)).containsExactly(ACTIVE);
    }

    @Test
    void onlyArchivedIsReadOnly() {
        assertThat(EnumSet.allOf(ProductStatus.class).stream().filter(s -> !s.isModifiable())).containsExactly(ARCHIVED);
    }

    @Test
    void activeAndInactiveRequireAPrice() {
        assertThat(EnumSet.allOf(ProductStatus.class).stream().filter(ProductStatus::requiresPrice))
                .containsExactlyInAnyOrder(ACTIVE, INACTIVE)
                .doesNotContain(DRAFT, ARCHIVED);
    }
}
