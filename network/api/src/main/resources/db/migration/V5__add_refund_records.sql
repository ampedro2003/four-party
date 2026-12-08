-- Refunds as credit clearing records (ADR 0033). A record is a SALE (every record before V5) or a
-- REFUND of a sale's authorization. One sale per authorization; any number of refunds, up to the sale.
ALTER TABLE clearing_records
    ADD COLUMN type text NOT NULL DEFAULT 'SALE',
    ADD CONSTRAINT clearing_records_type_valid CHECK (type IN ('SALE', 'REFUND'));

ALTER TABLE clearing_records DROP CONSTRAINT clearing_records_authorization_id_key;
CREATE UNIQUE INDEX clearing_records_one_sale_idx ON clearing_records (authorization_id) WHERE type = 'SALE';
CREATE INDEX clearing_records_authorization_idx ON clearing_records (authorization_id);
