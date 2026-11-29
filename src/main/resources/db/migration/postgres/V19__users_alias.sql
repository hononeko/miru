-- The name an admin gives a person who has no Miru account. The user sync never writes it, so it survives renames on
-- the server, and Miru shows it instead of the synced display_name. Linking the user to an account moves it to the
-- account's display_name, since a person with an account goes by that.
ALTER TABLE users ADD COLUMN alias TEXT NULL;
