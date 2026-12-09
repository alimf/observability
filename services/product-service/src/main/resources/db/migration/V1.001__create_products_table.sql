-- Catalogue products (aggregate org.alim.product.catalogue.domain.Product).
--
-- The domain model is the first line of defence; these constraints are the last one, so data written by any other
-- path (a bad migration, a manual fix) still can't break the aggregate's invariants. Kept to SQL that also runs on H2
-- in PostgreSQL mode (used by the fast test suite), so no regular expressions or partial indexes.

CREATE TABLE products (
    id             UUID                     NOT NULL,
    sku            VARCHAR(64)              NOT NULL,
    name           VARCHAR(200)             NOT NULL,
    description    VARCHAR(4000),
    -- Exact decimal, never floating point. 15 integer digits and 4 decimal places (shared.domain.Money).
    price_amount   NUMERIC(19, 4),
    price_currency VARCHAR(3),
    status         VARCHAR(20)              NOT NULL,
    -- Optimistic locking (JPA @Version).
    version        BIGINT                   NOT NULL DEFAULT 0,
    -- Instants; TIMESTAMP WITH TIME ZONE stores UTC, independent of server and session time zones.
    created_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at     TIMESTAMP WITH TIME ZONE NOT NULL,

    CONSTRAINT pk_products PRIMARY KEY (id),

    -- SKUs are unique forever, archived products included (docs/adr/0005). Also serves lookups by SKU.
    CONSTRAINT uq_products_sku UNIQUE (sku),
    CONSTRAINT chk_products_sku_format CHECK (CHAR_LENGTH(sku) BETWEEN 3 AND 64 AND sku = UPPER(sku)),

    CONSTRAINT chk_products_name_not_blank CHECK (TRIM(name) <> ''),

    CONSTRAINT chk_products_status CHECK (status IN ('DRAFT', 'ACTIVE', 'INACTIVE', 'ARCHIVED')),

    -- A price is an amount and a currency together, or neither.
    CONSTRAINT chk_products_price_complete CHECK (
        (price_amount IS NULL AND price_currency IS NULL)
            OR (price_amount IS NOT NULL AND price_currency IS NOT NULL)
    ),
    CONSTRAINT chk_products_price_positive CHECK (price_amount IS NULL OR price_amount > 0),
    CONSTRAINT chk_products_price_currency CHECK (
        price_currency IS NULL OR (CHAR_LENGTH(price_currency) = 3 AND price_currency = UPPER(price_currency))
    ),
    -- Sellable and paused products always have a price (ProductStatus.requiresPrice).
    CONSTRAINT chk_products_price_required CHECK (status NOT IN ('ACTIVE', 'INACTIVE') OR price_amount IS NOT NULL),

    CONSTRAINT chk_products_version CHECK (version >= 0),
    CONSTRAINT chk_products_timestamps CHECK (updated_at >= created_at)
);

-- Access patterns (docs/architecture/service-boundaries.md §7.2):
--   * lookup by id                          -> pk_products
--   * lookup / existence check by SKU       -> uq_products_sku
--   * catalogue browsing: one status (usually ACTIVE), sorted by name, paged with a stable tiebreaker
--   * admin lists: one status, newest first
CREATE INDEX idx_products_status_name ON products (status, name, id);
CREATE INDEX idx_products_status_created_at ON products (status, created_at DESC, id);
