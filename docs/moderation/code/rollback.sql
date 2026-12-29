-- rollback.sql — undo mod_text.sql. Safe to run: only the five tables above are dropped, children first.
DROP TABLE IF EXISTS mod_text_strike;
DROP TABLE IF EXISTS mod_text_appeal;
DROP TABLE IF EXISTS mod_text_review;
DROP TABLE IF EXISTS mod_text_decision;
DROP TABLE IF EXISTS mod_lexicon;
