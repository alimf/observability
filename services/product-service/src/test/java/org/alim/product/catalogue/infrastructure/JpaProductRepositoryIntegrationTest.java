package org.alim.product.catalogue.infrastructure;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import org.alim.product.PostgresIntegrationTest;
import org.alim.product.catalogue.domain.DuplicateSkuException;
import org.alim.product.catalogue.domain.Product;
import org.alim.product.catalogue.domain.ProductId;
import org.alim.product.catalogue.domain.ProductPage;
import org.alim.product.catalogue.domain.ProductRepository;
import org.alim.product.catalogue.domain.ProductStatus;
import org.alim.product.shared.domain.Money;
import org.alim.product.shared.domain.Sku;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link JpaProductRepository} against PostgreSQL. Every test uses its own SKUs, so tests don't depend on order or
 * cleanup. Transactions are explicit ({@link TransactionTemplate}), like an application service's would be.
 */
class JpaProductRepositoryIntegrationTest extends PostgresIntegrationTest {

    private static final String TABLE = "product_schema.products";

    private static final Money PRICE = Money.of("19.99", "EUR");

    @Autowired
    private ProductRepository repository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Flyway flyway;

    private <T> T inTransaction(Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> work.get());
    }

    private void inTransaction(Runnable work) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> work.run());
    }

    private void inNewTransaction(Runnable work) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.executeWithoutResult(status -> work.run());
    }

    private static Sku uniqueSku() {
        return Sku.of("IT-" + Long.toString(ThreadLocalRandom.current().nextLong(Long.MAX_VALUE), 36).toUpperCase());
    }

    private Product savedDraft(Money price) {
        Product product = Product.create(ProductId.newId(), uniqueSku(), "Mug", "A white mug", price);
        inTransaction(() -> repository.save(product));
        return product;
    }

    private Product load(ProductId id) {
        return inTransaction(() -> repository.getById(id));
    }

    private Map<String, Object> row(ProductId id) {
        return jdbc.queryForMap("SELECT * FROM " + TABLE + " WHERE id = ?", id.value());
    }

    @Test
    void schemaComesFromFlywayAndMatchesTheMapping() {

        // The context only starts if Hibernate's validation of the mapping against the migrated schema passed.
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("1.001");
        assertThat(jdbc.queryForObject("SHOW timezone", String.class)).isEqualTo(SERVER_TIME_ZONE);
    }

    @Test
    void savesAndLoadsAProduct() {

        Product saved = savedDraft(PRICE);

        Product loaded = load(saved.id());

        assertThat(loaded).isEqualTo(saved);
        assertThat(loaded.sku()).isEqualTo(saved.sku());
        assertThat(loaded.name()).isEqualTo("Mug");
        assertThat(loaded.description()).contains("A white mug");
        assertThat(loaded.price()).contains(PRICE);
        assertThat(loaded.status()).isEqualTo(ProductStatus.DRAFT);
    }

    @Test
    void absentOptionalAttributesAreStoredAsNull() {

        Product product = Product.create(ProductId.newId(), uniqueSku(), "Mug", null, null);
        inTransaction(() -> repository.save(product));

        Map<String, Object> row = row(product.id());
        assertThat(row.get("description")).isNull();
        assertThat(row.get("price_amount")).isNull();
        assertThat(row.get("price_currency")).isNull();

        Product loaded = load(product.id());
        assertThat(loaded.description()).isEmpty();
        assertThat(loaded.price()).isEmpty();
    }

    @Test
    void findsBySkuAndChecksExistence() {

        Product saved = savedDraft(PRICE);

        assertThat(inTransaction(() -> repository.findBySku(saved.sku()))).contains(saved);
        assertThat(inTransaction(() -> repository.existsBySku(saved.sku()))).isTrue();

        Sku unknown = uniqueSku();
        assertThat(inTransaction(() -> repository.findBySku(unknown))).isEmpty();
        assertThat(inTransaction(() -> repository.existsBySku(unknown))).isFalse();
        assertThat(inTransaction(() -> repository.findById(ProductId.newId()))).isEmpty();
    }

    @Test
    void persistsChangesToAnExistingProduct() {

        Product saved = savedDraft(PRICE);

        inTransaction(() -> {
            Product product = repository.getById(saved.id());
            product.rename("Big mug");
            product.changeDescription(null);
            product.changePrice(Money.of("24.50", "EUR"));
            product.activate();
            repository.save(product);
        });

        Product loaded = load(saved.id());
        assertThat(loaded.name()).isEqualTo("Big mug");
        assertThat(loaded.description()).isEmpty();
        assertThat(loaded.price()).contains(Money.of("24.5", "EUR"));
        assertThat(loaded.status()).isEqualTo(ProductStatus.ACTIVE);
    }

    @Test
    void versionStartsAtZeroAndIncreasesOnlyWhenSomethingChanged() {

        Product saved = savedDraft(PRICE);
        assertThat(row(saved.id()).get("version")).isEqualTo(0L);

        inTransaction(() -> {
            Product product = repository.getById(saved.id());
            product.rename("Renamed");
            repository.save(product);
        });
        assertThat(row(saved.id()).get("version")).isEqualTo(1L);

        inTransaction(() -> repository.save(repository.getById(saved.id())));
        assertThat(row(saved.id()).get("version")).as("unchanged product, no update").isEqualTo(1L);
    }

    @Test
    void concurrentModificationIsRejected() {

        Product saved = savedDraft(PRICE);

        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            Product stale = repository.getById(saved.id());

            // Another request changes and commits the same product after we read it.
            inNewTransaction(() -> {
                Product other = repository.getById(saved.id());
                other.rename("Changed by someone else");
                repository.save(other);
            });

            stale.changePrice(Money.of("1.00", "EUR"));

            assertThatThrownBy(() -> repository.save(stale))
                    .isInstanceOf(ObjectOptimisticLockingFailureException.class);

            // What an application service does on failure: the transaction is rolled back.
            transaction.setRollbackOnly();
        });

        Product loaded = load(saved.id());
        assertThat(loaded.name()).as("first writer wins").isEqualTo("Changed by someone else");
        assertThat(loaded.price()).as("stale write lost nothing").contains(PRICE);
    }

    @Test
    void duplicateSkuIsRejected() {

        Product first = savedDraft(PRICE);
        Product second = Product.create(ProductId.newId(), first.sku(), "Other", null, PRICE);

        assertThatThrownBy(() -> inTransaction(() -> repository.save(second)))
                .isInstanceOfSatisfying(DuplicateSkuException.class,
                        exception -> assertThat(exception.sku()).isEqualTo(first.sku()));

        assertThat(inTransaction(() -> repository.findById(second.id()))).isEmpty();
        assertThat(load(first.id()).name()).isEqualTo("Mug");
    }

    @Test
    void skuOfAnArchivedProductIsNeverReused() {

        Product archived = savedDraft(PRICE);
        inTransaction(() -> {
            Product product = repository.getById(archived.id());
            product.archive();
            repository.save(product);
        });

        Product reuse = Product.create(ProductId.newId(), archived.sku(), "New mug", null, PRICE);

        assertThatThrownBy(() -> inTransaction(() -> repository.save(reuse)))
                .isInstanceOf(DuplicateSkuException.class);
    }

    @Test
    void repositoryMustBeUsedInsideATransaction() {

        // Load and save must share a transaction, or optimistic locking couldn't protect the update.
        assertThatThrownBy(() -> repository.findById(ProductId.newId()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @ParameterizedTest
    @CsvSource({
            "0.01, EUR",
            "19.99, EUR",
            "0.10, USD",
            "999999999999999.99, EUR",
            "1.234, BHD",
            "1500, JPY"
    })
    void pricesAreStoredAndLoadedExactly(String amount, String currency) {

        Product saved = savedDraft(Money.of(amount, currency));

        BigDecimal stored = (BigDecimal) row(saved.id()).get("price_amount");
        assertThat(stored).isEqualByComparingTo(amount);
        assertThat(stored.scale()).isEqualTo(4);
        assertThat(load(saved.id()).price()).contains(Money.of(amount, currency));
    }

    @Test
    void priceColumnIsAnExactDecimal() {

        Map<String, Object> column = jdbc.queryForMap("""
                SELECT data_type, numeric_precision, numeric_scale
                FROM information_schema.columns
                WHERE table_schema = 'product_schema' AND table_name = 'products' AND column_name = 'price_amount'
                """);

        assertThat(column.get("data_type")).isEqualTo("numeric");
        assertThat(((Number) column.get("numeric_precision")).intValue()).isEqualTo(19);
        assertThat(((Number) column.get("numeric_scale")).intValue()).isEqualTo(4);
    }

    @Test
    void timestampsAreUtcInstantsRegardlessOfServerTimeZone() throws InterruptedException {

        Instant before = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Product saved = savedDraft(PRICE);
        Instant after = Instant.now();

        Instant createdAt = instant("created_at", saved.id());
        Instant firstUpdatedAt = instant("updated_at", saved.id());

        // A local-time mix-up would shift these by the server's +06:00 offset.
        assertThat(createdAt).isBetween(before, after);
        assertThat(firstUpdatedAt).isEqualTo(createdAt);

        Thread.sleep(5);
        inTransaction(() -> {
            Product product = repository.getById(saved.id());
            product.rename("Renamed");
            repository.save(product);
        });

        assertThat(instant("created_at", saved.id())).as("created_at never changes").isEqualTo(createdAt);
        assertThat(instant("updated_at", saved.id())).isAfter(firstUpdatedAt);

        String columnType = jdbc.queryForObject("""
                SELECT data_type FROM information_schema.columns
                WHERE table_schema = 'product_schema' AND table_name = 'products' AND column_name = 'created_at'
                """, String.class);
        assertThat(columnType).isEqualTo("timestamp with time zone");
    }

    /**
     * Data written around the domain (manual SQL, a faulty migration) is still held to the core invariants.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(nullValues = "NULL", value = {
            "chk_products_price_positive,  VALID-SKU, Mug, 0,     EUR,  DRAFT",
            "chk_products_price_positive,  VALID-SKU, Mug, -1,    EUR,  DRAFT",
            "chk_products_price_complete,  VALID-SKU, Mug, 10,    NULL, DRAFT",
            "chk_products_price_complete,  VALID-SKU, Mug, NULL,  EUR,  DRAFT",
            "chk_products_price_currency,  VALID-SKU, Mug, 10,    eur,  DRAFT",
            "chk_products_price_currency,  VALID-SKU, Mug, 10,    EU,   DRAFT",
            "chk_products_price_required,  VALID-SKU, Mug, NULL,  NULL, ACTIVE",
            "chk_products_price_required,  VALID-SKU, Mug, NULL,  NULL, INACTIVE",
            "chk_products_status,          VALID-SKU, Mug, 10,    EUR,  DELETED",
            "chk_products_sku_format,      lower-sku, Mug, 10,    EUR,  DRAFT",
            "chk_products_sku_format,      AB,        Mug, 10,    EUR,  DRAFT",
            "chk_products_name_not_blank,  VALID-SKU, '  ', 10,   EUR,  DRAFT"
    })
    void databaseRejectsRowsThatBreakInvariants(
            String constraint, String sku, String name, BigDecimal amount, String currency, String status) {

        String uniqueSku = sku.equals("VALID-SKU") ? uniqueSku().value() : sku;

        assertThatThrownBy(() -> insertRaw(uniqueSku, name, amount, currency, status))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(constraint);
    }

    @Test
    void databaseRejectsDuplicateSkuEvenWhenWrittenDirectly() {

        Product saved = savedDraft(PRICE);

        assertThatThrownBy(() -> insertRaw(saved.sku().value(), "Copy", new BigDecimal("1"), "EUR", "DRAFT"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(JpaProductRepository.SKU_UNIQUE_CONSTRAINT);
    }

    @Test
    void pagesAreOrderedByNameThenIdAndFilteredByStatus() {

        // Other tests' products share the table, so only this test's (found by their unique name) are compared.
        String name = "Paging " + uniqueSku();
        Product first = Product.restore(ProductId.newId(), uniqueSku(), name + " A", null, PRICE, ProductStatus.INACTIVE);
        Product second = Product.restore(ProductId.newId(), uniqueSku(), name + " B", null, PRICE, ProductStatus.INACTIVE);
        Product draft = Product.create(ProductId.newId(), uniqueSku(), name + " C", null, PRICE);
        inTransaction(() -> List.of(second, draft, first).forEach(repository::save));

        ProductPage page = inTransaction(() -> repository.findPage(ProductStatus.INACTIVE, 0, 100));

        List<ProductId> ours = page.products().stream()
                .filter(product -> product.name().startsWith(name))
                .map(Product::id)
                .toList();
        assertThat(ours).containsExactly(first.id(), second.id());
        assertThat(page.products()).allMatch(product -> product.status() == ProductStatus.INACTIVE);
        assertThat(page.totalElements()).isGreaterThanOrEqualTo(2);

        ProductPage all = inTransaction(() -> repository.findPage(null, 0, 1));
        assertThat(all.products()).hasSize(1);
        assertThat(all.totalElements()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void indexesSupportTheExpectedAccessPatterns() {

        List<String> indexes = jdbc.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'product_schema' AND tablename = 'products'",
                String.class);

        assertThat(indexes).contains(
                "pk_products",
                "uq_products_sku",
                "idx_products_status_name",
                "idx_products_status_created_at");
    }

    // Read as OffsetDateTime (pgjdbc's native type for timestamptz), independent of JVM and session time zones.
    private Instant instant(String column, ProductId id) {
        return jdbc.queryForObject(
                "SELECT " + column + " FROM " + TABLE + " WHERE id = ?", OffsetDateTime.class, id.value()).toInstant();
    }

    private void insertRaw(String sku, String name, BigDecimal amount, String currency, String status) {
        jdbc.update("""
                INSERT INTO product_schema.products
                    (id, sku, name, price_amount, price_currency, status, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 0, now(), now())
                """, UUID.randomUUID(), sku, name, amount, currency, status);
    }
}
