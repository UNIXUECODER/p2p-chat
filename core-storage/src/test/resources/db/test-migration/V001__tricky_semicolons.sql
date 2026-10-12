-- F-13c fixture: every place a ";" is NOT a statement terminator.
-- A line comment; with a semicolon, and an unbalanced ' quote.
/* A block comment; with a semicolon,
   spanning lines; and an unbalanced " quote. */
CREATE TABLE audit (
  id   INTEGER PRIMARY KEY,
  note TEXT NOT NULL DEFAULT 'default; value'   -- trailing comment; here
);

CREATE TABLE items (
  id   INTEGER PRIMARY KEY,
  name TEXT NOT NULL
);

CREATE TRIGGER items_audit AFTER INSERT ON items
BEGIN
  INSERT INTO audit (note) VALUES ('inserted; ' || NEW.name);
  UPDATE audit SET note = CASE WHEN note LIKE 'x%' THEN 'x' ELSE note END WHERE id = -1;
END;

INSERT INTO items (name) VALUES ('it''s a semi;colon');
