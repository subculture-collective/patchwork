-- JIT compilation made the discovery queries 5 to 10 times slower. Staging's
-- role had jit=off set by hand; this keeps a rebuilt database the same. It
-- sets the default for the migrating role in this database, which needs no
-- privilege beyond the role itself, and takes effect for new sessions.
DO $$
BEGIN
    EXECUTE format(
        'ALTER ROLE %I IN DATABASE %I SET jit = off',
        current_user,
        current_database()
    );
END
$$;
