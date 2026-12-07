-- 0050 turned JIT off for the migrating role only. Services that connect as a
-- separate runtime role would still run with JIT on, so this also sets the
-- database default, which applies to every role without its own setting.
-- Changing a database default needs its owner: a migrating role that does not
-- own the database leaves a notice instead, and the operator runs the
-- statement in docs/operations/staging-environment.md as the owner.
DO $$
BEGIN
    IF pg_has_role(
        current_user,
        (SELECT datdba FROM pg_database WHERE datname = current_database()),
        'MEMBER'
    ) THEN
        EXECUTE format('ALTER DATABASE %I SET jit = off', current_database());
    ELSE
        RAISE NOTICE
            'JIT stays on for other roles: % does not own database %. Run ALTER DATABASE % SET jit = off as its owner.',
            current_user, current_database(), current_database();
    END IF;
END
$$;
