-- A dispute's status and outcome are the network's, and its contract may add values in a minor
-- version (issuer-api.yaml). V7 checked them, so a value added later would fail the insert and stop
-- every dispute poll after it. They are kept as text, as V7 meant; the code treats an outcome it
-- doesn't know as not won by the merchant (the amount stays held).
ALTER TABLE disputes DROP CONSTRAINT disputes_outcome_valid;
ALTER TABLE disputes DROP CONSTRAINT disputes_closed;
